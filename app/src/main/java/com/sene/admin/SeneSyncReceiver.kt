package com.sene.admin

import android.content.Context

/**
 * Receptor [SYNC] — orquesta pedir pendientes, interpretar, guardar local
 * idempotente y responder ACK.
 *
 * Flujo (protocolo §2 y §6):
 * 1. Pide pendientes a SERVER-SENE (POST /sync/pending).
 * 2. Interpreta el paquete [SYNC] con SeneSyncProtocol.
 * 3. Aplica cada evento [EC] con SeneSyncApplier sobre los almacenes
 *    locales (idempotente por ID de evento).
 * 4. Responde ACK (POST /sync/ack) solo con lo realmente guardado.
 * 5. Guarda la fecha/hora del último sync con éxito en la misma fuente que
 *    lee el tablero ("Última sincronización").
 *
 * Cuándo se comunica con el servidor (protocolo §6): solo cuando hay
 * pendientes que recibir, por sync manual, por revisión automática cada 3 h
 * o para el ACK. Las pantallas normales (inventario, ventas, reportes,
 * búsquedas) siguen leyendo solo los almacenes locales y no llaman aquí.
 *
 * Disparo automático: NO se crea un Worker nuevo. SeneAdmin ya tiene
 * SeneAdminAutoSyncWorker (cada 2 h, para solicitudes de nómina) y el
 * tablero se abre a diario; la revisión [SYNC] se hace al abrir el tablero
 * si pasaron más de 3 h desde el último sync con éxito
 * ([syncIfDue]). Un segundo Worker periódico añadiría otra llamada
 * programada al servidor aunque la app no se use, contra la regla del dueño
 * de mantener el tráfico mínimo. Si el dueño quiere revisión en segundo
 * plano sin abrir la app, el siguiente paso es enganchar [syncBlocking] al
 * Worker que ya existe, no crear otro.
 */
object SeneSyncReceiver {

    /** Revisión automática cada 3 horas (diccionario §8: paquete cada 3 h). */
    const val AUTO_SYNC_INTERVAL_MS = 3L * 60L * 60L * 1000L

    const val SYNC_LIMIT = 100

    data class SyncResult(
        val success: Boolean,
        val batch: String?,
        val okIds: List<String>,
        val errorIds: List<String>,
        val applied: Int,
        val skipped: Int,
        val ackSent: Boolean,
        val message: String
    )

    /** InstallationId del negocio (el que llegó por QR desde SENE VENTAS). */
    fun installationId(context: Context): String? {
        return try {
            GuardianConfigStore.read(context.applicationContext)
                ?.installationId?.trim()?.takeIf { it.isNotBlank() }
        } catch (_: Exception) {
            null
        }
    }

    /** Última sincronización con éxito (misma fuente que el tablero). */
    fun lastSuccessMillis(context: Context): Long =
        SeneSyncStore.lastSuccess(context.applicationContext)

    /** ¿Pasaron más de 3 h desde el último sync con éxito? */
    fun isDue(context: Context): Boolean {
        val last = lastSuccessMillis(context)
        return last <= 0L || System.currentTimeMillis() - last >= AUTO_SYNC_INTERVAL_MS
    }

    /**
     * Revisión automática al abrir el tablero: solo llama al servidor si
     * pasaron más de 3 h y hay vínculo con SENE VENTAS. Sin llamada si no
     * toca. El resultado llega por [onResult] en hilo de fondo.
     */
    fun syncIfDue(context: Context, onResult: ((SyncResult) -> Unit)? = null) {
        if (!isDue(context)) return
        if (installationId(context).isNullOrBlank()) return
        syncNow(context, onResult)
    }

    /**
     * Sincronización manual ("SINCRONIZAR AHORA"). Siempre intenta pedir
     * pendientes. Corre en hilo de fondo; [onResult] se invoca en ese hilo
     * (el llamador lo pasa a la interfaz con runOnUiThread).
     */
    fun syncNow(context: Context, onResult: ((SyncResult) -> Unit)? = null) {
        val app = context.applicationContext
        Thread {
            val result = try {
                syncBlocking(app)
            } catch (e: Exception) {
                SyncResult(
                    success = false, batch = null,
                    okIds = emptyList(), errorIds = emptyList(),
                    applied = 0, skipped = 0, ackSent = false,
                    message = "No se pudo sincronizar: " + (e.message ?: "error")
                )
            }
            try {
                onResult?.invoke(result)
            } catch (_: Exception) {
            }
        }.start()
    }

