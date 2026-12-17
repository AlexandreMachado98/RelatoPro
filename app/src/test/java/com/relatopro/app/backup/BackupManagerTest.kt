package com.relatopro.app.backup

import android.app.Application
import android.content.ContentValues
import android.content.Context
import android.net.Uri
import androidx.room.Room
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.test.core.app.ApplicationProvider
import com.relatopro.app.data.local.RelatoProDatabase
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.io.FileOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class BackupManagerTest {

    private lateinit var context: Context
    private lateinit var db: RelatoProDatabase
    private lateinit var work: File

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        context.deleteDatabase(BackupManager.DB_NAME)
        db = openDb()
        work = File(context.cacheDir, "test_work").apply { deleteRecursively(); mkdirs() }
    }

    @After
    fun tearDown() {
        runCatching { db.close() }
        work.deleteRecursively()
    }

    private fun openDb() = Room.databaseBuilder(context, RelatoProDatabase::class.java, BackupManager.DB_NAME)
        .allowMainThreadQueries()
        .build()

    /** Insere uma linha preenchendo as colunas obrigatórias que o teste não informou. */
    private fun SupportSQLiteDatabase.insertRow(table: String, values: Map<String, Any?>): Long {
        val cv = ContentValues()
        query("PRAGMA table_info(`$table`)").use { c ->
            while (c.moveToNext()) {
                val name = c.getString(c.getColumnIndexOrThrow("name"))
                val type = c.getString(c.getColumnIndexOrThrow("type")).uppercase()
                val notNull = c.getInt(c.getColumnIndexOrThrow("notnull")) == 1
                val pk = c.getInt(c.getColumnIndexOrThrow("pk")) == 1
                if (name in values || pk || !notNull) continue
                when {
                    type.contains("INT") -> cv.put(name, 0L)
                    type.contains("REAL") -> cv.put(name, 0.0)
                    else -> cv.put(name, "x")
                }
            }
        }
        values.forEach { (k, v) ->
            when (v) {
                null -> cv.putNull(k)
                is Long -> cv.put(k, v)
                is Int -> cv.put(k, v)
                else -> cv.put(k, v.toString())
            }
        }
        return insert(table, 0, cv)
    }

    private fun seed(photoPath: String): Long {
        val sql = db.openHelper.writableDatabase
        val templateId = sql.insertRow("templates", mapOf("name" to "Checklist NR-10"))
        val reportId = sql.insertRow(
            "reports",
            mapOf("templateId" to templateId, "companyId" to null, "title" to "Inspeção subestação", "reportNumber" to "R-001")
        )
        sql.insertRow("photos", mapOf("reportId" to reportId, "templateFieldId" to null, "localPath" to photoPath))
        return reportId
    }

    private fun count(table: String): Int =
        db.openHelper.readableDatabase.query("SELECT COUNT(*) FROM $table").use { it.moveToFirst(); it.getInt(0) }

    private fun backupFile() = File(work, "backup.zip")

    @Test
    fun exportThenRestoreBringsBackDatabaseFilesAndPrefs() = runBlocking {
        val photo = File(context.filesDir, "photos/opt_1.webp").apply { parentFile!!.mkdirs(); writeText("FOTO") }
        val signature = File(context.filesDir, "sig_inspetor_1.png").apply { writeText("ASSINATURA") }
        File(context.filesDir, "outra_lib.bin").writeText("não é do app")
        seed(photo.absolutePath)
        context.getSharedPreferences("relatopro_prefs", Context.MODE_PRIVATE).edit()
            .putString("user_name", "Inspetor Teste").putBoolean("dark", true).putInt("n", 7).commit()

        val summary = BackupManager.export(context, db, Uri.fromFile(backupFile()))
        assertEquals(1, summary.reports)
        assertEquals(1, summary.photos)
        assertEquals(2, summary.files)
        ZipFile(backupFile()).use { zip ->
            assertTrue(zip.getEntry("files/photos/opt_1.webp") != null)
            assertTrue(zip.getEntry("files/outra_lib.bin") == null)
        }
        assertTrue(BackupManager.lastBackupAt(context) > 0)

        // Simula a perda: apaga relatórios, arquivos e preferências.
        db.openHelper.writableDatabase.execSQL("DELETE FROM photos")
        db.openHelper.writableDatabase.execSQL("DELETE FROM reports")
        photo.delete()
        signature.delete()
        context.getSharedPreferences("relatopro_prefs", Context.MODE_PRIVATE).edit().clear().commit()
        assertEquals(0, count("reports"))

        val prepared = BackupManager.prepareRestore(context, Uri.fromFile(backupFile()))
        assertEquals(1, prepared.reports)
        BackupManager.applyRestore(context, db, prepared)

        db = openDb()
        assertEquals(1, count("reports"))
        assertEquals(1, count("photos"))
        assertEquals("FOTO", photo.readText())
        assertEquals("ASSINATURA", signature.readText())
        val prefs = context.getSharedPreferences("relatopro_prefs", Context.MODE_PRIVATE)
        assertEquals("Inspetor Teste", prefs.getString("user_name", null))
        assertTrue(prefs.getBoolean("dark", false))
        assertEquals(7, prefs.getInt("n", 0))
        assertFalse(prepared.staging.exists())
    }

    @Test
    fun restoreRewritesPathsFromAnotherInstallFolder() = runBlocking {
        val oldDir = "/data/user/0/com.relatopro.app/files"
        seed("$oldDir/photos/opt_9.webp")
        BackupManager.export(context, db, Uri.fromFile(backupFile()))

        // Troca a pasta de origem registrada no manifesto, como se viesse de outro aparelho/perfil.
        val edited = File(work, "edited.zip")
        ZipFile(backupFile()).use { zip ->
            ZipOutputStream(FileOutputStream(edited)).use { out ->
                for (entry in zip.entries()) {
                    out.putNextEntry(ZipEntry(entry.name))
                    val bytes = zip.getInputStream(entry).readBytes()
                    if (entry.name == "relatopro-backup.json") {
                        out.write(JSONObject(String(bytes)).put("filesDir", oldDir).toString().toByteArray())
                    } else {
                        out.write(bytes)
                    }
                    out.closeEntry()
                }
            }
        }

        val prepared = BackupManager.prepareRestore(context, Uri.fromFile(edited))
        BackupManager.applyRestore(context, db, prepared)
        db = openDb()
        val path = db.openHelper.readableDatabase.query("SELECT localPath FROM photos").use { it.moveToFirst(); it.getString(0) }
        assertEquals(context.filesDir.absolutePath + "/photos/opt_9.webp", path)
    }

    @Test
    fun rejectsZipThatIsNotABackup() = runBlocking {
        ZipOutputStream(FileOutputStream(backupFile())).use { out ->
            out.putNextEntry(ZipEntry("qualquer.txt")); out.write("oi".toByteArray()); out.closeEntry()
        }
        assertRejected()
    }

    @Test
    fun rejectsEntriesEscapingTheStagingFolder() = runBlocking {
        ZipOutputStream(FileOutputStream(backupFile())).use { out ->
            out.putNextEntry(ZipEntry("../../evil.txt")); out.write("x".toByteArray()); out.closeEntry()
        }
        assertRejected()
        assertFalse(File(context.cacheDir.parentFile, "evil.txt").exists())
    }

    @Test
    fun rejectsBackupFromNewerDatabaseVersion() = runBlocking {
        seed("/x.webp")
        BackupManager.export(context, db, Uri.fromFile(backupFile()))
        val edited = File(work, "newer.zip")
        val dbCopy = File(work, "db")
        ZipFile(backupFile()).use { zip ->
            zip.getInputStream(zip.getEntry("database/relatopro_db")).use { i -> dbCopy.outputStream().use { i.copyTo(it) } }
            android.database.sqlite.SQLiteDatabase.openDatabase(dbCopy.path, null, 0).use { it.version = 99 }
            ZipOutputStream(FileOutputStream(edited)).use { out ->
                for (entry in zip.entries()) {
                    out.putNextEntry(ZipEntry(entry.name))
                    out.write(if (entry.name == "database/relatopro_db") dbCopy.readBytes() else zip.getInputStream(entry).readBytes())
                    out.closeEntry()
                }
            }
        }
        edited.copyTo(backupFile(), overwrite = true)
        assertRejected()
        assertEquals(1, count("reports")) // dados atuais intactos
    }

    private suspend fun assertRejected() {
        try {
            BackupManager.prepareRestore(context, Uri.fromFile(backupFile()))
            fail("deveria recusar o arquivo")
        } catch (e: BackupManager.BackupException) {
            // esperado
        }
        assertFalse(File(context.cacheDir, "restore_staging").exists())
    }
}
