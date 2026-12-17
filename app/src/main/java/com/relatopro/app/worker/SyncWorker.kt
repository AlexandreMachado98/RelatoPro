package com.relatopro.app.worker

import android.content.Context
import androidx.hilt.work.HiltWorker
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import com.relatopro.app.data.local.dao.ReportDao
import dagger.assisted.Assisted
import dagger.assisted.AssistedInject

/**
 * Worker responsável por sincronizar relatórios em segundo plano.
 * O WorkManager garante que isso só será executado quando houver conexão
 * com a internet, sem que o app precise estar aberto.
 */
@HiltWorker
class SyncWorker @AssistedInject constructor(
    @Assisted appContext: Context,
    @Assisted workerParams: WorkerParameters,
    private val reportDao: ReportDao,
) : CoroutineWorker(appContext, workerParams) {

    override suspend fun doWork(): Result {
        // O envio para a nuvem (Google Drive) ainda não foi implementado.
        // Até lá, este worker não altera nada: marcar relatórios como "SYNCED" sem enviá-los
        // fazia o usuário acreditar que tinha backup. Quando o envio existir, atualize apenas
        // a coluna syncStatus do relatório enviado (não o registro inteiro).
        return Result.success()
    }
}
