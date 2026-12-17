package com.relatopro.app.backup

import android.content.Context
import android.content.Intent
import android.database.sqlite.SQLiteDatabase
import android.net.Uri
import com.relatopro.app.data.local.RelatoProDatabase
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.zip.Deflater
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

/**
 * Backup completo do RelatoPro num único arquivo .zip, que o usuário guarda fora do app
 * (Downloads, Google Drive, WhatsApp...). Assim os dados sobrevivem a uma desinstalação.
 *
 * Conteúdo do arquivo:
 *  - relatopro-backup.json  → manifesto (formato, versão do app e do banco, pasta de origem, contagens)
 *  - database/relatopro_db  → banco Room inteiro (relatórios, checklists, empresas, respostas...)
 *  - files/...              → fotos, PDFs, miniaturas, assinaturas e foto de perfil
 *  - prefs.json             → preferências (perfil, tema, qualidade das fotos...)
 *
 * A restauração substitui os dados atuais pelos do backup e reinicia o app.
 */
object BackupManager {

    const val DB_NAME = "relatopro_db"
    private const val PREFS_NAME = "relatopro_prefs"
    private const val FORMAT = 1
    private const val MANIFEST = "relatopro-backup.json"
    private const val DB_ENTRY = "database/$DB_NAME"
    private const val FILES_PREFIX = "files/"
    private const val PREFS_ENTRY = "prefs.json"
    private const val LAST_BACKUP_KEY = "last_backup_at"

    /** Pastas/arquivos do app dentro de filesDir (o resto é de bibliotecas e fica de fora). */
    private val APP_DIRS = setOf("photos", "pdfs", "thumbnails")
    private val APP_FILE_PREFIXES = listOf("sig_", "profile_avatar_")

    data class BackupSummary(val reports: Int, val photos: Int, val files: Int, val bytes: Long)

    class BackupException(message: String, cause: Throwable? = null) : Exception(message, cause)

    fun suggestedFileName(): String =
        "RelatoPro-backup-${SimpleDateFormat("yyyy-MM-dd_HHmm", Locale.US).format(Date())}.zip"

