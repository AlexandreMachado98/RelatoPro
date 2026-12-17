package com.relatopro.app.update

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.os.Build
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** Resultado da instalação da atualização, para a tela de Configurações mostrar se algo deu errado. */
object InstallEvents {
    private val _failure = MutableStateFlow<String?>(null)
    val failure: StateFlow<String?> = _failure.asStateFlow()

    fun report(message: String?) {
        _failure.value = message
    }
}

/**
 * Recebe o resultado da sessão do instalador do Android. Quando o Android pede confirmação
 * (primeira atualização feita pelo app, Android antes do 12 ou permissão nova), abre essa tela.
 * Em caso de sucesso, o Android fecha o app e a versão nova abre no próximo toque no ícone.
 */
class InstallResultReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        when (intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)) {
            PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                val confirm = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    intent.getParcelableExtra(Intent.EXTRA_INTENT, Intent::class.java)
                } else {
                    @Suppress("DEPRECATION")
                    intent.getParcelableExtra(Intent.EXTRA_INTENT)
                }
                if (confirm != null) {
                    try {
                        context.startActivity(confirm.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                        InstallEvents.report(null)
                    } catch (e: Exception) {
                        InstallEvents.report("Toque em Instalar agora para concluir a atualização.")
                    }
                }
            }
            PackageInstaller.STATUS_SUCCESS -> InstallEvents.report(null)
            PackageInstaller.STATUS_FAILURE_ABORTED -> InstallEvents.report("Atualização cancelada. Toque em Instalar agora para tentar de novo.")
            PackageInstaller.STATUS_FAILURE_STORAGE -> InstallEvents.report("Celular sem espaço para atualizar. Libere espaço e tente de novo.")
            PackageInstaller.STATUS_FAILURE_CONFLICT, PackageInstaller.STATUS_FAILURE_INCOMPATIBLE -> InstallEvents.report(
                "O Android recusou a atualização: a versão nova foi assinada com outra chave. " +
                    "Confira o segredo RELATOPRO_KEYSTORE_BASE64 no GitHub (veja o README)."
            )
            else -> InstallEvents.report(
                "Não foi possível atualizar: " +
                    (intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE) ?: "erro do instalador do Android") + "."
            )
        }
    }
}
