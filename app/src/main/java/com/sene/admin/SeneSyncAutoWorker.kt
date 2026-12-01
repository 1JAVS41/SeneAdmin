package com.sene.admin

import android.content.Context
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.Worker
import androidx.work.WorkerParameters
import java.util.concurrent.TimeUnit

/**
 * Recepción automática [SYNC] — Worker periódico cada 15 minutos.
 *
 * Orden del dueño (2026-11-30): SeneAdmin debe recibir solo lo de SENE
 * VENTAS, sin apretar ningún botón. El aviso instantáneo es el push FCM
 * (ver SeneFcmService): este Worker queda SOLO de respaldo por si algún
 * aviso no llega. El botón "SINCRONIZAR AHORA" del tablero y el botón
 * "SINCRONIZAR" de Asistencias se quitaron, igual que la revisión al
 * abrir el tablero (syncIfDue).
 *
 * Cada ciclo ejecuta el mismo ciclo que SeneSyncReceiver.syncBlocking:
 * pedir pendientes → interpretar → guardar en local idempotente →
 * responder ACK. Solo con red (NetworkType.CONNECTED); si no hay vínculo
 * con SENE VENTAS, syncBlocking termina sin llamar al servidor.
 *
 * 15 minutos es el mínimo que Android permite para trabajo periódico.
 * Si un ciclo falla (sin red, servidor caído), no se pide reintento
 * inmediato: el siguiente ciclo (15 min) lo vuelve a intentar, para no
 * gastar tráfico. La hora de "Última sincronización" solo avanza cuando
 * el ciclo aplicó al menos un evento nuevo (ver SeneSyncReceiver).
 */
class SeneSyncAutoWorker(
    context: Context,
    params: WorkerParameters
) : Worker(context, params) {
    override fun doWork(): Result {
        return try {
            SeneSyncReceiver.syncBlocking(applicationContext)
            Result.success()
        } catch (_: Exception) {
            // El siguiente ciclo lo reintenta; no se insiste ahora.
            Result.success()
        }
    }
}

object SeneSyncAutoScheduler {
    private const val UNIQUE_WORK = "sene_sync_automatic_pull"

    /** Programa el ciclo sin duplicarlo al abrir varias veces la aplicación. */
    fun ensureScheduled(context: Context) {
        val request = PeriodicWorkRequestBuilder<SeneSyncAutoWorker>(15, TimeUnit.MINUTES)
            .setConstraints(
                Constraints.Builder()
                    .setRequiredNetworkType(NetworkType.CONNECTED)
                    .build()
            )
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 15, TimeUnit.MINUTES)
            .build()
        WorkManager.getInstance(context.applicationContext).enqueueUniquePeriodicWork(
            UNIQUE_WORK,
            ExistingPeriodicWorkPolicy.KEEP,
            request
        )
    }
}
