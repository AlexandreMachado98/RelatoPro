package com.relatopro.app.ui.screens.settings

import android.content.Context
import android.net.Uri
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.relatopro.app.backup.BackupManager
import com.relatopro.app.data.local.RelatoProDatabase
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import javax.inject.Inject

sealed interface BackupUiState {
    data object Idle : BackupUiState
    data object Exporting : BackupUiState
    data class Exported(val summary: BackupManager.BackupSummary) : BackupUiState
    data object Reading : BackupUiState
    /** Backup lido e validado; aguardando o usuário confirmar a substituição dos dados. */
    data class ConfirmRestore(val prepared: BackupManager.PreparedRestore) : BackupUiState
    data object Restoring : BackupUiState
    data class Error(val message: String) : BackupUiState
}

@HiltViewModel
class BackupViewModel @Inject constructor(
    @ApplicationContext private val context: Context,
    private val database: RelatoProDatabase,
) : ViewModel() {

    private val _state = MutableStateFlow<BackupUiState>(BackupUiState.Idle)
    val state: StateFlow<BackupUiState> = _state.asStateFlow()

    private val _lastBackupAt = MutableStateFlow(BackupManager.lastBackupAt(context))
    val lastBackupAt: StateFlow<Long> = _lastBackupAt.asStateFlow()

    val busy: Boolean
        get() = _state.value.let {
            it is BackupUiState.Exporting || it is BackupUiState.Reading || it is BackupUiState.Restoring
        }

    fun export(target: Uri) {
        if (busy) return
        _state.value = BackupUiState.Exporting
        viewModelScope.launch {
            _state.value = try {
                val summary = BackupManager.export(context, database, target)
                _lastBackupAt.value = BackupManager.lastBackupAt(context)
                BackupUiState.Exported(summary)
            } catch (e: BackupManager.BackupException) {
                BackupUiState.Error(e.message ?: "Falha ao criar o backup.")
            } catch (e: Exception) {
                BackupUiState.Error("Falha ao criar o backup: ${e.message ?: e.javaClass.simpleName}")
            }
        }
    }

    fun read(source: Uri) {
        if (busy) return
        _state.value = BackupUiState.Reading
        viewModelScope.launch {
            _state.value = try {
                BackupUiState.ConfirmRestore(BackupManager.prepareRestore(context, source))
            } catch (e: BackupManager.BackupException) {
                BackupUiState.Error(e.message ?: "Arquivo de backup inválido.")
            } catch (e: Exception) {
                BackupUiState.Error("Arquivo de backup inválido: ${e.message ?: e.javaClass.simpleName}")
            }
        }
    }

    fun cancelRestore() {
        (_state.value as? BackupUiState.ConfirmRestore)?.let { BackupManager.discard(it.prepared) }
        _state.value = BackupUiState.Idle
    }

    fun confirmRestore() {
        val pending = _state.value as? BackupUiState.ConfirmRestore ?: return
        _state.value = BackupUiState.Restoring
        viewModelScope.launch {
            try {
                BackupManager.applyRestore(context, database, pending.prepared)
                BackupManager.restartApp(context)
            } catch (e: Exception) {
                // O banco já foi fechado: só reabrindo o app ele volta a funcionar.
                _state.value = BackupUiState.Error(
                    (e.message ?: "Falha ao restaurar o backup.") + " O app será reiniciado."
                )
                kotlinx.coroutines.delay(3500)
                BackupManager.restartApp(context)
            }
        }
    }

    fun dismissMessage() {
        if (!busy && _state.value !is BackupUiState.ConfirmRestore) _state.value = BackupUiState.Idle
    }

    override fun onCleared() {
        (_state.value as? BackupUiState.ConfirmRestore)?.let { BackupManager.discard(it.prepared) }
    }
}
