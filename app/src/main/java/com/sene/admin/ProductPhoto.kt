package com.sene.admin

/**
 * Foto de producto (2026-12-27): VENTAS la manda en el campo FOTO de un
 * evento de producto (MC/SI/IE/IS/PD/CO) como JPEG pequeño en base64
 * estándar, sin saltos de línea y sin el prefijo data: (se acepta con
 * prefijo por si llega así). Quitar la foto se pide con FOTO=- (o FOTO=0):
 * un campo vacío no puede viajar en el protocolo [EC].
 *
 * Kotlin puro (sin Android) para probarlo en JVM. Regla de oro: una foto
 * inválida, enorme o que no sea JPEG se IGNORA y se conserva la anterior;
 * nunca deja el evento en ERROR ni atora el sync (la foto es un adorno,
 * el precio/stock del mismo evento sí se aplican).
 */
object ProductPhoto {

    /** Tope del JPEG ya decodificado: ~60 KB, como lo manda VENTAS. */
    const val MAX_BYTES = 60 * 1024

    /** Largo máximo del texto base64 de un JPEG de [MAX_BYTES]. */
    const val MAX_BASE64_LENGTH = ((MAX_BYTES + 2) / 3) * 4

    private const val DATA_PREFIX = "data:image/jpeg;base64,"

    /** True si el campo FOTO pide quitar la foto guardada. */
    fun isClear(raw: String?): Boolean {
        val value = raw?.trim().orEmpty()
        return value == "-" || value == "0"
    }

    /**
     * Base64 limpio y válido, o null si no sirve: vacío, más grande que
     * [MAX_BYTES], caracteres fuera del alfabeto estándar, relleno mal
     * puesto o no empieza como JPEG (FF D8 FF = "/9j/" en base64).
     * No decodifica la imagen: eso lo hace la pantalla con límites.
     */
    fun normalize(raw: String?): String? {
        if (raw.isNullOrBlank()) return null
        var value = raw.trim()
        if (value.startsWith(DATA_PREFIX, ignoreCase = true)) {
            value = value.substring(DATA_PREFIX.length)
        }
        // Sin espacios ni saltos: en un [EC] no viajan, pero una foto
        // elegida en este teléfono o reenviada podría traerlos.
        value = value.filterNot { it.isWhitespace() }
        if (value.length < 4 || value.length > MAX_BASE64_LENGTH) return null
        if (value.length % 4 != 0) return null
        if (!value.startsWith("/9j/")) return null
        val padding = when {
            value.endsWith("==") -> 2
            value.endsWith("=") -> 1
            else -> 0
        }
        val body = if (padding == 0) value else value.dropLast(padding)
        if (body.any { it !in 'A'..'Z' && it !in 'a'..'z' && it !in '0'..'9' && it != '+' && it != '/' }) {
            return null
        }
        val decodedBytes = value.length / 4 * 3 - padding
        if (decodedBytes <= 0 || decodedBytes > MAX_BYTES) return null
        return value
    }

    /**
     * Qué foto queda tras aplicar el campo FOTO [raw] sobre la [current]:
     * sin campo se conserva; FOTO=-/0 la quita; una válida la reemplaza;
     * una inválida se ignora y se conserva la anterior.
     */
    fun resolve(raw: String?, current: String): String = when {
        raw == null -> current
        isClear(raw) -> ""
        else -> normalize(raw) ?: current
    }
}