    fun lastBackupAt(context: Context): Long =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).getLong(LAST_BACKUP_KEY, 0L)

    // ---------------------------------------------------------------- exportação

    suspend fun export(context: Context, db: RelatoProDatabase, target: Uri): BackupSummary =
        withContext(Dispatchers.IO) {
            // Leva tudo o que está no WAL para o arquivo principal do banco antes de copiá-lo.
            db.openHelper.writableDatabase.query("PRAGMA wal_checkpoint(FULL)").use { it.moveToFirst() }
            val dbVersion = db.openHelper.readableDatabase.version
            val dbFile = context.getDatabasePath(DB_NAME)
            if (!dbFile.exists()) throw BackupException("Banco de dados do app não encontrado.")

            // Cópia estável do banco: o app continua aberto enquanto o zip é gravado.
            val dbSnapshot = File(context.cacheDir, "backup_db_snapshot").also { it.delete() }
            dbFile.copyTo(dbSnapshot, overwrite = true)

            val counts = try {
                countRows(dbSnapshot)
            } catch (e: Exception) {
                dbSnapshot.delete()
                throw BackupException("Não foi possível ler o banco de dados para o backup.", e)
            }

            val appFiles = collectAppFiles(context.filesDir)
            val prefs = prefsToJson(context)

            val manifest = JSONObject()
                .put("format", FORMAT)
                .put("app", "RelatoPro")
                .put("createdAt", System.currentTimeMillis())
                .put("appVersionCode", appVersionCode(context))
                .put("dbVersion", dbVersion)
                .put("filesDir", context.filesDir.absolutePath)
                .put("reports", counts.first)
                .put("photos", counts.second)
                .put("files", appFiles.size)

            var bytes = 0L
            try {
                val out = context.contentResolver.openOutputStream(target, "w")
                    ?: throw BackupException("Não foi possível criar o arquivo de backup no local escolhido.")
                ZipOutputStream(out.buffered()).use { zip ->
                    zip.setLevel(Deflater.BEST_SPEED)
                    zip.putText(MANIFEST, manifest.toString(2))
                    zip.putFile(DB_ENTRY, dbSnapshot)
                    bytes += dbSnapshot.length()
                    for ((relative, file) in appFiles) {
                        zip.putFile(FILES_PREFIX + relative, file)
                        bytes += file.length()
                    }
                    zip.putText(PREFS_ENTRY, prefs.toString())
                }
            } catch (e: BackupException) {
                throw e
            } catch (e: IOException) {
                throw BackupException("Falha ao gravar o backup: ${e.message ?: "erro de escrita"}", e)
            } finally {
                dbSnapshot.delete()
            }

            context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit().putLong(LAST_BACKUP_KEY, System.currentTimeMillis()).apply()

            BackupSummary(counts.first, counts.second, appFiles.size, bytes)
        }

    // ---------------------------------------------------------------- restauração

    /**
     * Lê e valida o backup inteiro numa pasta temporária. Nada dos dados atuais é tocado aqui:
     * se o arquivo estiver corrompido ou não for um backup do RelatoPro, o app continua como está.
     */
    suspend fun prepareRestore(context: Context, source: Uri): PreparedRestore =
        withContext(Dispatchers.IO) {
            val staging = File(context.cacheDir, "restore_staging")
            staging.deleteRecursively()
            staging.mkdirs()
            try {
                val input = context.contentResolver.openInputStream(source)
                    ?: throw BackupException("Não foi possível abrir o arquivo selecionado.")
                ZipInputStream(input.buffered()).use { zip ->
                    while (true) {
                        val entry = zip.nextEntry ?: break
                        if (entry.isDirectory) continue
                        val target = safeTarget(staging, entry.name)
                            ?: throw BackupException("O arquivo de backup contém caminhos inválidos.")
                        target.parentFile?.mkdirs()
                        FileOutputStream(target).use { zip.copyTo(it) }
                    }
                }

                val manifestFile = File(staging, MANIFEST)
                if (!manifestFile.exists()) {
                    throw BackupException("Este arquivo não é um backup do RelatoPro.")
                }
                val manifest = JSONObject(manifestFile.readText())
                if (manifest.optString("app") != "RelatoPro") {
                    throw BackupException("Este arquivo não é um backup do RelatoPro.")
                }
                if (manifest.optInt("format") > FORMAT) {
                    throw BackupException("Backup feito por uma versão mais nova do app. Atualize o RelatoPro e tente de novo.")
                }

                val stagedDb = File(staging, DB_ENTRY)
                if (!stagedDb.exists()) throw BackupException("O backup não contém o banco de dados.")
                val stagedVersion = try {
                    SQLiteDatabase.openDatabase(stagedDb.path, null, SQLiteDatabase.OPEN_READONLY).use { it.version }
                } catch (e: Exception) {
                    throw BackupException("O banco de dados do backup está corrompido.", e)
                }
                val currentVersion = currentDbVersion(context)
                if (currentVersion in 1 until stagedVersion) {
                    throw BackupException("Backup feito por uma versão mais nova do app. Atualize o RelatoPro e tente de novo.")
                }

                // Os caminhos das fotos/PDFs/assinaturas ficam gravados no banco: ajusta se a pasta mudou.
                val oldFilesDir = manifest.optString("filesDir")
                val newFilesDir = context.filesDir.absolutePath
                if (oldFilesDir.isNotBlank() && oldFilesDir != newFilesDir) {
                    rewritePaths(stagedDb, oldFilesDir, newFilesDir)
                }

                PreparedRestore(
                    staging = staging,
                    createdAt = manifest.optLong("createdAt"),
                    reports = manifest.optInt("reports"),
                    photos = manifest.optInt("photos"),
                    files = manifest.optInt("files"),
                    oldFilesDir = oldFilesDir,
                )
            } catch (e: BackupException) {
                staging.deleteRecursively()
                throw e
            } catch (e: Exception) {
                staging.deleteRecursively()
                throw BackupException("Arquivo de backup inválido ou corrompido.", e)
            }
        }

    data class PreparedRestore(
        val staging: File,
        val createdAt: Long,
        val reports: Int,
        val photos: Int,
        val files: Int,
        val oldFilesDir: String,
    )

    fun discard(prepared: PreparedRestore) {
        prepared.staging.deleteRecursively()
    }

    /**
     * Troca os dados atuais pelos do backup. Fecha o banco, então o app precisa ser reiniciado
     * logo depois (veja [restartApp]). Se a troca do banco falhar, o banco anterior é devolvido.
     */
    suspend fun applyRestore(context: Context, db: RelatoProDatabase, prepared: PreparedRestore) =
        withContext(Dispatchers.IO) {
            val staging = prepared.staging
            val stagedDb = File(staging, DB_ENTRY)
            val dbFile = context.getDatabasePath(DB_NAME)
            val sidecars = listOf(File(dbFile.path + "-wal"), File(dbFile.path + "-shm"), File(dbFile.path + "-journal"))

            db.close()

            // 1. Banco: guarda o atual como .bak até a cópia nova estar no lugar.
            val bak = File(dbFile.path + ".bak")
            bak.delete()
            if (dbFile.exists() && !dbFile.renameTo(bak)) {
                throw BackupException("Não foi possível substituir o banco de dados atual.")
            }
            try {
                sidecars.forEach { it.delete() }
                dbFile.parentFile?.mkdirs()
                stagedDb.copyTo(dbFile, overwrite = true)
            } catch (e: Exception) {
                dbFile.delete()
                bak.renameTo(dbFile)
                throw BackupException("Falha ao restaurar o banco de dados. Os dados anteriores foram mantidos.", e)
            }
            bak.delete()

            // 2. Arquivos: remove fotos/PDFs/assinaturas atuais e coloca os do backup.
            val filesDir = context.filesDir
            filesDir.listFiles()?.filter { isAppFile(it) }?.forEach { it.deleteRecursively() }
            val stagedFiles = File(staging, FILES_PREFIX.trimEnd('/'))
            stagedFiles.listFiles()?.filter { isAppFile(it) }?.forEach { item ->
                item.copyRecursively(File(filesDir, item.name), overwrite = true)
            }

            // 3. Preferências (perfil, tema...).
            val prefsFile = File(staging, PREFS_ENTRY)
            if (prefsFile.exists()) {
                restorePrefs(context, JSONObject(prefsFile.readText()), prepared.oldFilesDir, filesDir.absolutePath)
            }

            staging.deleteRecursively()
        }

    /** Reabre o app do zero, para que o banco restaurado seja carregado (e migrado, se preciso). */
    fun restartApp(context: Context) {
        val launch = context.packageManager.getLaunchIntentForPackage(context.packageName) ?: return
        val restart = Intent.makeRestartActivityTask(launch.component)
        context.startActivity(restart)
        Runtime.getRuntime().exit(0)
    }

    // ---------------------------------------------------------------- auxiliares

    private fun isAppFile(file: File): Boolean =
        (file.isDirectory && file.name in APP_DIRS) ||
            (file.isFile && APP_FILE_PREFIXES.any { file.name.startsWith(it) })

    private fun collectAppFiles(filesDir: File): List<Pair<String, File>> {
        val result = mutableListOf<Pair<String, File>>()
        filesDir.listFiles()?.filter { isAppFile(it) }?.forEach { top ->
            top.walkTopDown().filter { it.isFile }.forEach { file ->
                result += file.relativeTo(filesDir).invariantSeparatorsPath to file
            }
        }
        return result
    }

    /** Impede que uma entrada do zip ("../../") escreva fora da pasta temporária. */
    private fun safeTarget(root: File, name: String): File? {
        if (name.startsWith("/") || name.contains('\\')) return null
        val target = File(root, name).canonicalFile
        return if (target.path.startsWith(root.canonicalPath + File.separator)) target else null
    }

    private fun countRows(dbFile: File): Pair<Int, Int> =
        SQLiteDatabase.openDatabase(dbFile.path, null, SQLiteDatabase.OPEN_READONLY).use { sql ->
            fun count(table: String): Int = try {
                sql.rawQuery("SELECT COUNT(*) FROM $table", null).use { c -> if (c.moveToFirst()) c.getInt(0) else 0 }
            } catch (e: Exception) {
                0
            }
            count("reports") to count("photos")
        }

    private fun currentDbVersion(context: Context): Int {
        val file = context.getDatabasePath(DB_NAME)
        if (!file.exists()) return 0
        return try {
            SQLiteDatabase.openDatabase(file.path, null, SQLiteDatabase.OPEN_READONLY).use { it.version }
        } catch (e: Exception) {
            0
        }
    }

    /** Troca o prefixo antigo da pasta do app em todas as colunas de texto do banco do backup. */
    private fun rewritePaths(dbFile: File, oldPrefix: String, newPrefix: String) {
        SQLiteDatabase.openDatabase(dbFile.path, null, SQLiteDatabase.OPEN_READWRITE).use { sql ->
            val tables = mutableListOf<String>()
            sql.rawQuery(
                "SELECT name FROM sqlite_master WHERE type = 'table' " +
                    "AND name NOT LIKE 'sqlite_%' AND name NOT IN ('room_master_table', 'android_metadata')",
                null
            ).use { c -> while (c.moveToNext()) tables += c.getString(0) }

            sql.beginTransaction()
            try {
                for (table in tables) {
                    val textColumns = mutableListOf<String>()
                    sql.rawQuery("PRAGMA table_info(`$table`)", null).use { c ->
                        val nameIdx = c.getColumnIndexOrThrow("name")
                        val typeIdx = c.getColumnIndexOrThrow("type")
                        while (c.moveToNext()) {
                            if (c.getString(typeIdx).uppercase(Locale.US).contains("TEXT")) textColumns += c.getString(nameIdx)
                        }
                    }
                    for (column in textColumns) {
                        sql.execSQL(
                            "UPDATE `$table` SET `$column` = REPLACE(`$column`, ?, ?) WHERE `$column` LIKE ? ESCAPE '\\'",
                            arrayOf<Any>(oldPrefix, newPrefix, "%" + escapeLike(oldPrefix) + "%")
                        )
                    }
                }
                sql.setTransactionSuccessful()
            } finally {
                sql.endTransaction()
            }
        }
    }

    private fun escapeLike(value: String) =
        value.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_")

    private fun prefsToJson(context: Context): JSONObject {
        val result = JSONObject()
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).all.forEach { (key, value) ->
            val typed = when (value) {
                is String -> JSONObject().put("t", "s").put("v", value)
                is Boolean -> JSONObject().put("t", "b").put("v", value)
                is Int -> JSONObject().put("t", "i").put("v", value)
                is Long -> JSONObject().put("t", "l").put("v", value)
                is Float -> JSONObject().put("t", "f").put("v", value.toDouble())
                is Set<*> -> JSONObject().put("t", "ss").put("v", JSONArray(value.filterIsInstance<String>()))
                else -> null
            }
            if (typed != null) result.put(key, typed)
        }
        return result
    }

    private fun restorePrefs(context: Context, json: JSONObject, oldPrefix: String, newPrefix: String) {
        val editor = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit().clear()
        json.keys().forEach { key ->
            val item = json.optJSONObject(key) ?: return@forEach
            when (item.optString("t")) {
                "s" -> {
                    var value = item.optString("v")
                    if (oldPrefix.isNotBlank() && value.startsWith(oldPrefix)) value = newPrefix + value.removePrefix(oldPrefix)
                    editor.putString(key, value)
                }
                "b" -> editor.putBoolean(key, item.optBoolean("v"))
                "i" -> editor.putInt(key, item.optInt("v"))
                "l" -> editor.putLong(key, item.optLong("v"))
                "f" -> editor.putFloat(key, item.optDouble("v").toFloat())
                "ss" -> {
                    val array = item.optJSONArray("v") ?: JSONArray()
                    editor.putStringSet(key, (0 until array.length()).map { array.optString(it) }.toSet())
                }
            }
        }
        editor.commit()
    }

    @Suppress("DEPRECATION")
    private fun appVersionCode(context: Context): Long = try {
        val info = context.packageManager.getPackageInfo(context.packageName, 0)
        if (android.os.Build.VERSION.SDK_INT >= 28) info.longVersionCode else info.versionCode.toLong()
    } catch (e: Exception) {
        0L
    }

    private fun ZipOutputStream.putText(name: String, text: String) {
        putNextEntry(ZipEntry(name))
        write(text.toByteArray(Charsets.UTF_8))
        closeEntry()
    }

    private fun ZipOutputStream.putFile(name: String, file: File) {
        putNextEntry(ZipEntry(name).apply { time = file.lastModified() })
        FileInputStream(file).use { it.copyTo(this) }
        closeEntry()
    }
}