    /** Un ciclo completo: pedir, interpretar, guardar y confirmar ACK. */
    fun syncBlocking(context: Context): SyncResult {
        val app = context.applicationContext
        val installation = installationId(app)
            ?: return SyncResult(
                success = false, batch = null,
                okIds = emptyList(), errorIds = emptyList(),
                applied = 0, skipped = 0, ackSent = false,
                message = "SeneAdmin aún no está vinculado con SENE VENTAS. " +
                    "Escanea el QR en SENE VENTAS y toca PASAR A SENEADMIN."
            )
        val pending = SeneSyncApi.fetchPending(installation, SYNC_LIMIT)
        if (!pending.ok) {
            return SyncResult(
                success = false, batch = null,
                okIds = emptyList(), errorIds = emptyList(),
                applied = 0, skipped = 0, ackSent = false,
                message = pending.error ?: "No se pudo contactar al servidor."
            )
        }
        val packageText = pending.packageText
        if (packageText.isNullOrBlank()) {
            // Sin pendientes: el ciclo fue exitoso y la hora se actualiza.
            val now = System.currentTimeMillis()
            SeneSyncStore.recordSuccess(app, now, pending.batch.orEmpty(), 0, 0)
            return SyncResult(
                success = true, batch = pending.batch,
                okIds = emptyList(), errorIds = emptyList(),
                applied = 0, skipped = 0, ackSent = true,
                message = "Sin pendientes. Sincronizado."
            )
        }
        val parsed = SeneSyncProtocol.parsePackage(packageText)
        val pkg = parsed.pkg
        if (pkg == null) {
            return SyncResult(
                success = false, batch = pending.batch,
                okIds = emptyList(), errorIds = emptyList(),
                applied = 0, skipped = 0, ackSent = false,
                message = "El paquete recibido no se pudo interpretar: " +
                    (parsed.error ?: "formato inválido") +
                    ". Queda pendiente en el servidor."
            )
        }
        val outcome = SeneSyncApplier.apply(
            pkg, SeneSyncAndroidBackend(app), SeneSyncStore.appliedIds(app)
        )
        // Texto ACK del protocolo (se envía como JSON al servidor y queda en
        // el registro local del sync para depuración).
        @Suppress("UNUSED_VARIABLE")
        val ackText = SeneSyncProtocol.buildAckText(pkg.batch, outcome.ok, outcome.errors)
        val ack = SeneSyncApi.sendAck(installation, pkg.batch, outcome.ok, outcome.errors)
        val appliedCount = outcome.ok.size - outcome.skipped.size
        // La hora se actualiza solo si algo quedó guardado: si todos los
        // eventos fallaron, nada se sincronizó y la línea del tablero no
        // debe decir que sí.
        val somethingSaved = outcome.ok.isNotEmpty()
        if (somethingSaved) {
            SeneSyncStore.recordSuccess(
                app, System.currentTimeMillis(), pkg.batch,
                outcome.ok.size, outcome.errors.size
            )
        }
        val message = when {
            outcome.errors.isEmpty() ->
                "Sincronizado: ${outcome.ok.size} evento(s) guardado(s)" +
                    (if (outcome.skipped.isNotEmpty()) " (${outcome.skipped.size} ya estaban guardados)" else "") +
                    (if (!ack.ok) " · el ACK no llegó al servidor, se reintentará" else "") + "."
            outcome.ok.isEmpty() ->
                "No se pudo guardar ningún evento del paquete (${outcome.errors.size} con error). " +
                    "Quedan pendientes en el servidor."
            else ->
                "Sincronizado parcialmente: ${outcome.ok.size} guardado(s), " +
                    "${outcome.errors.size} con error (quedan pendientes)."
        }
        return SyncResult(
            success = somethingSaved,
            batch = pkg.batch,
            okIds = outcome.ok,
            errorIds = outcome.errors,
            applied = appliedCount,
            skipped = outcome.skipped.size,
            ackSent = ack.ok,
            message = message
        )
    }
}
