package com.relatopro.app.update

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.net.Uri
import android.os.Build
import android.os.SystemClock
import android.provider.Settings
import androidx.core.content.FileProvider
import com.relatopro.app.BuildConfig
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL

/** Versão publicada nas releases do GitHub. */
data class AvailableUpdate(
    val versionCode: Int,
    val versionName: String,
    val assetApiUrl: String,
    val sizeBytes: Long,
)

sealed interface UpdateState {
    data object Idle : UpdateState
    data object Checking : UpdateState
    data object UpToDate : UpdateState
    data class Downloading(val update: AvailableUpdate, val progress: Float) : UpdateState
    data class Ready(val update: AvailableUpdate, val apk: File) : UpdateState
    data object NoRelease : UpdateState
    data class Error(val message: String) : UpdateState
}

/**
 * Atualizador do app, no mesmo modelo do app do CHECK-ON:
 * 1. com o app aberto, ele verifica sozinho a cada 30 minutos (e também no botão "Verificar atualizações");
 * 2. se houver versão nova nas releases do GitHub (publicadas pelo workflow .github/workflows/release.yml),
 *    o APK é baixado na hora;
 * 3. "Instalar agora" usa o instalador nativo do Android (PackageInstaller): a versão nova entra por cima
 *    da atual, sem desinstalar, e os relatórios continuam no celular. No Android 12 ou mais novo, quando a
 *    versão atual também foi instalada pelo RelatoPro, nem é preciso confirmar.
 *
 * O repositório é público, então a consulta é feita sem login (limite do GitHub: 60 consultas por hora,
 * de sobra para quem só verifica pelo botão).
 */
object AppUpdater {
    private const val TIMEOUT_MS = 20_000
    private const val AUTO_INTERVAL_MS = 30 * 60 * 1000L
    private var lastAutoCheck = 0L
    private val APK_NAME = Regex("""RelatoPro-(\d+)\.apk""")

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val _state = MutableStateFlow<UpdateState>(UpdateState.Idle)
    val state: StateFlow<UpdateState> = _state.asStateFlow()

    val installedVersionName: String get() = BuildConfig.VERSION_NAME
    val installedVersionCode: Int get() = BuildConfig.VERSION_CODE

    /**
     * Verificação automática: chamada pela MainActivity enquanto o app está aberto. Consulta o GitHub
     * no máximo a cada [AUTO_INTERVAL_MS] e, quando há versão nova, baixa e instala sozinha.
     */
    fun checkAutomatically(context: Context) {
        val now = SystemClock.elapsedRealtime()
        if (lastAutoCheck != 0L && now - lastAutoCheck < AUTO_INTERVAL_MS) return
        lastAutoCheck = now
        checkNow(context, autoInstall = true)
    }

    /** Procura versão nova e, se houver, já baixa o APK (e instala, se [autoInstall]). */
    fun checkNow(context: Context, autoInstall: Boolean = false) {
        val current = _state.value
        if (current is UpdateState.Checking || current is UpdateState.Downloading) return
        val appContext = context.applicationContext
        InstallEvents.report(null)
        _state.value = UpdateState.Checking

        scope.launch {
            try {
                val latest = withContext(Dispatchers.IO) { fetchLatestRelease(appContext) }
                if (latest == null || latest.versionCode <= installedVersionCode) {
                    _state.value = UpdateState.UpToDate
                    return@launch
                }
                // Já baixada antes (ex.: a instalação foi cancelada): não baixa de novo.
                val apk = if (current is UpdateState.Ready &&
                    current.update.versionCode == latest.versionCode && current.apk.exists()
                ) {
                    current.apk
                } else {
                    _state.value = UpdateState.Downloading(latest, 0f)
                    withContext(Dispatchers.IO) {
                        downloadApk(appContext, latest) { progress ->
                            _state.value = UpdateState.Downloading(latest, progress)
                        }
                    }
                }
                _state.value = UpdateState.Ready(latest, apk)
                // Na 1ª vez o Android exige a permissão "instalar apps desta fonte"; até lá, o
                // AutoUpdateDialog pede a permissão e instala.
                if (autoInstall && canInstall(appContext)) install(appContext, apk)
            } catch (e: NoReleaseException) {
                _state.value = UpdateState.NoRelease
            } catch (e: Exception) {
                e.printStackTrace()
                _state.value = UpdateState.Error(e.message ?: "Não foi possível verificar atualizações.")
            }
        }
    }

    /** O Android já deixa o RelatoPro instalar atualizações? (Na 1ª vez pede "instalar apps desta fonte".) */
    fun canInstall(context: Context): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.O || context.packageManager.canRequestPackageInstalls()

    /** Tela do Android para permitir que o RelatoPro instale a atualização. */
    fun permissionIntent(context: Context): Intent =
        Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${context.packageName}"))

    /**
     * Instala pelo instalador nativo do Android (sessão do PackageInstaller). O resultado chega no
     * [InstallResultReceiver], que abre a confirmação quando o Android pede. Ao terminar, o Android
     * fecha o app e a versão nova abre no próximo toque no ícone. Se a sessão não puder ser criada,
     * cai no instalador comum (tela "Instalar").
     */
    fun install(context: Context, apk: File) {
        InstallEvents.report(null)
        try {
            installWithSession(context, apk)
        } catch (e: Exception) {
            e.printStackTrace()
            context.startActivity(installIntent(context, apk))
        }
    }

