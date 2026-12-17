package com.relatopro.app.update

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext

/**
 * Só aparece na 1ª atualização automática: o Android exige que o usuário permita que o RelatoPro
 * instale apps. Depois de permitido, as próximas versões instalam sozinhas.
 */
@Composable
fun AutoUpdateDialog() {
    val context = LocalContext.current
    val state by AppUpdater.state.collectAsState()
    var dismissedVersion by remember { mutableStateOf(-1) }

    val permissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) {
        val ready = AppUpdater.state.value as? UpdateState.Ready
        if (ready != null && AppUpdater.canInstall(context)) AppUpdater.install(context, ready.apk)
    }

    val ready = state as? UpdateState.Ready ?: return
    if (AppUpdater.canInstall(context) || dismissedVersion == ready.update.versionCode) return

    AlertDialog(
        onDismissRequest = { dismissedVersion = ready.update.versionCode },
        title = { Text("Atualização ${ready.update.versionName} baixada") },
        text = {
            Text(
                "Para o RelatoPro se atualizar sozinho, o Android pede uma permissão só desta vez: " +
                    "ative \"Permitir desta fonte\" e volte. Seus relatórios continuam no celular."
            )
        },
        confirmButton = {
            TextButton(onClick = { permissionLauncher.launch(AppUpdater.permissionIntent(context)) }) {
                Text("Permitir e instalar")
            }
        },
        dismissButton = {
            TextButton(onClick = { dismissedVersion = ready.update.versionCode }) { Text("Depois") }
        }
    )
}
