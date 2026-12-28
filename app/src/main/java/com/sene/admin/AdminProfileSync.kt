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
 * Decisión de préstamo (orden del dueño 2026-12-02 00:37 CST): cuando
 * el patrón autoriza o rechaza un préstamo, la decisión viaja a VENTAS
 * como un PR con R=S/R=N (loanDecisionEventLine). Es el mismo tipo PR
 * de la solicitud, reutilizado para la vuelta: lo que lo distingue es
 * el campo R. No se crea un tipo de evento nuevo y el servidor ya
 * acepta PR (precedente VAC/PER dentro del TR, punto 6). Formato exacto
 * según el diccionario (ventas/docs/DICCIONARIO-SYNC-v1.md, § PR
 * decisión) y la nota del servidor (server/SIN-CAMBIO-servidor.md),
 * preparados en paralelo por el lado VENTAS.
 *
 * Decisión de consumo (orden del dueño 2026-12-02 11:09 CST, igual que
 * el préstamo): cuando el patrón autoriza o rechaza un consumo, la
 * decisión viaja a VENTAS como un CO con R=S/R=N
 * (consumptionDecisionEventLine). Es el mismo tipo CO de la solicitud,
 * reutilizado para la vuelta. Sin tipo nuevo y sin cambio en el
 * servidor: CO ya está en SYNC_EVENT_TYPES (server-sene/worker.js,
 * verificado 2026-12-02) y el servidor solo revisa ID, T y TS.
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
    // cancelados no viajan. Los periodos que terminan antes de la semana
    // de nómina en curso no se mandan (M19, auditoría 2026-12-07: antes
    // el corte era "hoy", así que un TR posterior borraba de VENTAS los
    // días de permiso/vacaciones ya pasados de esta semana, incluido su
    // goce). La semana de nómina es domingo→sábado, como la nómina.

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
     * Domingo (día epoch) de la semana de nómina en curso, que es
     * domingo→sábado como la nómina. Pura. El día epoch 0 es jueves
     * 1970-01-01, así que (día + 4) % 7 son los días desde el domingo.
     */
    fun payrollWeekStartDay(today: String): Long? {
        val todayDay = dateToDay(today) ?: return null
        return todayDay - Math.floorMod(todayDay + 4, 7L)
    }

    /**
     * Listas VAC y PER para el TR a partir de los días con excepción
     * (fecha -> "PERMISO" o "VACACIONES"). Solo periodos que terminan
     * en la semana de nómina en curso o después (M19, auditoría
     * 2026-12-07): los días ya pasados de esta semana SÍ se mandan,
     * para que un TR posterior no los borre de VENTAS (bloqueo y
     * goce). Los de semanas anteriores no se mandan. Devuelve
     * (vacaciones, permisos), "-" si no hay de ese tipo. Pura.
     */
    fun timeOffFields(days: Map<String, String>, today: String, includeDate: String? = null): Pair<String, String> {
        val weekStartDay = payrollWeekStartDay(today) ?: Long.MAX_VALUE
        val vacDates = days.filter { it.value == "VACACIONES" }.keys.toList()
        val perDates = days.filter { it.value == "PERMISO" }.keys.toList()
        // 2026-12-27: un permiso/vacación de día pasado que se acaba
        // de aprobar (o cuyo goce cambió) viaja aunque su semana ya
        // haya cerrado: se incluye el periodo que contiene ese día.
        fun keep(period: Pair<String, String>): Boolean =
            (dateToDay(period.second) ?: 0L) >= weekStartDay ||
                (!includeDate.isNullOrBlank() && includeDate >= period.first && includeDate <= period.second)
        val vac = mergeDaysToPeriods(vacDates).filter { keep(it) }
        val per = mergeDaysToPeriods(perDates).filter { keep(it) }
        return serializePeriods(vac) to serializePeriods(per)
    }

    /** Las cuatro listas de un trabajador para el TR: VAC y PER con
     * todo lo aprobado, VAG y PEG solo con lo que lleva goce de
     * sueldo (orden del dueño 2026-12-06). "-" si no hay de ese tipo. */
    data class TimeOffLists(
        val vac: String,
        val per: String,
        val vacPaid: String,
        val perPaid: String
    )

    /**
     * Listas con goce de sueldo (VAG/PEG) a partir de los días con
     * excepción. Solo los días marcados con goce; los días viejos
     * sin el dato cuentan como antes (vacaciones con goce, permisos
     * sin goce) porque DayRecord ya trae ese valor por defecto. Solo
     * periodos que terminan en la semana de nómina en curso o después
     * (M19, igual que timeOffFields). Devuelve (vacaciones con
     * goce, permisos con goce), "-" si no hay de ese tipo. Pura.
     */
    fun timeOffPaidFields(days: Map<String, AttendanceCore.DayRecord>, today: String, includeDate: String? = null): Pair<String, String> {
        val weekStartDay = payrollWeekStartDay(today) ?: Long.MAX_VALUE
        val vacDates = days.filter { it.value.exception == "VACACIONES" && it.value.exceptionPaid }.keys.toList()
        val perDates = days.filter { it.value.exception == "PERMISO" && it.value.exceptionPaid }.keys.toList()
        // 2026-12-27: el goce de un día pasado también viaja.
        fun keep(period: Pair<String, String>): Boolean =
            (dateToDay(period.second) ?: 0L) >= weekStartDay ||
                (!includeDate.isNullOrBlank() && includeDate >= period.first && includeDate <= period.second)
        val vac = mergeDaysToPeriods(vacDates).filter { keep(it) }
        val per = mergeDaysToPeriods(perDates).filter { keep(it) }
        // Si el día incluido va SIN goce, su periodo no entra aquí y
        // la lista VAG/PEG resultante (sin ese día) es la que manda.
        return serializePeriods(vac) to serializePeriods(per)
    }

    /**
     * Línea [EC] de un TR que solo lleva vacaciones/permisos (sin
     * campos de perfil): se usa cuando se aprueba o se quita una
     * excepción. VENTAS conserva todo lo demás del perfil. VAC y PER
     * llevan todo lo aprobado (para bloquear el turno); VAG y PEG
     * llevan solo lo que va con goce de sueldo (para la nómina).
     */
    fun timeOffEventLine(
        eventId: String,
        tsMillis: Long,
        employeeId: String,
        vacationPeriods: String,
        permissionPeriods: String,
        vacationPaidPeriods: String = "-",
        permissionPaidPeriods: String = "-",
        version: Long = 0L
    ): String {
        val sb = StringBuilder("[EC] ID=").append(eventId).append("|T=TR")
        sb.append("|TS=").append(tsMillis)
        // 2026-12-27: versión del TR al emitir (VER=<ms>). Campo
        // compatible: quien no lo conoce lo ignora, sin tocar servidor.
        if (version > 0L) sb.append("|VER=").append(version)
        sb.append("|EMP=").append(sanitize(employeeId))
        if (vacationPeriods.isNotBlank()) sb.append("|VAC=").append(sanitize(vacationPeriods))
        if (permissionPeriods.isNotBlank()) sb.append("|PER=").append(sanitize(permissionPeriods))
        if (vacationPaidPeriods.isNotBlank()) sb.append("|VAG=").append(sanitize(vacationPaidPeriods))
        if (permissionPaidPeriods.isNotBlank()) sb.append("|PEG=").append(sanitize(permissionPaidPeriods))
        return sb.toString()
    }

    /**
     * B11: línea [EC] que avisa que se quitó un permiso/vacación de
     * UN día (también pasado). TR con QPER/QVAC=yyyy-MM-dd: VENTAS
     * quita ese día de su lista (y su goce) aunque la lista VAC/PER
     * ya no lo incluya por viejo. Idempotente.
     */
    fun timeOffRemovalEventLine(
        eventId: String,
        tsMillis: Long,
        employeeId: String,
        date: String,
        isVacation: Boolean,
        version: Long = 0L
    ): String {
        val sb = StringBuilder("[EC] ID=").append(eventId).append("|T=TR")
        sb.append("|TS=").append(tsMillis)
        if (version > 0L) sb.append("|VER=").append(version)
        sb.append("|EMP=").append(sanitize(employeeId))
        sb.append(if (isVacation) "|QVAC=" else "|QPER=").append(sanitize(date))
        return sb.toString()
    }

    /**
     * M23: línea [EC] de corrección de turno hacia VENTAS. Reusa el
     * tipo AE (aceptado por el servidor) con COR=1 para distinguirla
     * de una entrada normal:
     * [EC] ID=..|T=AE|TS=..|EMP=..|COR=1|FCH=yyyy-MM-dd|TUR=<id turno>
     *      |H=HH:mm entrada|HX=HH:mm salida|INMS=<ms>|OUTMS=<ms>|MOT=..
     * HX/OUTMS se omiten si el turno sigue en curso. OUTMS puede ser
     * del día siguiente (turno nocturno). VENTAS debe aplicar la
     * corrección a ese turno/día y recalcular salida anticipada y
     * nómina; idempotente por ID de evento.
     */
    fun shiftCorrectionEventLine(
        eventId: String,
        tsMillis: Long,
        employeeId: String,
        date: String,
        shiftId: String,
        inTs: Long,
        outTs: Long,
        motive: String
    ): String {
        fun hour(ts: Long): String =
            SimpleDateFormat("HH:mm", Locale.US).format(java.util.Date(ts))
        val sb = StringBuilder("[EC] ID=").append(eventId).append("|T=AE")
        sb.append("|TS=").append(tsMillis)
        sb.append("|EMP=").append(sanitize(employeeId))
        sb.append("|COR=1")
        sb.append("|FCH=").append(sanitize(date))
        if (shiftId.isNotBlank()) sb.append("|TUR=").append(sanitize(shiftId))
        if (inTs > 0L) {
            sb.append("|H=").append(hour(inTs))
            sb.append("|INMS=").append(inTs)
        }
        if (outTs > 0L) {
            sb.append("|HX=").append(hour(outTs))
            sb.append("|OUTMS=").append(outTs)
        }
        if (motive.isNotBlank()) sb.append("|MOT=").append(sanitize(motive))
        return sb.toString()
    }

    /**
     * Línea [EC] de un PR que lleva la decisión de un préstamo a SENE
     * VENTAS (orden del dueño 2026-12-02 00:37 CST). Es el MISMO tipo
     * PR de la solicitud, reutilizado para la vuelta: lo que lo
     * distingue es el campo R (R=S autoriza, R=N rechaza). Sin tipo
     * nuevo y sin cambio en el servidor, que ya acepta PR (precedente
     * VAC/PER dentro del TR, punto 6). Formato exacto según el
     * diccionario (ventas/docs/DICCIONARIO-SYNC-v1.md, § PR decisión)
     * y la nota del servidor (server/SIN-CAMBIO-servidor.md),
     * preparados en paralelo por el lado VENTAS; este constructor
     * emite exactamente eso:
     * [EC] ID=E...|T=PR|TS=...|D=<id del préstamo>|EMP=<trabajador>|R=S
     * [EC] ID=E...|T=PR|TS=...|D=<id del préstamo>|EMP=<trabajador>|R=N|M=<motivo>
     *
     * D es OBLIGATORIO: es el id del préstamo en VENTAS (el mismo D de
     * la solicitud); VENTAS busca el préstamo por D y sin D rechaza la
     * decisión (ERROR) y el servidor no la vuelve a mandar. Por eso
     * quien llama debe pasar el D guardado en la solicitud
     * (Request.docId) y no mandar nada si viene vacío (lo revisa
     * SeneSyncReceiver.queueLoanDecision). M es el motivo del patrón
     * (opcional, sobre todo al rechazar); se muestra al trabajador en
     * MIS SOLICITUDES. No lleva IMP: VENTAS ya conoce el importe por D.
     * Tampoco lleva LREF: el enlace es D, no el id del evento.
     *
     * La autorización (R=S) es además la señal para que VENTAS entregue
     * el dinero: el efectivo no sale de caja al pedir el préstamo, sale
     * solo cuando SeneAdmin autoriza (corrección del dueño 2026-12-02
     * 00:48 CST); con R=N no sale nada. SeneAdmin no maneja la caja.
     */
    fun loanDecisionEventLine(
        eventId: String,
        tsMillis: Long,
        employeeId: String,
        docId: String,
        approved: Boolean,
        reason: String? = null
    ): String = requestDecisionEventLine(
        type = "PR", eventId = eventId, tsMillis = tsMillis,
        employeeId = employeeId, docId = docId, approved = approved, reason = reason
    )

    /**
     * Línea [EC] de un CO que lleva la decisión de un consumo a SENE
     * VENTAS (orden del dueño 2026-12-02 11:09 CST, igual que el
     * préstamo). Es el MISMO tipo CO de la solicitud, reutilizado para
     * la vuelta: lo que lo distingue es el campo R (R=S autoriza, R=N
     * rechaza). Sin tipo nuevo y sin cambio en el servidor, que ya
     * acepta CO (SYNC_EVENT_TYPES, server-sene/worker.js). Formato:
     * [EC] ID=E...|T=CO|TS=...|D=<id del consumo>|EMP=<trabajador>|R=S
     * [EC] ID=E...|T=CO|TS=...|D=<id del consumo>|EMP=<trabajador>|R=N|M=<motivo>
     *
     * D es OBLIGATORIO: es el id del consumo en VENTAS (el mismo D de
     * la solicitud); VENTAS busca el consumo por D y sin D rechaza la
     * decisión (ERROR) y el servidor no la vuelve a mandar. Por eso
     * quien llama debe pasar el D guardado en la solicitud
     * (Request.docId) y no mandar nada si viene vacío (lo revisa
     * SeneSyncReceiver.queueConsumptionDecision). M es el motivo del
     * patrón (opcional, sobre todo al rechazar); se muestra al
     * trabajador en MIS SOLICITUDES. No lleva IMP ni P/Q: VENTAS ya
     * conoce el consumo por D. Tampoco lleva LREF: el enlace es D,
     * no el id del evento.
     *
     * La autorización (R=S) confirma el consumo en VENTAS (descuento
     * en nómina y baja de inventario); con R=N el consumo no se
     * descuenta ni se baja. Un consumo es producto, no dinero de caja:
     * la decisión no mueve efectivo.
     */
    fun consumptionDecisionEventLine(
        eventId: String,
        tsMillis: Long,
        employeeId: String,
        docId: String,
        approved: Boolean,
        reason: String? = null
    ): String = requestDecisionEventLine(
        type = "CO", eventId = eventId, tsMillis = tsMillis,
        employeeId = employeeId, docId = docId, approved = approved, reason = reason
    )

    /**
     * Línea [EC] de un NP que avisa a SENE VENTAS que el patrón pagó
     * una nómina en SeneAdmin (M14, auditoría 2026-12-06). Misma forma
     * que el NP que emite VENTAS cuando paga (SeneSync.emitPayroll):
     * EMP, PER=periodo (día de pago que cierra la semana) y NET=neto
     * pagado. VENTAS aplica el NP inverso y limpia su pendiente para
     * ese periodo. Sin D: el NP se identifica por trabajador y periodo.
     */
    fun payrollPaymentEventLine(
        eventId: String,
        tsMillis: Long,
        employeeId: String,
        period: String,
        netCents: Long
    ): String {
        val sb = StringBuilder("[EC] ID=").append(eventId).append("|T=NP")
        sb.append("|TS=").append(tsMillis)
        sb.append("|EMP=").append(sanitize(employeeId))
        sb.append("|PER=").append(sanitize(period))
        sb.append("|NET=").append(moneyCentsToPesos(netCents))
        return sb.toString()
    }

    /**
     * Constructor común de la decisión de una solicitud (PR o CO):
     * mismo tipo de la solicitud, con R=S/R=N y D obligatorio.
     */
    private fun requestDecisionEventLine(
        type: String,
        eventId: String,
        tsMillis: Long,
        employeeId: String,
        docId: String,
        approved: Boolean,
        reason: String? = null
    ): String {
        val sb = StringBuilder("[EC] ID=").append(eventId).append("|T=").append(type)
        sb.append("|TS=").append(tsMillis)
        sb.append("|D=").append(sanitize(docId))
        sb.append("|EMP=").append(sanitize(employeeId))
        sb.append("|R=").append(if (approved) "S" else "N")
        if (!approved && !reason.isNullOrBlank()) sb.append("|M=").append(sanitize(reason))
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
        vacationPaidPeriods: String? = null,
        permissionPaidPeriods: String? = null,
        active: Boolean? = null,
        version: Long = 0L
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
        if (!vacationPaidPeriods.isNullOrBlank()) fields.add("VAG" to vacationPaidPeriods.trim())
        if (!permissionPaidPeriods.isNullOrBlank()) fields.add("PEG" to permissionPaidPeriods.trim())
        if (active != null) fields.add("ACT" to if (active) "1" else "0")
        val sb = StringBuilder("[EC] ID=").append(eventId).append("|T=TR")
        sb.append("|TS=").append(tsMillis)
        if (version > 0L) sb.append("|VER=").append(version)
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
