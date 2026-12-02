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
 * Vacaciones/permisos (orden del dueño 2026-12-01 23:28 CST): los días
 * APROBADOS también viajan a VENTAS dentro del mismo TR (campos VAC y
 * PER, lista completa por trabajador; "-" = sin nada aprobado). VENTAS
 * guarda esa lista y no deja iniciar turno en esos días; un día aprobado
 * nunca es falta y no suma tiempo trabajado. No es un tipo de evento
 * nuevo (el servidor solo acepta los tipos de su lista y no se tocó):
 * el TR ya estaba aceptado y los campos nuevos viajan dentro de la línea.
 *
 * Campos nuevos (propuesta de extensión del diccionario, opcionales): el
 * horario del trabajador, que el TR original no trae: HE = hora de entrada
 * (HH:mm), HX = hora de salida (HH:mm), TOL = tolerancia en minutos.
 * Si no hay horario, se omiten y VENTAS conserva el suyo.
 * ACT = trabajador activo (decisión del dueño 2026-12-02): "1" activo,
 * "0" desactivado. Si no se manda, VENTAS conserva lo que tenía.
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

    // ---- Vacaciones/permisos aprobados (orden del dueño 2026-12-01) ----
    // Viajan dentro del TR (VAC/PER): la lista COMPLETA de lo aprobado
    // para ese trabajador. Solo los APROBADOS; los pendientes o
    // cancelados no viajan. Los periodos ya pasados no se mandan (no
    // pueden bloquear nada y acortan la línea: cada valor se recorta
    // a 120 caracteres en el TR).

    /** Formateador nuevo en cada llamada (SimpleDateFormat no es seguro entre hilos). */
    private fun dateFormat(): SimpleDateFormat = SimpleDateFormat("yyyy-MM-dd", Locale.US).apply {
        timeZone = java.util.TimeZone.getTimeZone("UTC")
        isLenient = false
    }

    /** "2026-12-20" a día epoch (días desde 1970-01-01, UTC). Null si no es fecha. */
    fun dateToDay(fecha: String): Long? {
        if (!Regex("^\\d{4}-\\d{2}-\\d{2}$").matches(fecha.trim())) return null
        return try {
            val ms = dateFormat().parse(fecha.trim())?.time ?: return null
            ms / 86400000L
        } catch (_: Exception) {
            null
        }
    }

    /** Día epoch a "yyyy-MM-dd". */
    fun dayToDate(day: Long): String = dateFormat().format(java.util.Date(day * 86400000L))

    /**
     * Agrupa días sueltos en periodos inicio/fin (días consecutivos se
     * juntan). Las fechas malas se ignoran. Pura.
     */
    fun mergeDaysToPeriods(dates: List<String>): List<Pair<String, String>> {
        val days = dates.mapNotNull { dateToDay(it) }.toSortedSet()
        if (days.isEmpty()) return emptyList()
        val out = mutableListOf<Pair<String, String>>()
        var start = days.first()
        var prev = start
        for (d in days.drop(1)) {
            if (d == prev + 1) {
                prev = d
            } else {
                out.add(dayToDate(start) to dayToDate(prev))
                start = d
                prev = d
            }
        }
        out.add(dayToDate(start) to dayToDate(prev))
        return out
    }

    /** Periodos a texto "ini/fin,ini/fin"; "-" si no hay ninguno. */
    fun serializePeriods(periods: List<Pair<String, String>>): String =
        if (periods.isEmpty()) "-" else periods.joinToString(",") { it.first + "/" + it.second }

    /**
     * Listas VAC y PER para el TR a partir de los días con excepción
     * (fecha -> "PERMISO" o "VACACIONES"). Solo periodos que terminan
     * hoy o después (los ya pasados no se mandan). Devuelve
     * (vacaciones, permisos), "-" si no hay de ese tipo. Pura.
     */
    fun timeOffFields(days: Map<String, String>, today: String): Pair<String, String> {
        val todayDay = dateToDay(today) ?: Long.MAX_VALUE
        val vacDates = days.filter { it.value == "VACACIONES" }.keys.toList()
        val perDates = days.filter { it.value == "PERMISO" }.keys.toList()
        val vac = mergeDaysToPeriods(vacDates).filter { (dateToDay(it.second) ?: 0L) >= todayDay }
        val per = mergeDaysToPeriods(perDates).filter { (dateToDay(it.second) ?: 0L) >= todayDay }
        return serializePeriods(vac) to serializePeriods(per)
    }

    /**
     * Línea [EC] de un TR que solo lleva vacaciones/permisos (sin
     * campos de perfil): se usa cuando se aprueba o se quita una
     * excepción. VENTAS conserva todo lo demás del perfil.
     */
    fun timeOffEventLine(
        eventId: String,
        tsMillis: Long,
        employeeId: String,
        vacationPeriods: String,
        permissionPeriods: String
    ): String {
        val sb = StringBuilder("[EC] ID=").append(eventId).append("|T=TR")
        sb.append("|TS=").append(tsMillis)
        sb.append("|EMP=").append(sanitize(employeeId))
        if (vacationPeriods.isNotBlank()) sb.append("|VAC=").append(sanitize(vacationPeriods))
        if (permissionPeriods.isNotBlank()) sb.append("|PER=").append(sanitize(permissionPeriods))
        return sb.toString()
    }

    /**
     * Línea [EC] de un BT (baja de trabajador, 2026-12-02): avisa a SENE
     * VENTAS que el patrón borró a un trabajador en SeneAdmin para que
     * VENTAS desactive su perfil. Solo lleva el id del trabajador (EMP),
     * como el TR y el PR. Se manda por la misma bandeja de salida que el
     * TR inverso.
     */
    fun workerDeleteEventLine(
        eventId: String,
        tsMillis: Long,
        employeeId: String
    ): String {
        val sb = StringBuilder("[EC] ID=").append(eventId).append("|T=BT")
        sb.append("|TS=").append(tsMillis)
        sb.append("|EMP=").append(sanitize(employeeId))
        return sb.toString()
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
        pinHash: String? = null,
        vacationPeriods: String? = null,
        permissionPeriods: String? = null,
        active: Boolean? = null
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
        if (!vacationPeriods.isNullOrBlank()) fields.add("VAC" to vacationPeriods.trim())
        if (!permissionPeriods.isNullOrBlank()) fields.add("PER" to permissionPeriods.trim())
        if (active != null) fields.add("ACT" to if (active) "1" else "0")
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
