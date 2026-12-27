package com.sene.admin

import android.content.Context
import java.security.MessageDigest
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * Firma HMAC-SHA-256 de las llamadas /sync/... (A13, auditoría 2026-12-06).
 *
 * ESQUEMA EXACTO (servidor, worker.js commit 87a9aa08, modo transición):
 * - Clave: SHA-256 del código de activación en claro (32 bytes). El
 *   servidor guarda ese hash en activation_codes.code_hash y prueba
 *   cada código del negocio (el más reciente primero, hasta 10).
 * - Encabezados: X-Sene-Signature = HMAC-SHA-256 en hex (minúsculas);
 *   X-Sene-Timestamp = segundos unix (entero).
 * - Mensaje firmado, byte por byte: "<timestamp>\n<POST>\n<path>\n<body>"
 *   donde <path> es solo el camino (por ejemplo /sync/upload, sin host
 *   ni query) y <body> es el JSON tal cual sale por el cable (sin
 *   re-serializar: se firma lo que se envía).
 * - Tolerancia de reloj del servidor: ±300 s. Con firma presente pero
 *   inválida el servidor responde 401 FIRMA_INVALIDA; sin firma se
 *   acepta (transición).
 *
 * El código normalmente llega en el pase automático de SENE VENTAS y
 * queda guardado (QrReceiveActivity). Si no hay código guardado o
 * firmar falla, [headersFor] devuelve null y la llamada sale sin
 * firmar (transición): la sincronización nunca se rompe por falta de
 * código. Tampoco se lanza ninguna excepción.
 *
 * M18 (auditoría 2026-12-07): el timestamp de la firma es la hora
 * verificada del servidor ([VerifiedServerTime.trustedNowMillis]:
 * fecha Date de la última respuesta + elapsedRealtime transcurrido),
 * no el reloj del teléfono: con el reloj desviado más de 300 s la
 * firma seguiría siendo válida. Si todavía no hay hora verificada
 * guardada (o caducó a las 24 h, o el teléfono se reinició), se usa
 * el reloj del teléfono como antes (fallback, no se rompe el sync).
 */
object SeneSyncSigner {

    /**
     * Encabezados de firma para una llamada, o null si no hay código
     * guardado o no se pudo firmar. [bodyText] debe ser el texto exacto
     * que se va a enviar por el cable.
     */
    fun headersFor(context: Context, method: String, path: String, bodyText: String): Map<String, String>? {
        return try {
            val code = ActivationCodeStore.read(context.applicationContext)?.trim()
                ?.takeIf { it.isNotBlank() } ?: return null
            val keyBytes = MessageDigest.getInstance("SHA-256")
                .digest(code.toByteArray(Charsets.UTF_8))
            val timestamp = (VerifiedServerTime.trustedNowMillis(context.applicationContext)
                ?: System.currentTimeMillis()) / 1000L
            val prefix = "$timestamp\n${method.uppercase()}\n$path\n"
                .toByteArray(Charsets.UTF_8)
            val bodyBytes = bodyText.toByteArray(Charsets.UTF_8)
            val message = prefix + bodyBytes
            val mac = Mac.getInstance("HmacSHA256")
            mac.init(SecretKeySpec(keyBytes, "HmacSHA256"))
            val signature = mac.doFinal(message)
                .joinToString("") { "%02x".format(it) }
            mapOf(
                "X-Sene-Signature" to signature,
                "X-Sene-Timestamp" to timestamp.toString()
            )
        } catch (_: Exception) {
            null
        }
    }
}
