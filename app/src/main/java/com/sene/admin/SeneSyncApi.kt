package com.sene.admin

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

/**
 * Receptor [SYNC] — transporte hacia SERVER-SENE.
 *
 * Contrato fijo (lo implementa el otro agente en paralelo; NO se cambia
 * aquí): base https://server-sene-api.nagavs28.workers.dev
 * - POST /sync/pending {installation_id, limit?}
 *   -> {ok:true, batch, count, package} (package es el texto [SYNC] o null)
 * - POST /sync/ack {installation_id, batch, ok:[ids], error:[ids]}
 *   -> {ok:true, batch, acked:[...], still_pending:N}
 *
 * Autenticación por installation_id (el negocio con licencia vigente, el
 * mismo que llegó por QR y guarda GuardianConfigStore). El transporte es
 * JSON; el texto ACK del protocolo (§7) se construye con
 * [SeneSyncProtocol.buildAckText] y se guarda en el registro local del
 * sync para depuración.
 *
 * Firma HMAC (A13, auditoría 2026-12-06): cada llamada /sync/... sale
 * firmada con [SeneSyncSigner] cuando hay código de activación guardado
 * (ActivationCodeStore): X-Sene-Signature / X-Sene-Timestamp, mensaje
 * "<timestamp>\n<POST>\n<path>\n<body>" con el cuerpo tal cual se envía.
 * Sin código guardado la llamada sale sin firmar, como antes (modo
 * transición del servidor). Todas las llamadas /sync/... de SeneAdmin
 * pasan por [post]: pending, ack, upload y register-push. SeneAdmin no
 * llama a /sync/status (eso lo hace VENTAS).
 *
 * Reutiliza ServerPairing.postRaw (misma base, mismo timeout de 12 s). No se
 * abre ninguna pantalla ni se consulta nada más al servidor.
 */
object SeneSyncApi {

    data class PendingResult(
        val ok: Boolean,
        val batch: String?,
        val packageText: String?,
        val error: String?
    )

    data class AckResult(val ok: Boolean, val stillPending: Int)

    /**
     * Todas las llamadas /sync/... pasan por aquí. El cuerpo se serializa
     * una sola vez y se firma exactamente ese texto: lo que se firma es
     * lo que sale por el cable, byte por byte (A13). Sin código de
     * activación guardado, la llamada sale sin firmar (transición).
     */
    private fun post(context: Context, path: String, payload: JSONObject): JSONObject? {
        return try {
            val bodyText = payload.toString()
            val headers = SeneSyncSigner.headersFor(context, "POST", path, bodyText)
                ?: emptyMap()
            val response = ServerPairing.postRaw(path, bodyText, headers)
            val status = response.optInt("_http_status", 0)
            if (status !in 200..299) return null
            response
        } catch (_: Exception) {
            // Sin internet o servidor caído: no hay pendientes que procesar
            // ahora; la cola se conserva en el servidor y se reintenta luego.
            null
        }
    }

    /** Pide los eventos pendientes de este negocio. */
    fun fetchPending(context: Context, installationId: String, limit: Int = 100): PendingResult {
        val payload = JSONObject()
            .put("installation_id", installationId)
            .put("limit", limit)
        val response = post(context, "/sync/pending", payload)
            ?: return PendingResult(false, null, null, "No se pudo contactar al servidor.")
        if (!response.optBoolean("ok", false)) {
            return PendingResult(
                false, null, null,
                response.optString("error", "El servidor rechazó la solicitud.").ifBlank {
                    "El servidor rechazó la solicitud."
                }
            )
        }
        val packageText = if (response.isNull("package")) null else response.optString("package")
        return PendingResult(
            ok = true,
            batch = response.optString("batch").ifBlank { null },
            packageText = packageText?.ifBlank { null },
            error = null
        )
    }

    /**
     * Registra el token FCM de este teléfono para recibir el push de
     * novedades [SYNC] al instante. El servidor solo lo acepta si el
     * installationId tiene licencia vigente (lo implementa el otro agente
     * en paralelo: POST /sync/register-push {installation_id, fcm_token}).
     * True solo si el servidor respondió 2xx con ok:true.
     */
    fun registerPushToken(context: Context, installationId: String, fcmToken: String): Boolean {
        val payload = JSONObject()
            .put("installation_id", installationId)
            .put("fcm_token", fcmToken)
        val response = post(context, "/sync/register-push", payload) ?: return false
        return response.optBoolean("ok", false)
    }

    /** Confirma qué eventos se guardaron (OK) y cuáles fallaron (ERROR). */
    fun sendAck(context: Context, installationId: String, batch: String, okIds: List<String>, errorIds: List<String>): AckResult {
        val payload = JSONObject()
            .put("installation_id", installationId)
            .put("batch", batch)
            .put("ok", JSONArray(okIds))
            .put("error", JSONArray(errorIds))
        val response = post(context, "/sync/ack", payload) ?: return AckResult(false, -1)
        if (!response.optBoolean("ok", false)) return AckResult(false, -1)
        return AckResult(ok = true, stillPending = response.optInt("still_pending", -1))
    }

    /**
     * Camino inverso (cambio 6): sube un paquete [SYNC] de SeneAdmin a
     * SENE VENTAS con POST /sync/upload. Hoy el servidor lo rechaza
     * (FROM debe ser VENTAS): false en ese caso y el paquete queda en la
     * bandeja de salida para reintentarlo luego. True solo con ok:true.
     */
    fun uploadAdminPackage(context: Context, installationId: String, packageText: String): Boolean {
        val payload = JSONObject()
            .put("installation_id", installationId)
            .put("package", packageText)
        val response = post(context, "/sync/upload", payload) ?: return false
        return response.optBoolean("ok", false)
    }
}
