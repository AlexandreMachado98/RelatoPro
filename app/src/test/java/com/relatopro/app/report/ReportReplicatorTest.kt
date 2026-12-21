package com.relatopro.app.report

import android.app.Application
import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.relatopro.app.data.local.RelatoProDatabase
import com.relatopro.app.data.local.entity.CorrectiveActionEntity
import com.relatopro.app.data.local.entity.PhotoEntity
import com.relatopro.app.data.local.entity.ReportAnswerEntity
import com.relatopro.app.data.local.entity.ReportEntity
import com.relatopro.app.data.local.entity.SignatureEntity
import com.relatopro.app.data.local.entity.TemplateEntity
import com.relatopro.app.data.local.entity.TemplateFieldEntity
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.text.SimpleDateFormat
import java.util.Locale

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class ReportReplicatorTest {

    private lateinit var context: Context
    private lateinit var db: RelatoProDatabase
    private lateinit var files: File

    private val fmt = SimpleDateFormat("dd/MM/yyyy HH:mm", Locale.getDefault())
    private val oldDate = fmt.parse("10/12/2026 08:15")!!.time
    private val newDate = fmt.parse("21/12/2026 14:30")!!.time

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        db = Room.inMemoryDatabaseBuilder(context, RelatoProDatabase::class.java).allowMainThreadQueries().build()
        files = File(context.cacheDir, "replicator_files").apply { deleteRecursively(); mkdirs() }
    }

    @After
    fun tearDown() {
        db.close()
        files.deleteRecursively()
    }

    private fun file(name: String, content: String) = File(files, name).apply { parentFile?.mkdirs(); writeText(content) }

    /** Relatório finalizado com 2 itens, 2 fotos, 1 assinatura e 1 ação corretiva. */
    private fun seed(): Long = runBlocking {
        val templateId = db.templateDao.insertTemplate(TemplateEntity(name = "NR-12", description = "", category = "", createdAt = 0, updatedAt = 0))
        db.templateDao.insertFields(listOf(
            TemplateFieldEntity(templateId = templateId, category = "Máquinas", label = "Proteções fixas", type = "C_NC_NA", orderIndex = 0, isRequired = true),
            TemplateFieldEntity(templateId = templateId, category = "Máquinas", label = "Parada de emergência", type = "C_NC_NA", orderIndex = 1, isRequired = true)
        ))
        val fieldIds = db.templateDao.getTemplateFieldsList(templateId).map { it.id }
        val dao = db.reportDao
        val reportId = dao.insertReport(ReportEntity(
            templateId = templateId, companyName = "Usina X", unit = "Matriz",
            title = "Vistoria NR-12 - 10/12/2026", reportNumber = "REP-000111", date = oldDate,
            responsible = "Técnico", location = "Moenda", status = "FINALIZED",
            generalObservations = "Tudo ok", pdfLocalPath = "/x/rel.pdf", syncStatus = "SYNCED"
        ))
        dao.insertAnswer(ReportAnswerEntity(reportId = reportId, templateFieldId = fieldIds[0], answerValue = "C", observation = null, status = "Valid"))
        dao.insertAnswer(ReportAnswerEntity(reportId = reportId, templateFieldId = fieldIds[1], answerValue = "NC", observation = "Botão travado", status = "Valid"))
        dao.insertPhoto(PhotoEntity(reportId = reportId, templateFieldId = fieldIds[1], localPath = file("photos/a.jpg", "foto-a").absolutePath, timestamp = oldDate + 60_000, description = "Botão", lat = null, lng = null))
        dao.insertPhoto(PhotoEntity(reportId = reportId, templateFieldId = null, localPath = file("photos/b.jpg", "foto-b").absolutePath, timestamp = oldDate + 120_000, description = null, lat = null, lng = null))
        dao.insertSignature(SignatureEntity(reportId = reportId, name = "Técnico", role = "RESPONSAVEL_RELATORIO", localPath = file("sig_RESPONSAVEL_RELATORIO_$reportId.png", "assinatura").absolutePath, timestamp = oldDate))
        db.openHelper.writableDatabase.execSQL("INSERT INTO corrective_actions (reportId, nonConformityTitle, actionDescription, responsible, deadlineDate, status, resolutionNotes, createdAt) VALUES ($reportId, 'NC', 'Trocar botão', '', 0, 'PENDING', '', 0)")
        reportId
    }

    @Test
    fun `copia o relatorio como rascunho com a nova data`() = runBlocking {
        val sourceId = seed()
        val newId = ReportReplicator.replicate(db, files, sourceId, newDate, now = 1_797_000_123_456L)
        val dao = db.reportDao
        val copy = dao.getReportById(newId)!!
        val source = dao.getReportById(sourceId)!!

        assertNotEquals(sourceId, newId)
        assertEquals(newDate, copy.date)
        assertEquals("DRAFT", copy.status)
        assertNull(copy.pdfLocalPath)
        assertEquals("PENDING", copy.syncStatus)
        assertEquals("Vistoria NR-12 - 21/12/2026", copy.title)
        assertEquals("REP-123456", copy.reportNumber)
        assertEquals("Usina X", copy.companyName)
        assertEquals("Moenda", copy.location)
        assertEquals("Tudo ok", copy.generalObservations)

        // Original intacto.
        assertEquals("FINALIZED", source.status)
        assertEquals(oldDate, source.date)
        assertEquals("/x/rel.pdf", source.pdfLocalPath)

        // Respostas.
        val answers = dao.getReportAnswersSync(newId).associateBy { it.answerValue }
        assertEquals(2, answers.size)
        assertEquals("Botão travado", answers["NC"]!!.observation)

        // Fotos copiadas para arquivos novos, no mesmo item, com horário na nova data.
        val oldPhotos = dao.getReportPhotosSync(sourceId)
        val newPhotos = dao.getReportPhotosSync(newId)
        assertEquals(2, newPhotos.size)
        newPhotos.zip(oldPhotos).forEach { (n, o) ->
            assertNotEquals(o.localPath, n.localPath)
            assertEquals(File(o.localPath).readText(), File(n.localPath).readText())
            assertEquals(o.templateFieldId, n.templateFieldId)
            assertEquals(o.description, n.description)
            assertEquals(o.timestamp - oldDate + newDate, n.timestamp)
        }

        // Assinatura copiada.
        val sig = dao.getSignatures(newId).single()
        assertEquals("RESPONSAVEL_RELATORIO", sig.role)
        assertTrue(sig.localPath.endsWith("sig_RESPONSAVEL_RELATORIO_$newId.png"))
        assertEquals("assinatura", File(sig.localPath).readText())

        // Ações corretivas não são duplicadas.
        db.openHelper.readableDatabase.query("SELECT COUNT(*) FROM corrective_actions WHERE reportId = $newId").use {
            it.moveToFirst(); assertEquals(0, it.getInt(0))
        }
    }

    @Test
    fun `trocar ou apagar foto da copia nao afeta o original`() = runBlocking {
        val sourceId = seed()
        val newId = ReportReplicator.replicate(db, files, sourceId, newDate)
        val copyPhoto = db.reportDao.getReportPhotosSync(newId).first()
        File(copyPhoto.localPath).delete()
        db.reportDao.deletePhoto(copyPhoto)
        val original = db.reportDao.getReportPhotosSync(sourceId)
        assertEquals(2, original.size)
        assertTrue(original.all { File(it.localPath).exists() })
    }

    @Test
    fun `foto sem arquivo no aparelho nao e copiada`() = runBlocking {
        val sourceId = seed()
        File(db.reportDao.getReportPhotosSync(sourceId).first().localPath).delete()
        val newId = ReportReplicator.replicate(db, files, sourceId, newDate)
        assertEquals(1, db.reportDao.getReportPhotosSync(newId).size)
    }

    @Test
    fun `relatorio inexistente nao grava nada`() = runBlocking {
        seed()
        val before = db.reportDao.getAllReports().first().size
        try {
            ReportReplicator.replicate(db, files, 9_999, newDate)
            fail("deveria falhar")
        } catch (_: IllegalArgumentException) { }
        assertEquals(before, db.reportDao.getAllReports().first().size)
    }

    @Test
    fun `titulo so troca a data quando ela aparece`() {
        assertEquals("Vistoria - 21/12/2026", ReportReplicator.retitle("Vistoria - 10/12/2026", oldDate, newDate))
        assertEquals("Vistoria mensal", ReportReplicator.retitle("Vistoria mensal", oldDate, newDate))
        assertFalse(ReportReplicator.retitle("x 10/12/2026", oldDate, newDate).contains("10/12/2026"))
    }
}
