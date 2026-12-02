package com.sene.admin

import java.text.SimpleDateFormat
import java.util.Locale

/**
 * Camino inverso SeneAdmin -> SENE VENTAS (cambio 6, orden del dueño 2026-12-01).
 *
 * Cuando el patrón cambia el perfil de un trabajador en "Modificar perfil",
 * el cambio se manda a SENE VENTAS como un evento TR (el mismo contrato del
 * diccionario v1 §6 que VENTAS usa para mandar perfiles a SeneAdmin), en un
 * paquete [SYNC] con FROM=SENEADMIN y TO=VENTAS.
 *
 * El PIN NUNCA viaja: es la clave del trabajador en SeneAdmin y no forma
 * parte del TR (igual que en el TR de VENTAS).
 *
 * Campos nuevos (propuesta de extensión del diccionario, opcionales): el
 * horario del trabajador, que el TR original no trae: HE = hora de entrada
 * (HH:mm), HX = hora de salida (HH:mm), TOL = tolerancia en minutos.
 * Si no hay horario, se omiten y VENTAS conserva el suyo.
 *
 * Estado del servidor (2026-12-01, leído en server-sene/worker.js, rama
 * main de SENE-VENTAS): el servidor HOY rechaza estos paquetes — su
 * parseSyncPackage exige FROM=VENTAS y TO=SENEADMIN, y su cola de
 * pendientes es una sola por instalación (sin dirección). Por eso el
 * paquete se guarda en una bandeja de salida local y se reintenta con
 * freno (como mucho una vez cada 2 h y una vez al guardar el perfil):
 * en cuanto el servidor acepte el camino inverso, el cambio viaja solo.
 * Sin ese cambio de servidor, nada llega a VENTAS: la parte de las apps
 * queda lista y el cambio exacto del servidor está en el reporte.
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

    /** ID único del evento, mismo formato que VENTAS: E + epoch ms + - + secuencia de 3 dígitos. */
    fun newEventId(tsMillis: Long, seq: Long): String =
        "E" + tsMillis + "-" + String.format(Locale.US, "%03d", seq % 1000)

    /** Quita |, saltos de línea y espacios sobrantes; recorta a 120 caracteres (igual que VENTAS). */
    private fun sanitize(value: String): String =
        value.replace('|', ' ').replace('\n', ' ').replace('\r', ' ').replace(Regex("\\s+"), " ").trim().take(120)

    /**
     * Línea [EC] del evento TR inverso con los datos del perfil. Los campos
     * que no se conocen se omiten (nunca se inventan): VENTAS conserva lo
     * que ya tenía para esos campos. El PIN no aparece en ningún campo.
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
        toleranceMin: Int?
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
