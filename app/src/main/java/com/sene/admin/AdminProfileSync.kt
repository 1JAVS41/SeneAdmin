package com.sene.admin

import java.security.SecureRandom
import java.text.SimpleDateFormat
import java.util.Locale
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.PBEKeySpec

/**
 * Camino inverso SeneAdmin -> SENE VENTAS (cambio 6, orden del dueño 2026-12-01).
 *
 * Cuando el patrón cambia el perfil de un trabajador en "Modificar perfil",
 * el cambio se manda a SENE VENTAS como un evento TR (el mismo contrato del
 * diccionario v1 §6 que VENTAS usa para mandar perfiles a SeneAdmin), en un
 * paquete [SYNC] con FROM=SENEADMIN y TO=VENTAS.
 *
 * El PIN SÍ viaja (corrección del dueño 2026-12-01 23:09 CST: todo lo
 * que cambie en "Modificar perfil" cambia también en SENE VENTAS). Nunca
 * viaja en claro: SeneAdmin lo convierte al formato de guardado de VENTAS
 * (sal + hash PBKDF2, campos PSL/PPH) y VENTAS lo aplica en su propio
 * formato. Si no se cambió el PIN, no se mandan PSL/PPH y VENTAS conserva
 * el suyo.
 *
 * Campos nuevos (propuesta de extensión del diccionario, opcionales): el
 * horario del trabajador, que el TR original no trae: HE = hora de entrada
 * (HH:mm), HX = hora de salida (HH:mm), TOL = tolerancia en minutos.
 * Si no hay horario, se omiten y VENTAS conserva el suyo.
 *
 * Estado del servidor: desde el 2026-12-02 el servidor ya acepta el
 * camino inverso (FROM=SENEADMIN, TO=VENTAS) con cola por dirección y
 * endpoint de bajada /sync/pending-ventas. El paquete se guarda en una
 * bandeja de salida local y se reintenta con freno (como mucho una vez
 * cada 2 h y una vez al guardar el perfil).
 *
 * Todo en este archivo es Kotlin puro (sin Android) para poder probarlo
 * en JVM sin teléfono.
 */
object AdminProfileSync {

    const val DICT_VERSION = 1

    /** Día de la semana a número del diccionario (1=domingo … 7=sábado). 0 si no se sabe. */
    fun payDayToNumber(raw: String): Int = when (raw.trim().lowercase(Locale("es", "MX"))) {
        "domingo", "1" -> 1
        "lunes", "2" -> 2
        "martes", "3" -> 3
        "miércoles", "miercoles", "4" -> 4
        "jueves", "5" -> 5
        "viernes", "6" -> 6
        "sábado", "sabado", "7" -> 7
        else -> 0
    }

    /** Días laborales por nombre a números del diccionario, ordenados. */
    fun workDaysToNumbers(raw: String): Set<Int> =
        raw.split(Regex("[,;|]"))
            .map { payDayToNumber(it) }
            .filter { it in 1..7 }
            .toSortedSet()

    /** Centavos a pesos con 2 decimales, sin coma flotante (250000 -> "2500.00"). */
    fun moneyCentsToPesos(cents: Long): String {
        val sign = if (cents < 0) "-" else ""
        val abs = if (cents < 0) -cents else cents
        return "$sign${abs / 100}.${"%02d".format(abs % 100)}"
    }

    /** Fecha de creación ("yyyy-MM-dd" o "yyyy-MM-dd HH:mm:ss") a epoch ms. Null si no se puede leer. */
    fun parseCreatedAtMillis(raw: String): Long? {
        val value = raw.trim()
        if (value.isBlank()) return null
        val patterns = listOf("yyyy-MM-dd HH:mm:ss", "yyyy-MM-dd HH:mm", "yyyy-MM-dd")
        for (pattern in patterns) {
            try {
                val parsed = SimpleDateFormat(pattern, Locale.US).apply { isLenient = false }.parse(value)
                    ?: continue
                return parsed.time
            } catch (_: Exception) {
            }
        }
        return null
    }

    // ---- PIN para SENE VENTAS (corrección del dueño 2026-12-01 23:09 CST) ----
    // VENTAS guarda el PIN como sal (16 bytes, hex) + PBKDF2-HmacSHA256
    // (PIN, sal, 120000 iteraciones, 256 bits, hex). SeneAdmin conoce el
    // PIN nuevo en claro cuando el patrón lo escribe, así que lo convierte
    // a ese formato aquí; el PIN en claro nunca sale del teléfono.

    private const val PIN_ITERATIONS = 120000
    private const val PIN_KEY_BITS = 256
    private const val PIN_SALT_BYTES = 16

    private fun bytesToHex(bytes: ByteArray): String {
        val sb = StringBuilder(bytes.size * 2)
        for (b in bytes) sb.append(String.format(Locale.US, "%02x", b.toInt() and 0xFF))
        return sb.toString()
    }

