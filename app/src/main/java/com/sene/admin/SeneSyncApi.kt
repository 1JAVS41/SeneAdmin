package com.sene.admin

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

/**
 * Receptor [SYNC] — transporte hacia SERVER-SENE.
 *
 * Contrato fijo (lo implementa el otro agente en paralelo; NO se cambia
 * aquí): base https://server-sene-api.nagavs28.workers.dev
 * - POST /sync/pending {installation_id, limit?, after_seq?}
 *   -> {ok:true, batch, count, package, has_more, next_after_seq}
 *      (package es el texto [SYNC] o null)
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
 * M18 (auditoría 2026-12-07): cada respuesta que pasa por [post] deja
 * guardada la hora verificada del servidor (cabecera Date), y la firma
 * de la siguiente llamada usa esa hora en vez del reloj del teléfono
 * (ver [SeneSyncSigner] y [VerifiedServerTime]).
 *
 * Reutiliza ServerPairing.postRaw (misma base, mismo timeout de 12 s). No se
 * abre ninguna pantalla ni se consulta nada más al servidor.
 */
object SeneSyncApi {

    data class PendingResult(
        val ok: Boolean,
        val batch: String?,
        val packageText: String?,
        val error: String?,
        /** M15 (auditoría 2026-12-07): paginación por seq (M26): si
         * es true queda otra página y se pide con [nextAfterSeq]. */
        val hasMore: Boolean = false,
        val nextAfterSeq: Long? = null
    )

    data class AckResult(val ok: Boolean, val stillPending: Int)

    /**
     * Resultado de subir un paquete de SeneAdmin (M22, auditoría
     * 2026-12-07): el servidor responde ok:true aunque algún evento
     * fuera conflicto y no se guardara, así que "sent" solo ya no
     * basta para borrar el paquete: solo se borra si
     * stored + duplicates == received y no hay conflictos.
     */
    data class UploadResult(
        val sent: Boolean,
        val stored: Int = 0,
        val received: Int = 0,
        val conflicts: List<String> = emptyList(),
        /** Reenvíos con el mismo contenido (ya estaban guardados). */
        val duplicates: Int = 0,
        /** M1: eventos que el servidor rechazó por inválidos. */
        val invalid: List<String> = emptyList()
    )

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
            // M18 (auditoría 2026-12-07): cada respuesta del servidor deja
            // su hora verificada guardada (cabecera Date en "_server_time"),
            // antes de mirar el estado: también una 401 trae Date y sirve
            // para firmar bien la siguiente llamada.
            VerifiedServerTime.recordFromResponse(context, response)
            val status = response.optInt("_http_status", 0)
            if (status !in 200..299) return null
            response
        } catch (_: Exception) {
            // Sin internet o servidor caído: no hay pendientes que procesar
            // ahora; la cola se conserva en el servidor y se reintenta luego.
            null
        }
    }

    /**
     * Pide los eventos pendientes de este negocio. Con [afterSeq] se
     * pide la página siguiente a esa secuencia (M15, bucle con cursor
     * en SeneSyncReceiver.syncBlocking); sin él, la primera página.
     */
    fun fetchPending(context: Context, installationId: String, limit: Int = 100, afterSeq: Long? = null): PendingResult {
        val payload = JSONObject()
            .put("installation_id", installationId)
            .put("limit", limit)
        if (afterSeq != null) payload.put("after_seq", afterSeq)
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
        val nextAfterSeq = if (response.has("next_after_seq") && !response.isNull("next_after_seq")) {
            response.optLong("next_after_seq")
        } else {
            null
        }
        return PendingResult(
            ok = true,
            batch = response.optString("batch").ifBlank { null },
            packageText = packageText?.ifBlank { null },
            error = null,
            hasMore = response.optBoolean("has_more", false),
            nextAfterSeq = nextAfterSeq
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
     * SENE VENTAS con POST /sync/upload. El servidor acepta
     * FROM=SENEADMIN desde 2026-12-02. Devuelve cuántos eventos se
     * recibieron, cuántos se guardaron y cuáles fueron conflicto (M22):
     * con ok:true pero stored < received, el paquete NO se borra (ver
     * SeneSyncReceiver.flushAdminOutbox). Sin respuesta del servidor,
     * sent=false.
     */
    fun uploadAdminPackage(context: Context, installationId: String, packageText: String): UploadResult {
        val payload = JSONObject()
            .put("installation_id", installationId)
            .put("package", packageText)
        val response = post(context, "/sync/upload", payload) ?: return UploadResult(false)
        if (!response.optBoolean("ok", false)) return UploadResult(false)
        fun idList(vararg keys: String): List<String> {
            val out = mutableListOf<String>()
            for (key in keys) {
                val arr = response.optJSONArray(key)
                if (arr != null) {
                    for (i in 0 until arr.length()) {
                        // Puede venir como texto o como objeto con id.
                        val item = arr.opt(i)
                        val id = when (item) {
                            is JSONObject -> item.optString("id")
                                .ifBlank { item.optString("event_id") }
                            else -> arr.optString(i)
                        }
                        if (id.isNotBlank()) out.add(id) else out.add(key)
                    }
                } else if (response.has(key)) {
                    // Conteo suelto (invalid=2): se representa para que
                    // el paquete no se borre aunque no traiga los ids.
                    val count = response.optInt(key, 0)
                    repeat(count.coerceAtLeast(0)) { out.add(key) }
                }
            }
            return out
        }
        return UploadResult(
            sent = true,
            stored = response.optInt("stored", 0),
            received = response.optInt("received", 0),
            conflicts = idList("conflicts"),
            duplicates = response.optInt("duplicates", 0),
            // M1: nombres posibles del rechazo por inválido.
            invalid = idList("invalid", "invalids", "rejected", "errors")
        )
    }
}