    private fun installWithSession(context: Context, apk: File) {
        val installer = context.packageManager.packageInstaller
        val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL).apply {
            setAppPackageName(context.packageName)
            setSize(apk.length())
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED)
            }
        }
        val sessionId = installer.createSession(params)
        try {
            installer.openSession(sessionId).use { session ->
                apk.inputStream().use { input ->
                    session.openWrite("relatopro.apk", 0, apk.length()).use { output ->
                        input.copyTo(output)
                        session.fsync(output)
                    }
                }
                val flags = PendingIntent.FLAG_UPDATE_CURRENT or
                    (if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) PendingIntent.FLAG_MUTABLE else 0)
                val callback = PendingIntent.getBroadcast(
                    context, sessionId, Intent(context, InstallResultReceiver::class.java), flags
                )
                session.commit(callback.intentSender)
            }
        } catch (e: Exception) {
            runCatching { installer.abandonSession(sessionId) }
            throw e
        }
    }

    private fun installIntent(context: Context, apk: File): Intent {
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", apk)
        return Intent(Intent.ACTION_VIEW)
            .setDataAndType(uri, "application/vnd.android.package-archive")
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
    }

    // ── GitHub ──────────────────────────────────────────────────────────

    private fun fetchLatestRelease(context: Context): AvailableUpdate? {
        val url = URL("https://api.github.com/repos/${BuildConfig.UPDATE_REPO}/releases/latest")
        val connection = (url.openConnection() as HttpURLConnection).apply {
            connectTimeout = TIMEOUT_MS
            readTimeout = TIMEOUT_MS
            setRequestProperty("Accept", "application/vnd.github+json")
            setRequestProperty("User-Agent", "RelatoPro-Updater")
        }
        try {
            when (connection.responseCode) {
                HttpURLConnection.HTTP_OK -> Unit
                HttpURLConnection.HTTP_NOT_FOUND -> throw NoReleaseException()
                HttpURLConnection.HTTP_FORBIDDEN, 429 ->
                    throw IllegalStateException("O GitHub limitou as consultas por agora. Tente de novo em uma hora.")
                else -> throw IllegalStateException("O GitHub respondeu ${connection.responseCode}. Tente de novo mais tarde.")
            }
            val json = JSONObject(connection.inputStream.bufferedReader().use { it.readText() })
            val assets = json.optJSONArray("assets") ?: return null
            for (i in 0 until assets.length()) {
                val asset = assets.getJSONObject(i)
                val match = APK_NAME.matchEntire(asset.optString("name")) ?: continue
                return AvailableUpdate(
                    versionCode = match.groupValues[1].toInt(),
                    versionName = json.optString("tag_name").removePrefix("v"),
                    assetApiUrl = asset.getString("url"),
                    sizeBytes = asset.optLong("size", -1L),
                )
            }
            return null
        } finally {
            connection.disconnect()
        }
    }

    private fun downloadApk(context: Context, update: AvailableUpdate, onProgress: (Float) -> Unit): File {
        // A API devolve um redirecionamento para um link temporário de download, seguido manualmente abaixo.
        val apiConnection = (URL(update.assetApiUrl).openConnection() as HttpURLConnection).apply {
            connectTimeout = TIMEOUT_MS
            readTimeout = TIMEOUT_MS
            instanceFollowRedirects = false
            setRequestProperty("Accept", "application/octet-stream")
            setRequestProperty("User-Agent", "RelatoPro-Updater")
        }
        val connection = when (apiConnection.responseCode) {
            HttpURLConnection.HTTP_OK -> apiConnection
            HttpURLConnection.HTTP_MOVED_PERM, HttpURLConnection.HTTP_MOVED_TEMP, 303, 307, 308 -> {
                val location = apiConnection.getHeaderField("Location")
                    ?: throw IllegalStateException("Link de download da atualização ausente.")
                apiConnection.disconnect()
                (URL(location).openConnection() as HttpURLConnection).apply {
                    connectTimeout = TIMEOUT_MS
                    readTimeout = TIMEOUT_MS
                    setRequestProperty("User-Agent", "RelatoPro-Updater")
                }
            }
            else -> throw IllegalStateException("O GitHub respondeu ${apiConnection.responseCode} ao baixar a atualização.")
        }

        val dir = File(context.cacheDir, "updates").apply { mkdirs() }
        dir.listFiles()?.forEach { it.delete() } // só a versão mais nova fica guardada
        val apk = File(dir, "RelatoPro-${update.versionCode}.apk")
        try {
            if (connection.responseCode != HttpURLConnection.HTTP_OK) {
                throw IllegalStateException("Download recusado (${connection.responseCode}).")
            }
            val total = connection.contentLengthLong.takeIf { it > 0 } ?: update.sizeBytes
            connection.inputStream.use { input ->
                FileOutputStream(apk).use { output ->
                    val buffer = ByteArray(64 * 1024)
                    var copied = 0L
                    while (true) {
                        val read = input.read(buffer)
                        if (read < 0) break
                        output.write(buffer, 0, read)
                        copied += read
                        if (total > 0) onProgress((copied.toFloat() / total).coerceIn(0f, 1f))
                    }
                }
            }
            if (update.sizeBytes > 0 && apk.length() != update.sizeBytes) {
                throw IllegalStateException("Download incompleto. Tente de novo.")
            }
        } catch (e: Exception) {
            apk.delete()
            throw e
        } finally {
            connection.disconnect()
        }
        return apk
    }
}

/** Nenhuma versão publicada ainda nas releases do GitHub. */
private class NoReleaseException : Exception()