    /** ¿Es un par sal+hash de VENTAS válido? Sal 32 hex, hash 64 hex. */
    fun isVentasPinPair(saltHex: String?, hashHex: String?): Boolean {
        if (saltHex.isNullOrBlank() || hashHex.isNullOrBlank()) return false
        val hex = Regex("[0-9a-fA-F]+")
        return saltHex.length == 32 && hashHex.length == 64 &&
            hex.matches(saltHex) && hex.matches(hashHex)
    }

    /**
     * Convierte un PIN nuevo (4-8 dígitos) al par sal+hash de VENTAS.
     * Null si el PIN no es válido. Cada llamada genera una sal distinta.
     */
    fun ventasPinSaltAndHash(pin: String): Pair<String, String>? {
        val clean = pin.trim()
        if (clean.length !in 4..8 || clean.any { !it.isDigit() }) return null
        return try {
            val salt = ByteArray(PIN_SALT_BYTES).also { SecureRandom().nextBytes(it) }
            val spec = PBEKeySpec(clean.toCharArray(), salt, PIN_ITERATIONS, PIN_KEY_BITS)
            val hash = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded
            bytesToHex(salt) to bytesToHex(hash)
        } catch (_: Exception) {
            null
        }
    }

    /** ID único del evento, mismo formato que VENTAS: E + epoch ms + - + secuencia de 3 dígitos. */
    fun newEventId(tsMillis: Long, seq: Long): String =
        "E" + tsMillis + "-" + String.format(Locale.US, "%03d", seq % 1000)

    /** Quita |, saltos de línea y espacios sobrantes; recorta a 120 caracteres (igual que VENTAS). */
    private fun sanitize(value: String): String =
        value.replace('|', ' ').replace('\n', ' ').replace('\r', ' ').replace(Regex("\\s+"), " ").trim().take(120)

    /**
     * Línea [EC] del evento TR inverso con los datos del perfil. Los campos
     * que no se conocen se omiten (nunca se inventan): VENTAS conserva lo
     * que ya tenía para esos campos. El PIN viaja solo como par sal+hash
     * (PSL/PPH, formato de VENTAS), nunca en claro; si no se pasó el par,
     * VENTAS conserva su PIN.
     */
    fun profileEventLine(
        eventId: String,
        tsMillis: Long,
        employeeId: String,
        name: String,
        phone: String,
        salaryCents: Long,
        payDayName: String,
        dailyHours: Int,
        workDaysRaw: String,
        createdAtRaw: String,
        position: String,
        entryHour: String?,
        exitHour: String?,
        toleranceMin: Int?,
        pinSalt: String? = null,
        pinHash: String? = null
    ): String {
        val fields = mutableListOf<Pair<String, String>>()
        fields.add("EMP" to employeeId)
        fields.add("NOM" to name)
        fields.add("TEL" to phone)
        fields.add("SUE" to moneyCentsToPesos(salaryCents))
        val payDay = payDayToNumber(payDayName)
        if (payDay in 1..7) fields.add("DIA" to payDay.toString())
        if (dailyHours in 1..24) fields.add("HOR" to dailyHours.toString())
        val days = workDaysToNumbers(workDaysRaw)
        if (days.isNotEmpty()) fields.add("DLAB" to days.joinToString(","))
        val createdAt = parseCreatedAtMillis(createdAtRaw)
        if (createdAt != null) fields.add("FCH" to createdAt.toString())
        fields.add("PUE" to position)
        if (!entryHour.isNullOrBlank()) fields.add("HE" to entryHour.trim())
        if (!exitHour.isNullOrBlank()) fields.add("HX" to exitHour.trim())
        if (toleranceMin != null && toleranceMin >= 0) fields.add("TOL" to toleranceMin.toString())
        if (isVentasPinPair(pinSalt, pinHash)) {
            fields.add("PSL" to pinSalt!!.trim())
            fields.add("PPH" to pinHash!!.trim())
        }
        val sb = StringBuilder("[EC] ID=").append(eventId).append("|T=TR")
        sb.append("|TS=").append(tsMillis)
        for ((k, v) in fields) if (v.isNotBlank()) sb.append("|").append(k).append("=").append(sanitize(v))
        return sb.toString()
    }

    /**
     * Paquete [SYNC] inverso (FROM=SENEADMIN, TO=VENTAS) con las líneas
     * dadas. Null si no hay líneas.
     */
    fun buildPackage(eventLines: List<String>, batch: Long, installationId: String): String? {
        if (eventLines.isEmpty()) return null
        val sb = StringBuilder("[SYNC]\nV=").append(DICT_VERSION)
            .append("\nFROM=SENEADMIN\nTO=VENTAS")
        if (installationId.isNotBlank()) sb.append("\nINST=").append(sanitize(installationId))
        sb.append("\nBATCH=").append(String.format(Locale.US, "%06d", batch % 1000000))
            .append("\nN=").append(eventLines.size)
        for (e in eventLines) sb.append("\n").append(e)
        sb.append("\n[/SYNC]")
        return sb.toString()
    }
}
