package com.relatopro.app.report

import androidx.room.withTransaction
import com.relatopro.app.data.local.RelatoProDatabase
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Replica um relatório já feito como um NOVO rascunho, com nova data e horário.
 *
 * Copia: cabeçalho (empresa, unidade, local, responsável, observações, formulários anexados),
 * respostas do checklist, fotos e assinaturas. As fotos e assinaturas são copiadas para arquivos
 * novos, então trocar ou apagar uma foto na cópia não mexe no relatório original (e vice-versa).
 *
 * Não copia: o PDF (a cópia nasce como rascunho para ser revisada e gerada de novo) e as ações
 * corretivas (continuam só no relatório de origem, sem duplicar os indicadores).
 */
object ReportReplicator {

    private val dateOnly get() = SimpleDateFormat("dd/MM/yyyy", Locale.getDefault())

    /** Troca a data antiga pela nova no título ("Vistoria - 10/12/2026" → "Vistoria - 21/12/2026"). */
    fun retitle(title: String, oldDate: Long, newDate: Long): String {
        val old = dateOnly.format(Date(oldDate))
        val new = dateOnly.format(Date(newDate))
        return if (old != new && title.contains(old)) title.replace(old, new) else title
    }

    /**
     * Cria a cópia e devolve o id do novo relatório.
     * Em caso de erro, nada fica gravado: o banco volta atrás e os arquivos copiados são apagados.
     */
    suspend fun replicate(
        db: RelatoProDatabase,
        filesDir: File,
        sourceId: Long,
        newDate: Long,
        now: Long = System.currentTimeMillis()
    ): Long = withContext(Dispatchers.IO) {
        val dao = db.reportDao
        val created = mutableListOf<File>()
        try {
            db.withTransaction {
                val source = dao.getReportById(sourceId) ?: throw IllegalArgumentException("Relatório não encontrado.")
                val newId = dao.insertReport(
                    source.copy(
                        id = 0,
                        title = retitle(source.title, source.date, newDate),
                        reportNumber = "REP-${now.toString().takeLast(6)}",
                        date = newDate,
                        status = "DRAFT",
                        pdfLocalPath = null,
                        syncStatus = "PENDING"
                    )
                )

                dao.getReportAnswersSync(sourceId).forEach { answer ->
                    dao.insertAnswer(answer.copy(id = 0, reportId = newId))
                }

                // Fotos: mesma ordem e mesmos itens; o horário acompanha a nova data do relatório.
                val shift = newDate - source.date
                val photosDir = File(filesDir, "photos").apply { mkdirs() }
                dao.getReportPhotosSync(sourceId).forEachIndexed { index, photo ->
                    val copy = copyFile(File(photo.localPath), File(photosDir, "rep_${newId}_${now}_$index.jpg"), created)
                        ?: return@forEachIndexed // arquivo da foto sumiu do aparelho: não leva foto quebrada
                    dao.insertPhoto(photo.copy(id = 0, reportId = newId, localPath = copy.absolutePath, timestamp = photo.timestamp + shift))
                }

                dao.getSignatures(sourceId).forEach { sig ->
                    val copy = copyFile(File(sig.localPath), File(filesDir, "sig_${sig.role}_$newId.png"), created)
                        ?: return@forEach
                    dao.insertSignature(sig.copy(id = 0, reportId = newId, localPath = copy.absolutePath, timestamp = newDate))
                }
                newId
            }
        } catch (e: Exception) {
            created.forEach { runCatching { it.delete() } }
            throw e
        }
    }

    private fun copyFile(from: File, to: File, created: MutableList<File>): File? {
        if (!from.exists()) return null
        from.copyTo(to, overwrite = true)
        created += to
        return to
    }
}
