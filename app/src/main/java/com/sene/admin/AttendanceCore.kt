package com.sene.admin

import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale

/**
 * Módulo de asistencias — lógica pura (sin Android ni org.json).
 *
 * Reglas de la especificación del dueño (2026-11-30):
 * - Entradas/salidas con fecha y hora reales automáticas; la salida CIERRA
 *   el mismo registro, nunca crea otro.
 * - Un turno abierto muestra "EN CURSO": nunca una hora inventada, nunca
 *   "por definir", nunca una salida automática.
 * - Doble turno el mismo día = registros separados; las horas se acumulan
 *   y el DÍA no se duplica.
 * - Empezar un segundo turno con el anterior abierto es una inconsistencia
 *   a resolver primero: [registerIn] no crea nada en ese caso;
 *   [registerInForce] crea marcando ambos turnos como inconsistentes
 *   (camino de sincronización: el evento no puede preguntar, se guarda y
 *   el panel lo muestra para resolver).
 * - Retardo contra el horario asignado con tolerancia configurable por el
 *   patrón (nunca inventada por el sistema).
 * - Faltas distintas de descanso/permiso/vacaciones; nunca falta en día de
 *   descanso ni en un día que todavía no termina.
 * - Un día sin registro anterior al primer inicio de turno del trabajador
 *   NO es falta: es "Sin registro". Solo desde el primer inicio de turno
 *   en adelante (en día laboral programado) un día sin registro puede ser
 *   FALTA. La fecha de creación del perfil es la referencia de ese primer
 *   inicio: si no se guardó el primer turno, se usa la creación; si
 *   tampoco se guardó, el primer día guardado. Si no se conoce ninguna
 *   fecha, el día sin registro tampoco es falta: nunca se inventa una
 *   fecha (decisión del dueño 2026-12-02).
 * - Correcciones con historial: el original nunca se borra; una nómina
 *   PAGADA nunca se modifica en silencio (la corrección queda registrada
 *   sin aplicar al registro vivo).
 * - La nómina se alimenta de estos registros (días, turnos, horas,
 *   retardos, faltas); re-recibir un evento nunca vuelve a sumar.
 *
 * Compatibilidad con lo que ya existe: los turnos se guardan en
 * `attendance_days` (OwnerPayrollStore), que la nómina ya lee. El campo
 * `status` de cada turno en ese JSON usa los valores antiguos
 * (WORKING/WORKED/EARLY_EXIT/ADMIN_CLOSED) para que la nómina y la
 * pantalla semanal sigan funcionando; [legacyShiftStatus] y
 * [coreShiftStatus] hacen la traducción sin perder información
 * (un turno huérfano se distingue porque su entrada es 0).
 *
 * Todo el tiempo entra como parámetro (nunca System.currentTimeMillis
 * dentro del núcleo) para que las pruebas sean deterministas.
 */
object AttendanceCore {

    // ---- Estados de turno (vocabulario del módulo) ----
    const val SHIFT_EN_CURSO = "EN_CURSO"
    const val SHIFT_COMPLETADA = "COMPLETADA"
    const val SHIFT_SALIDA_ANTICIPADA = "SALIDA_ANTICIPADA"
    const val SHIFT_CERRADA_POR_PATRON = "CERRADA_POR_PATRON"
    const val SHIFT_SALIDA_SIN_ENTRADA = "SALIDA_SIN_ENTRADA"

    // ---- Estados de turno en el JSON antiguo (compatibilidad nómina) ----
    const val LEGACY_WORKING = "WORKING"
    const val LEGACY_WORKED = "WORKED"
    const val LEGACY_EARLY_EXIT = "EARLY_EXIT"
    const val LEGACY_ADMIN_CLOSED = "ADMIN_CLOSED"

    // ---- Estados de día (panel) ----
    const val DAY_TRABAJADO = "TRABAJADO"
    const val DAY_FALTA = "FALTA"
    const val DAY_DESCANSO = "DESCANSO"
    const val DAY_PERMISO = "PERMISO"
    const val DAY_VACACIONES = "VACACIONES"
    const val DAY_EN_CURSO = "EN_CURSO"
    const val DAY_INCOMPLETO = "INCOMPLETO"
    const val DAY_SALIDA_ANTICIPADA = "SALIDA_ANTICIPADA"
    const val DAY_SIN_REGISTRO = "SIN_REGISTRO"
    const val DAY_FUTURO = "FUTURO"

    // ---- Excepciones de día ----
    const val EXCEPTION_NONE = ""
    const val EXCEPTION_PERMISO = "PERMISO"
    const val EXCEPTION_VACACIONES = "VACACIONES"

    // ---- Orígenes de registro ----
    const val SOURCE_PIN_LOCAL = "PIN_LOCAL"
    const val SOURCE_SYNC = "SYNC"
    const val SOURCE_CORRECTION = "CORRECCION"
    const val SOURCE_REPORT = "REPORT"

    const val DISPLAY_EN_CURSO = "EN CURSO"

    data class ShiftRecord(
        val id: String,
        val employeeId: String,
        val date: String,
        val inTs: Long,
        val outTs: Long,
        val shiftLabel: String,
        val lateMinutes: Int,
        val late: Boolean,
        val status: String,
        val source: String,
        val inEventId: String,
        val outEventId: String,
        val inconsistent: Boolean,
        val corrected: Boolean,
        val motive: String
    )

    data class DayRecord(
        val employeeId: String,
        val date: String,
        val shifts: List<ShiftRecord>,
        val exception: String = EXCEPTION_NONE,
        val exceptionMotive: String = "",
        val exceptionBy: String = "",
        val exceptionAtMillis: Long = 0L,
        // Con goce de sueldo o no (orden del dueño 2026-12-06: el
        // patrón lo elige al aprobar cada permiso o vacación). Sin
        // este dato (días viejos), las vacaciones se pagan y los
        // permisos no, como antes.
        val exceptionPaid: Boolean = true
    )

    data class Schedule(
        val employeeId: String,
        val entryHour: String,
        val exitHour: String,
        val toleranceMin: Int
    )

    data class Correction(
        val id: String,
        val employeeId: String,
        val date: String,
        val shiftId: String,
        val originalInTs: Long,
        val originalOutTs: Long,
        val originalStatus: String,
        val correctedInTs: Long,
        val correctedOutTs: Long,
        val correctedStatus: String,
        val motive: String,
        val by: String,
        val atMillis: Long,
        val payrollPaid: Boolean,
        val applied: Boolean
    )

    data class PeriodSummary(
        val workedDays: Int,
        val shifts: Int,
        val hoursMillis: Long,
        val lateCount: Int,
        val absenceCount: Int,
        val incompleteDays: Int,
        val permissionDays: Int,
        val vacationDays: Int
    )

    /** Resumen mensual para la vista de asistencias (referencia del dueño):
     * días asistidos, horas trabajadas, horas adicionales, faltas y cierres
     * anticipados. Las horas adicionales son las que superan la jornada
     * esperada del día; se pagan al mismo valor por hora. */
    data class MonthSummary(
        val workedDays: Int,
        val shifts: Int,
        val hoursMillis: Long,
        val overtimeMillis: Long,
        val lateCount: Int,
        val absenceCount: Int,
        val earlyExitDays: Int,
        val incompleteDays: Int,
        val permissionDays: Int,
        val vacationDays: Int
    )

    data class PanelTotals(
        val totalWorkers: Int,
        val entered: Int,
        val notEntered: Int,
        val late: Int,
        val inProgress: Int,
        val exited: Int,
        val absences: Int,
        val unclosedShifts: Int,
        val inconsistencies: Int
    )

    sealed class InResult {
        data class Created(val day: DayRecord, val shift: ShiftRecord) : InResult()
        data class AlreadyOpen(val day: DayRecord, val openShift: ShiftRecord) : InResult()
        /** Bloqueo por vacaciones/permisos (orden del dueño 2026-12-01):
         * ese día el trabajador tiene una excepción aprobada y no puede
         * iniciar turno. `exception` es PERMISO o VACACIONES. */
        data class Blocked(val day: DayRecord, val exception: String) : InResult()
    }

    sealed class OutResult {
        data class Closed(val day: DayRecord, val shift: ShiftRecord) : OutResult()
        data class Orphan(val day: DayRecord, val shift: ShiftRecord) : OutResult()
    }

    sealed class CorrectionResult {
        data class Applied(val day: DayRecord, val correction: Correction) : CorrectionResult()
        data class BlockedByPaidPayroll(val day: DayRecord, val correction: Correction) : CorrectionResult()
        data class NotFound(val day: DayRecord) : CorrectionResult()
    }

    // ---- Tiempo (zona horaria local, como el resto de la app) ----

    private fun dateFormat(pattern: String) =
        SimpleDateFormat(pattern, Locale.US).apply { isLenient = false }

    private fun timeFormat(pattern: String) =
        SimpleDateFormat(pattern, Locale("es", "MX")).apply { isLenient = false }

    /** Milisegundos epoch de un día `yyyy-MM-dd` + hora `HH:mm` (o 0 si no se puede). */
    fun tsOf(day: String, hour: String): Long {
        return try {
            timeFormat("yyyy-MM-dd HH:mm").parse("$day $hour")?.time ?: 0L
        } catch (_: Exception) {
            0L
        }
    }

    /** Día `yyyy-MM-dd` de unos milisegundos epoch. */
    fun dayOf(tsMillis: Long): String = dateFormat("yyyy-MM-dd").format(Date(tsMillis))

    /** Hora `HH:mm` de unos milisegundos epoch ("" si es 0). */
    fun hourMinute(tsMillis: Long): String =
        if (tsMillis <= 0L) "" else timeFormat("HH:mm").format(Date(tsMillis))

    /** Minutos desde medianoche de unos milisegundos epoch. */
    fun minutesOfDay(tsMillis: Long): Int {
        val cal = Calendar.getInstance().apply { timeInMillis = tsMillis }
        return cal.get(Calendar.HOUR_OF_DAY) * 60 + cal.get(Calendar.MINUTE)
    }

    /** `HH:mm` a minutos desde medianoche (-1 si no es hora válida). */
    fun hourToMinutes(hour: String): Int {
        val parts = hour.trim().split(":")
        if (parts.size != 2) return -1
        val h = parts[0].toIntOrNull() ?: return -1
        val m = parts[1].toIntOrNull() ?: return -1
        if (h !in 0..23 || m !in 0..59) return -1
        return h * 60 + m
    }

    fun validHour(hour: String): Boolean = hourToMinutes(hour) >= 0

    /** B15: fecha yyyy-MM-dd real (2026-02-31 no vale). */
    fun validDate(day: String): Boolean {
        if (!Regex("^\\d{4}-\\d{2}-\\d{2}$").matches(day.trim())) return false
        return try {
            dateFormat("yyyy-MM-dd").parse(day.trim()) != null
        } catch (_: Exception) {
            false
        }
    }

    /**
     * B14: salida corregida en ms. Si la hora de salida es menor que
     * la de entrada es turno nocturno: la salida es del día siguiente
     * (22:00-02:00). Salida igual a entrada no vale (0). Sin salida
     * (vacío) devuelve 0 = sigue en curso.
     */
    fun correctedOutTs(date: String, inHour: String, outHour: String): Long {
        if (outHour.isBlank()) return 0L
        val inMin = hourToMinutes(inHour)
        val outMin = hourToMinutes(outHour)
        if (inMin < 0 || outMin < 0 || outMin == inMin) return -1L
        val base = tsOf(date, outHour.trim())
        if (base <= 0L) return -1L
        return if (outMin < inMin) base + 24L * 60L * 60L * 1000L else base
    }

    /** Nombre del día de la semana en minúsculas sin acentos (lunes..domingo). */
    fun dayOfWeekName(date: String): String {
        return try {
            val parsed = dateFormat("yyyy-MM-dd").parse(date) ?: return ""
            val cal = Calendar.getInstance().apply { time = parsed }
            when (cal.get(Calendar.DAY_OF_WEEK)) {
                Calendar.MONDAY -> "lunes"
                Calendar.TUESDAY -> "martes"
                Calendar.WEDNESDAY -> "miercoles"
                Calendar.THURSDAY -> "jueves"
                Calendar.FRIDAY -> "viernes"
                Calendar.SATURDAY -> "sabado"
                else -> "domingo"
            }
        } catch (_: Exception) {
            ""
        }
    }

    /** Normaliza a segundos (los reportes traen segundos y el evento compacto milisegundos). */
    fun stableTs(tsMillis: Long): Long = if (tsMillis <= 0L) 0L else (tsMillis / 1000L) * 1000L

    fun shiftId(employeeId: String, date: String, inTs: Long): String =
        "$employeeId|$date|$inTs"

    // ---- Retardo ----

    /**
     * Minutos de retardo de una entrada: minutos que la entrada pasa de la
     * hora programada más la tolerancia. 0 = a tiempo (dentro de tolerancia).
     * Sin horario no hay retardo que calcular: 0.
     * Turno nocturno (salida <= entrada, la salida es del día siguiente):
     * la entrada de después de medianoche pertenece al turno que empezó
     * el día anterior, así que la diferencia se envuelve a entre -12 h y +12 h:
     * entrar a las 00:30 a un turno de 22:00 son ~150 min tarde, no 0.
     */
    fun lateMinutes(entryTs: Long, schedule: Schedule?): Int {
        if (schedule == null) return 0
        val scheduled = hourToMinutes(schedule.entryHour)
        if (scheduled < 0) return 0
        var delta = minutesOfDay(entryTs) - scheduled
        val exit = hourToMinutes(schedule.exitHour)
        if (exit >= 0 && exit <= scheduled) {
            // Nocturno: la entrada programada más cercana puede ser la
            // del día anterior (después de medianoche) o la de hoy.
            if (delta > 720) delta -= 1440
            if (delta <= -720) delta += 1440
        }
        val late = delta - schedule.toleranceMin.coerceAtLeast(0)
        return late.coerceAtLeast(0)
    }

    // ---- Traducción de estados (núcleo <-> JSON antiguo) ----

    /** Estado del núcleo -> valor `status` del turno en `attendance_days`. */
    fun legacyShiftStatus(coreStatus: String, inTs: Long): String = when (coreStatus) {
        SHIFT_EN_CURSO -> LEGACY_WORKING
        SHIFT_COMPLETADA -> LEGACY_WORKED
        SHIFT_SALIDA_ANTICIPADA -> LEGACY_EARLY_EXIT
        SHIFT_CERRADA_POR_PATRON -> LEGACY_ADMIN_CLOSED
        SHIFT_SALIDA_SIN_ENTRADA -> LEGACY_EARLY_EXIT
        else -> LEGACY_WORKED
    }

    /** Valor `status` del turno en `attendance_days` -> estado del núcleo. */
    fun coreShiftStatus(legacyStatus: String, inTs: Long): String {
        if (inTs <= 0L) return SHIFT_SALIDA_SIN_ENTRADA
        return when (legacyStatus) {
            LEGACY_WORKING -> SHIFT_EN_CURSO
            LEGACY_WORKED -> SHIFT_COMPLETADA
            LEGACY_EARLY_EXIT -> SHIFT_SALIDA_ANTICIPADA
            LEGACY_ADMIN_CLOSED -> SHIFT_CERRADA_POR_PATRON
            else -> SHIFT_COMPLETADA
        }
    }

    /** Estado agregado del día para el JSON antiguo (lo que lee la nómina). */
    fun legacyDayStatus(shifts: List<ShiftRecord>): String {
        if (shifts.any { it.status == SHIFT_EN_CURSO }) return LEGACY_WORKING
        if (shifts.any { it.status == SHIFT_SALIDA_ANTICIPADA || it.status == SHIFT_SALIDA_SIN_ENTRADA }) return LEGACY_EARLY_EXIT
        if (shifts.any { it.status == SHIFT_CERRADA_POR_PATRON }) return LEGACY_ADMIN_CLOSED
        if (shifts.isNotEmpty()) return LEGACY_WORKED
        return ""
    }

    // ---- Registro de entrada ----

    private fun openShift(day: DayRecord?): ShiftRecord? =
        day?.shifts?.firstOrNull { it.status == SHIFT_EN_CURSO }

    private fun withShifts(day: DayRecord?, employeeId: String, date: String, shifts: List<ShiftRecord>): DayRecord {
        val sorted = shifts.sortedBy { if (it.inTs > 0L) it.inTs else Long.MAX_VALUE }
        return DayRecord(employeeId, date, sorted, day?.exception ?: EXCEPTION_NONE,
            day?.exceptionMotive ?: "", day?.exceptionBy ?: "", day?.exceptionAtMillis ?: 0L,
            day?.exceptionPaid ?: true)
    }

    /**
     * Registra una entrada. Si ya hay un turno abierto ese día, NO crea
     * nada y devuelve [InResult.AlreadyOpen]: es la inconsistencia de la
     * especificación §5 y hay que resolverla primero.
     *
     * Bloqueo por vacaciones/permisos (orden del dueño 2026-12-01): si el
     * día tiene una excepción PERMISO o VACACIONES aprobada, NO se crea el
     * turno y se devuelve [InResult.Blocked]. La excepción aprobada
     * después de entrar no bloquea: si ya hay un turno abierto, manda el
     * caso AlreadyOpen de arriba. La salida de un turno ya abierto nunca
     * se bloquea (solo se bloquea INICIAR turno).
     */
    fun registerIn(
        day: DayRecord?,
        employeeId: String,
        date: String,
        nowTs: Long,
        shiftLabel: String,
        source: String,
        eventId: String,
        schedule: Schedule?,
        // Retardo ya calculado por quien registró la entrada (TAR del
        // evento AE, auditoría 2026-12-07 M5): si viene (> 0) se usa
        // tal cual; si no, se recalcula con el horario local.
        reportedLateMinutes: Int = 0
    ): InResult {
        val open = openShift(day)
        if (open != null) {
            val current = day ?: DayRecord(employeeId, date, emptyList())
            return InResult.AlreadyOpen(current, open)
        }
        val base = day ?: DayRecord(employeeId, date, emptyList())
        // Bloqueo por vacaciones/permisos (orden del dueño 2026-12-01).
        if (base.exception == EXCEPTION_PERMISO || base.exception == EXCEPTION_VACACIONES) {
            return InResult.Blocked(base, base.exception)
        }
        // Solo la primera entrada del día puede ser retardo.
        val late = if (base.shifts.none { it.inTs > 0L }) {
            if (reportedLateMinutes > 0) reportedLateMinutes else lateMinutes(nowTs, schedule)
        } else 0
        val shift = ShiftRecord(
            id = shiftId(employeeId, date, stableTs(nowTs)),
            employeeId = employeeId, date = date,
            inTs = stableTs(nowTs), outTs = 0L, shiftLabel = shiftLabel,
            lateMinutes = late, late = late > 0,
            status = SHIFT_EN_CURSO, source = source,
            inEventId = eventId, outEventId = "",
            inconsistent = false, corrected = false, motive = ""
        )
        return InResult.Created(withShifts(base, employeeId, date, base.shifts + shift), shift)
    }

    /**
     * Entrada forzada (camino de sincronización): crea el turno aunque haya
     * uno abierto y marca AMBOS como inconsistentes para que el panel los
     * muestre y el patrón los resuelva. Nunca mezcla dos entradas en un
     * solo registro.
     */
    fun registerInForce(
        day: DayRecord?,
        employeeId: String,
        date: String,
        nowTs: Long,
        shiftLabel: String,
        source: String,
        eventId: String,
        schedule: Schedule?,
        reportedLateMinutes: Int = 0
    ): InResult.Created {
        val base = day ?: DayRecord(employeeId, date, emptyList())
        val open = openShift(base)
        val withFlag = if (open != null) {
            base.shifts.map { if (it.id == open.id) it.copy(inconsistent = true) else it }
        } else base.shifts
        // Solo la primera entrada del día puede ser retardo: el segundo
        // turno empieza a su hora propia, no a la de la jornada.
        val late = if (base.shifts.none { it.inTs > 0L }) {
            if (reportedLateMinutes > 0) reportedLateMinutes else lateMinutes(nowTs, schedule)
        } else 0
        val shift = ShiftRecord(
            id = shiftId(employeeId, date, stableTs(nowTs)),
            employeeId = employeeId, date = date,
            inTs = stableTs(nowTs), outTs = 0L, shiftLabel = shiftLabel,
            lateMinutes = late, late = late > 0,
            status = SHIFT_EN_CURSO, source = source,
            inEventId = eventId, outEventId = "",
            inconsistent = open != null, corrected = false, motive = ""
        )
        return InResult.Created(withShifts(base, employeeId, date, withFlag + shift), shift)
    }

    // ---- Registro de salida ----

    /** Turno abierto a cerrar: primero el de la misma etiqueta, si no el más antiguo abierto. */
    private fun openShiftForOut(day: DayRecord?, shiftLabel: String): ShiftRecord? {
        val open = day?.shifts?.filter { it.status == SHIFT_EN_CURSO } ?: return null
        return open.firstOrNull { it.shiftLabel == shiftLabel }
            ?: open.minByOrNull { it.inTs }
    }

    /**
     * Registra una salida: cierra el mismo registro que abrió su entrada.
     * El cierre normal siempre es COMPLETADA: que el día haya terminado
     * antes de la hora programada es una propiedad del DÍA (lo decide
     * [finalizeDay] con el total trabajado), no de un turno aislado — el
     * primer turno de un doble turno termina a mediodía sin ser una
     * salida anticipada. Sin entrada previa, guarda la salida como
     * registro a resolver ([SHIFT_SALIDA_SIN_ENTRADA]): nunca se inventa
     * una entrada.
     */
    fun registerOut(
        day: DayRecord?,
        employeeId: String,
        date: String,
        nowTs: Long,
        shiftLabel: String,
        source: String,
        eventId: String,
        motive: String?,
        schedule: Schedule?
    ): OutResult {
        val base = day ?: DayRecord(employeeId, date, emptyList())
        val open = openShiftForOut(base, shiftLabel)
        if (open != null) {
            val closed = open.copy(
                outTs = stableTs(nowTs), outEventId = eventId,
                status = SHIFT_COMPLETADA,
                motive = motive.orEmpty()
            )
            val shifts = base.shifts.map { if (it.id == open.id) closed else it }
            return OutResult.Closed(withShifts(base, employeeId, date, shifts), closed)
        }
        val orphan = ShiftRecord(
            id = shiftId(employeeId, date, stableTs(nowTs)) + "|OUT",
            employeeId = employeeId, date = date,
            inTs = 0L, outTs = stableTs(nowTs), shiftLabel = shiftLabel,
            lateMinutes = 0, late = false,
            status = SHIFT_SALIDA_SIN_ENTRADA, source = source,
            inEventId = "", outEventId = eventId,
            inconsistent = true, corrected = false, motive = motive.orEmpty()
        )
        return OutResult.Orphan(withShifts(base, employeeId, date, base.shifts + orphan), orphan)
    }

    /**
     * Cierra un turno abierto con la hora que da el patrón (resolución de
     * una inconsistencia o de un turno sin cerrar). Queda como cerrada por
     * el patrón, nunca como salida normal.
     */
    fun closeOpenShift(
        day: DayRecord?,
        shiftIdValue: String,
        outTs: Long,
        motive: String,
        eventId: String = ""
    ): DayRecord? {
        val base = day ?: return null
        val open = base.shifts.firstOrNull { it.id == shiftIdValue && it.status == SHIFT_EN_CURSO }
            ?: return null
        val closed = open.copy(
            outTs = stableTs(outTs), outEventId = eventId,
            status = SHIFT_CERRADA_POR_PATRON, motive = motive, inconsistent = false
        )
        return withShifts(base, base.employeeId, base.date,
            base.shifts.map { if (it.id == shiftIdValue) closed else it })
    }

    /**
     * Finaliza un día: si ya no hay turnos abiertos y el total trabajado
     * quedó por debajo de la jornada programada porque el último turno
     * terminó antes de la hora de salida, ese último turno queda como
     * SALIDA_ANTICIPADA (es lo que la nómina descuenta como salida
     * anticipada). Si el total ya alcanza la jornada, o el día sigue
     * abierto, nada cambia. La tienda debe llamar a esto antes de guardar
     * cada vez que se cierra o corrige un turno.
     */
    fun finalizeDay(day: DayRecord?, schedule: Schedule?): DayRecord? {
        if (day == null) return null
        if (schedule == null) return day
        if (day.shifts.any { it.status == SHIFT_EN_CURSO }) return day
        val entry = hourToMinutes(schedule.entryHour)
        val exit = hourToMinutes(schedule.exitHour)
        if (entry < 0 || exit < 0) return day
        // Turno nocturno (salida <= entrada): la salida es del día
        // siguiente, así que la jornada es exit + 24 h - entry; con
        // entrada == salida la jornada sería 0 y no se marca nada.
        val expectedMinutes = (exit - entry + 1440) % 1440
        if (expectedMinutes <= 0) return day
        val expected = expectedMinutes.toLong() * 60_000L
        val total = workedMillis(day)
        val lastClosed = day.shifts.filter { it.inTs > 0L && it.outTs > 0L }
            .maxByOrNull { it.outTs } ?: return day
        // Hora de salida relativa al inicio de la jornada: en un turno
        // nocturno una salida de después de medianoche (p. ej. 02:00)
        // se compara con la salida programada del día siguiente (06:00).
        val exitRel = if (exit <= entry) exit + 1440 else exit
        var outRel = minutesOfDay(lastClosed.outTs)
        if (exit <= entry && outRel < entry) outRel += 1440
        val early = total < expected && outRel < exitRel
        val target = if (early) SHIFT_SALIDA_ANTICIPADA else SHIFT_COMPLETADA
        if (lastClosed.status == target) return day
        if (lastClosed.status != SHIFT_COMPLETADA && lastClosed.status != SHIFT_SALIDA_ANTICIPADA) return day
        val shifts = day.shifts.map { if (it.id == lastClosed.id) it.copy(status = target) else it }
        return withShifts(day, day.employeeId, day.date, shifts)
    }

    // ---- Horas y estados de día ----

    /** Fecha `yyyy-MM-dd` de un texto ("2026-12-01", "2026-12-01 10:23:45"
     * o "01/12/2026"); "" si no es una fecha. No convierte textos como
     * "No disponible" en fechas aparentes. */
    fun isoDate(raw: String): String {
        val value = raw.trim()
        if (value.isBlank()) return ""
        val patterns = listOf(
            "yyyy-MM-dd", "yyyy-MM-dd HH:mm:ss", "yyyy-MM-dd HH:mm",
            "dd/MM/yyyy", "dd/MM/yyyy HH:mm", "dd/MM/yyyy HH:mm:ss"
        )
        for (pattern in patterns) {
            try {
                val parsed = dateFormat(pattern).parse(value) ?: continue
                return dateFormat("yyyy-MM-dd").format(parsed)
            } catch (_: Exception) {
            }
        }
        return ""
    }

    /**
     * Fecha desde la que un trabajador puede tener faltas: lo más tarde
     * entre la creación de su perfil y su primer inicio de turno
     * (igual que OwnerPayrollStore.faltaStartDate y VENTAS
     * absenceStartMillis; auditoría 2026-12-07 M7). Si el primer turno
     * es anterior a la creación, los días entre ambos NO son falta.
     * Solo si no se conoce ninguna de las dos fechas se usa el primer
     * día guardado; "" cuando no hay nada: nunca se inventa una fecha.
     */
    fun effectiveStartDate(createdAt: String, firstShiftAt: String, earliestRecordDate: String = ""): String {
        val firstShift = isoDate(firstShiftAt)
        val created = isoDate(createdAt)
        if (firstShift.isNotBlank() && created.isNotBlank()) return maxOf(firstShift, created)
        if (firstShift.isNotBlank()) return firstShift
        if (created.isNotBlank()) return created
        return isoDate(earliestRecordDate)
    }

    /** Milisegundos realmente trabajados en el día (turnos cerrados; un turno abierto aporta 0, no se inventa). */
    fun workedMillis(day: DayRecord?): Long {
        if (day == null) return 0L
        // 2026-12-27: unión de intervalos; traslapados no suman doble.
        val intervals = day.shifts.filter { it.inTs > 0L && it.outTs > it.inTs }
            .map { it.inTs to it.outTs }.sortedBy { it.first }
        var total = 0L; var curStart = 0L; var curEnd = 0L
        for ((start, end) in intervals) {
            if (curEnd == 0L || start > curEnd) {
                if (curEnd > curStart) total += curEnd - curStart
                curStart = start; curEnd = end
            } else if (end > curEnd) curEnd = end
        }
        if (curEnd > curStart) total += curEnd - curStart
        return total
    }

    /** ¿El día cuenta como trabajado? Al menos un turno cerrado. */
    fun isWorkedDay(day: DayRecord?): Boolean =
        day?.shifts?.any { it.inTs > 0L && it.outTs > 0L } == true

    /**
     * Estado del día para el panel. `scheduled` = el día es laboral según
     * los días de trabajo del perfil. Nunca es FALTA un día de descanso,
     * un día con permiso/vacaciones ni un día que todavía no termina.
     * `faltaStartDate` = fecha del primer inicio de turno (`yyyy-MM-dd`
     * o con hora, como la trae el evento TR; la creación del perfil es
     * la referencia cuando no se guardó el primer turno): un día sin
     * registro anterior a esa fecha es SIN_REGISTRO, nunca FALTA. Si no
     * se conoce la fecha (""), el día sin registro tampoco es falta: no
     * se puede asegurar que el trabajador ya había empezado.
     */
    fun dayStatus(
        day: DayRecord?,
        date: String,
        today: String,
        scheduled: Boolean,
        expectedMillis: Long = 0L,
        faltaStartDate: String = ""
    ): String {
        if (day?.exception == EXCEPTION_PERMISO) return DAY_PERMISO
        if (day?.exception == EXCEPTION_VACACIONES) return DAY_VACACIONES
        if (!scheduled) return DAY_DESCANSO
        val shifts = day?.shifts.orEmpty()
        if (shifts.isEmpty()) {
            val start = isoDate(faltaStartDate)
            return when {
                date < today && start.isBlank() -> DAY_SIN_REGISTRO
                date < today && date < start -> DAY_SIN_REGISTRO
                date < today -> DAY_FALTA
                date == today -> DAY_SIN_REGISTRO
                else -> DAY_FUTURO
            }
        }
        if (shifts.any { it.status == SHIFT_EN_CURSO }) {
            return if (date < today) DAY_INCOMPLETO else DAY_EN_CURSO
        }
        if (shifts.any { it.status == SHIFT_SALIDA_ANTICIPADA }) return DAY_SALIDA_ANTICIPADA
        if (shifts.any { it.status == SHIFT_SALIDA_SIN_ENTRADA }) return DAY_INCOMPLETO
        if (expectedMillis > 0L && workedMillis(day) < expectedMillis) return DAY_INCOMPLETO
        return DAY_TRABAJADO
    }

    /** Fechas con FALTA en un rango: días laborales pasados sin registro y sin excepción,
     * desde el primer inicio de turno en adelante. */
    fun absences(
        days: Map<String, DayRecord>,
        startDate: String,
        endDate: String,
        workDays: Set<String>,
        today: String,
        faltaStartDate: String = ""
    ): List<String> {
        val out = mutableListOf<String>()
        var current = startDate
        while (current <= endDate && current.isNotBlank()) {
            val day = days[current]
            val scheduled = dayOfWeekName(current) in workDays
            if (scheduled && current < today && dayStatus(day, current, today, scheduled, 0L, faltaStartDate) == DAY_FALTA) {
                out.add(current)
            }
            current = nextDay(current)
        }
        return out
    }

    /** Siguiente día `yyyy-MM-dd` ("" si la fecha no es válida). */
    fun nextDay(date: String): String {
        return try {
            val parsed = dateFormat("yyyy-MM-dd").parse(date) ?: return ""
            val cal = Calendar.getInstance().apply { time = parsed; add(Calendar.DAY_OF_YEAR, 1) }
            dateFormat("yyyy-MM-dd").format(cal.time)
        } catch (_: Exception) {
            ""
        }
    }

    // ---- Resumen de periodo (lo que alimenta la nómina, §10) ----

    /**
     * Días, turnos, horas, retardos y faltas de un periodo. Un doble turno
     * suma horas y turnos, pero el día se cuenta una sola vez.
     */
    fun periodSummary(
        days: Map<String, DayRecord>,
        startDate: String,
        endDate: String,
        workDays: Set<String>,
        today: String,
        expectedMillisPerDay: Long = 0L,
        faltaStartDate: String = ""
    ): PeriodSummary {
        var workedDays = 0
        var shifts = 0
        var hoursMillis = 0L
        var lateCount = 0
        var incompleteDays = 0
        var permissionDays = 0
        var vacationDays = 0
        var current = startDate
        while (current <= endDate && current.isNotBlank()) {
            val day = days[current]
            if (day != null) {
                if (isWorkedDay(day)) workedDays++
                shifts += day.shifts.count { it.inTs > 0L && it.outTs > 0L }
                hoursMillis += workedMillis(day)
                lateCount += day.shifts.count { it.late }
                when (dayStatus(day, current, today, dayOfWeekName(current) in workDays, expectedMillisPerDay, faltaStartDate)) {
                    DAY_INCOMPLETO -> incompleteDays++
                    DAY_PERMISO -> permissionDays++
                    DAY_VACACIONES -> vacationDays++
                }
            }
            current = nextDay(current)
        }
        val absenceCount = absences(days, startDate, endDate, workDays, today, faltaStartDate).size
        return PeriodSummary(
            workedDays = workedDays, shifts = shifts, hoursMillis = hoursMillis,
            lateCount = lateCount, absenceCount = absenceCount,
            incompleteDays = incompleteDays, permissionDays = permissionDays,
            vacationDays = vacationDays
        )
    }

    /**
     * Resumen del mes (referencia del dueño). Reutiliza [periodSummary];
     * las horas adicionales y los cierres anticipados se cuentan día por
     * día. Un segundo turno suma horas, pero no duplica el día trabajado:
     * las horas adicionales son por día, no por turno.
     */
    fun monthSummary(
        days: Map<String, DayRecord>,
        startDate: String,
        endDate: String,
        workDays: Set<String>,
        today: String,
        expectedMillisPerDay: Long = 0L,
        faltaStartDate: String = ""
    ): MonthSummary {
        val base = periodSummary(days, startDate, endDate, workDays, today, expectedMillisPerDay, faltaStartDate)
        var overtimeMillis = 0L
        var earlyExitDays = 0
        var current = startDate
        while (current <= endDate && current.isNotBlank()) {
            val day = days[current]
            if (day != null) {
                if (expectedMillisPerDay > 0L) {
                    overtimeMillis += (workedMillis(day) - expectedMillisPerDay).coerceAtLeast(0L)
                }
                if (day.shifts.any { it.status == SHIFT_SALIDA_ANTICIPADA }) {
                    earlyExitDays++
                }
            }
            current = nextDay(current)
        }
        return MonthSummary(
            workedDays = base.workedDays,
            shifts = base.shifts,
            hoursMillis = base.hoursMillis,
            overtimeMillis = overtimeMillis,
            lateCount = base.lateCount,
            absenceCount = base.absenceCount,
            earlyExitDays = earlyExitDays,
            incompleteDays = base.incompleteDays,
            permissionDays = base.permissionDays,
            vacationDays = base.vacationDays
        )
    }

    /** Etiqueta del turno en la tabla por día: ÚNICO TURNO, PRIMER/SEGUNDO TURNO. */
    fun shiftDisplayLabel(index: Int, total: Int): String = when {
        total <= 1 -> "ÚNICO TURNO"
        index == 0 -> "PRIMER TURNO"
        index == 1 -> "SEGUNDO TURNO"
        else -> "TURNO ${index + 1}"
    }

    /** Totales del panel del patrón para una fecha. `faltaStartDateByWorker`
     * lleva, por trabajador, la fecha de su primer inicio de turno (o la
     * creación de su perfil como referencia cuando no se guardó): sin
     * ella, un día sin registro no cuenta como falta. */
    fun panelTotals(
        daysByWorker: Map<String, DayRecord?>,
        date: String,
        today: String,
        workDaysByWorker: Map<String, Set<String>>,
        faltaStartDateByWorker: Map<String, String> = emptyMap()
    ): PanelTotals {
        var entered = 0
        var late = 0
        var inProgress = 0
        var exited = 0
        var absences = 0
        var unclosed = 0
        var inconsistencies = 0
        for ((workerId, day) in daysByWorker) {
            val shifts = day?.shifts.orEmpty()
            if (shifts.any { it.inTs > 0L }) entered++
            if (shifts.any { it.late }) late++
            if (shifts.any { it.status == SHIFT_EN_CURSO }) {
                inProgress++
                unclosed += shifts.count { it.status == SHIFT_EN_CURSO }
            }
            if (shifts.any { it.outTs > 0L }) exited++
            if (shifts.any { it.inconsistent }) inconsistencies++
            val scheduled = dayOfWeekName(date) in (workDaysByWorker[workerId].orEmpty())
            if (dayStatus(day, date, today, scheduled, 0L, faltaStartDateByWorker[workerId].orEmpty()) == DAY_FALTA) absences++
        }
        return PanelTotals(
            totalWorkers = daysByWorker.size,
            entered = entered,
            notEntered = daysByWorker.size - entered,
            late = late,
            inProgress = inProgress,
            exited = exited,
            absences = absences,
            unclosedShifts = unclosed,
            inconsistencies = inconsistencies
        )
    }

    // ---- Correcciones ----

    /**
     * Corrige un turno. El registro original queda en [Correction] y el
     * turno vivo toma los valores corregidos. Si la nómina del periodo ya
     * está PAGADA, NO se toca el registro vivo: la corrección queda
     * registrada con [Correction.applied] = false para que el patrón la vea
     * y decida; la nómina pagada no se altera en silencio.
     */
    fun applyCorrection(
        day: DayRecord?,
        shiftIdValue: String,
        newInTs: Long,
        newOutTs: Long,
        motive: String,
        by: String,
        atMillis: Long,
        payrollPaid: Boolean,
        schedule: Schedule? = null
    ): CorrectionResult {
        val base = day ?: return CorrectionResult.NotFound(DayRecord("", "", emptyList()))
        val shift = base.shifts.firstOrNull { it.id == shiftIdValue }
            ?: return CorrectionResult.NotFound(base)
        val newStatus = when {
            newOutTs <= 0L -> SHIFT_EN_CURSO
            shift.status == SHIFT_CERRADA_POR_PATRON -> SHIFT_CERRADA_POR_PATRON
            else -> SHIFT_COMPLETADA
        }
        val correction = Correction(
            id = "CORR-${atMillis}-$shiftIdValue",
            employeeId = base.employeeId, date = base.date, shiftId = shiftIdValue,
            originalInTs = shift.inTs, originalOutTs = shift.outTs,
            originalStatus = shift.status,
            correctedInTs = stableTs(newInTs), correctedOutTs = stableTs(newOutTs),
            correctedStatus = newStatus,
            motive = motive, by = by, atMillis = atMillis,
            payrollPaid = payrollPaid, applied = !payrollPaid
        )
        if (payrollPaid) return CorrectionResult.BlockedByPaidPayroll(base, correction)
        val otherEarlier = base.shifts.any {
            it.id != shiftIdValue && it.inTs > 0L && it.inTs < stableTs(newInTs)
        }
        val correctedLate = if (!otherEarlier && newInTs > 0L) lateMinutes(newInTs, schedule) else 0
        val corrected = shift.copy(
            inTs = stableTs(newInTs), outTs = stableTs(newOutTs),
            status = newStatus, corrected = true,
            lateMinutes = correctedLate,
            late = correctedLate > 0,
            motive = motive
        )
        val shifts = base.shifts.map { if (it.id == shiftIdValue) corrected else it }
        return CorrectionResult.Applied(withShifts(base, base.employeeId, base.date, shifts), correction)
    }

    // ---- Entrada/salida por sincronización (idempotente por ID de evento) ----

    /** ¿Ya se aplicó este ID de evento en el día (entrada o salida)? */
    fun hasEventId(day: DayRecord?, eventId: String): Boolean {
        if (eventId.isBlank()) return false
        return day?.shifts?.any { it.inEventId == eventId || it.outEventId == eventId } == true
    }

    /**
     * Aplica un evento AE ya validado: si el ID ya se aplicó, devuelve el
     * día sin cambios (no duplica). Si ese día ya hay un turno con la
     * misma hora de entrada, el dato también se trata como ya aplicado
     * (el mismo evento reenviado con otro ID no crea otro turno, igual
     * que mergeShift con los reportes). Si hay un turno abierto, crea el
     * nuevo turno marcando ambos como inconsistentes (el evento no puede
     * preguntar; el panel lo muestra para resolver).
     *
     * Bloqueo por vacaciones/permisos (orden del dueño 2026-12-01): si el
     * día tiene una excepción aprobada, el evento AE se consume SIN crear
     * turno (se devuelve el día sin cambios y no se reintenta después:
     * la hora de entrada ya pasó y el trabajador no debía entrar ese día).
     */
    fun applySyncIn(
        day: DayRecord?,
        employeeId: String,
        date: String,
        ts: Long,
        shiftLabel: String,
        eventId: String,
        schedule: Schedule?,
        // Retardo TAR del evento AE (auditoría 2026-12-07 M5): si viene
        // (> 0) se guarda tal cual; si no, el núcleo lo recalcula.
        reportedLateMinutes: Int = 0
    ): DayRecord {
        val base = day ?: DayRecord(employeeId, date, emptyList())
        if (hasEventId(base, eventId)) return base
        if (base.shifts.any { it.inTs > 0L && it.inTs == stableTs(ts) }) return base
        // 2026-12-27: AS antes que AE. Si ya hay una salida huérfana
        // de este día posterior a la entrada, el AE la reconcilia:
        // queda UN turno cerrado entrada→salida, sin turno abierto
        // extra y sin falta falsa. Idempotente por eventId/hora.
        val orphan = base.shifts
            .filter { it.status == SHIFT_SALIDA_SIN_ENTRADA && it.inTs <= 0L && it.outTs > stableTs(ts) }
            .sortedWith(compareBy<ShiftRecord> { if (shiftLabel.isNotBlank() && it.shiftLabel == shiftLabel) 0 else 1 }
                .thenBy { it.outTs })
            .firstOrNull()
        if (orphan != null) {
            val late = if (base.shifts.none { it.inTs > 0L }) {
                if (reportedLateMinutes > 0) reportedLateMinutes else lateMinutes(ts, schedule)
            } else 0
            val closed = orphan.copy(
                id = shiftId(employeeId, date, stableTs(ts)),
                date = date, inTs = stableTs(ts),
                shiftLabel = shiftLabel.ifBlank { orphan.shiftLabel },
                lateMinutes = late, late = late > 0,
                status = SHIFT_COMPLETADA, source = SOURCE_SYNC,
                inEventId = eventId, inconsistent = false
            )
            return withShifts(base, employeeId, date,
                base.shifts.map { if (it.id == orphan.id) closed else it })
        }
        return when (val result = registerIn(base, employeeId, date, ts, shiftLabel, SOURCE_SYNC, eventId, schedule, reportedLateMinutes)) {
            is InResult.Created -> result.day
            is InResult.Blocked -> base
            is InResult.AlreadyOpen -> registerInForce(base, employeeId, date, ts, shiftLabel, SOURCE_SYNC, eventId, schedule, reportedLateMinutes).day
        }
    }

    /**
     * Aplica un evento AS ya validado: si el ID ya se aplicó, devuelve el
     * día sin cambios. Si ese día ya hay un turno cerrado a la misma hora
     * de salida, el dato también se trata como ya aplicado.
     */
    fun applySyncOut(
        day: DayRecord?,
        employeeId: String,
        date: String,
        ts: Long,
        shiftLabel: String,
        eventId: String,
        motive: String?,
        schedule: Schedule?
    ): DayRecord {
        val base = day ?: DayRecord(employeeId, date, emptyList())
        if (hasEventId(base, eventId)) return base
        if (base.shifts.any { it.outTs > 0L && it.outTs == stableTs(ts) }) return base
        return registerOut(base, employeeId, date, ts, shiftLabel, SOURCE_SYNC, eventId, motive, schedule).let {
            when (it) {
                is OutResult.Closed -> it.day
                is OutResult.Orphan -> it.day
            }
        }
    }

    // ---- Acceso: cada trabajador solo ve lo suyo (§8) ----

    fun canView(viewerIsPatron: Boolean, viewerEmployeeId: String?, targetEmployeeId: String): Boolean {
        if (viewerIsPatron) return true
        return !viewerEmployeeId.isNullOrBlank() && viewerEmployeeId == targetEmployeeId
    }

    // ---- Texto para pantalla ----

    /** Hora de salida para mostrar: "EN CURSO" si todavía no hay salida (nunca inventada). */
    fun displayOutHour(shift: ShiftRecord): String =
        if (shift.outTs <= 0L) DISPLAY_EN_CURSO else hourMinute(shift.outTs)

    fun displayInHour(shift: ShiftRecord): String =
        if (shift.inTs <= 0L) "—" else hourMinute(shift.inTs)

    fun statusLabel(status: String): String = when (status) {
        SHIFT_EN_CURSO -> "JORNADA EN CURSO"
        SHIFT_COMPLETADA -> "JORNADA COMPLETADA"
        SHIFT_SALIDA_ANTICIPADA -> "SALIDA ANTICIPADA"
        SHIFT_CERRADA_POR_PATRON -> "CERRADA POR EL PATRÓN"
        SHIFT_SALIDA_SIN_ENTRADA -> "SALIDA SIN ENTRADA"
        else -> status
    }

    /**
     * Estado de un DÍA en palabras simples, las mismas que ya usa la
     * pantalla (reporte de asistencias compartido; auditoría, hallazgo 15).
     */
    fun dayStatusLabel(status: String): String = when (status) {
        DAY_TRABAJADO -> "Jornada completada"
        DAY_FALTA -> "No asistió"
        DAY_DESCANSO -> "Descanso"
        DAY_PERMISO -> "Permiso"
        DAY_VACACIONES -> "Vacaciones"
        DAY_EN_CURSO -> "En curso"
        DAY_INCOMPLETO -> "Incompleto"
        DAY_SALIDA_ANTICIPADA -> "Cierre anticipado"
        DAY_SIN_REGISTRO -> "Sin registro"
        DAY_FUTURO -> "Sin registro"
        else -> status
    }

    // ---- Vacaciones (Ley Federal del Trabajo, tabla del dueño 2026-12-01) ----

    /**
     * Días de vacaciones por años completos de servicio, según la tabla
     * de la Ley Federal del Trabajo que ordenó el dueño: 1 año 12 días,
     * 2 años 14, 3 años 16, 4 años 18, 5 años 20, 6 a 10 años 22, 11 a 15
     * años 24, 16 a 20 años 26, 21 a 25 años 28, 26 a 30 años 30, 31 a 35
     * años 32. Menos de un año: 0. Más de 35 años: 32 (tope de la tabla).
     */
    fun vacationDaysForYears(years: Int): Int = when {
        years < 1 -> 0
        years == 1 -> 12
        years == 2 -> 14
        years == 3 -> 16
        years == 4 -> 18
        years == 5 -> 20
        years <= 10 -> 22
        years <= 15 -> 24
        years <= 20 -> 26
        years <= 25 -> 28
        years <= 30 -> 30
        else -> 32
    }

    /**
     * Años completos de servicio desde la fecha de creación del perfil
     * (antigüedad) hasta hoy. 0 si no se conoce la fecha de creación o si
     * todavía no cumple el primer año.
     */
    fun yearsOfService(createdAt: String, today: String): Int {
        val start = isoDate(createdAt)
        val end = isoDate(today)
        if (start.isBlank() || end.isBlank() || end < start) return 0
        return try {
            val startCal = Calendar.getInstance().apply {
                time = dateFormat("yyyy-MM-dd").parse(start) ?: return 0
            }
            val endCal = Calendar.getInstance().apply {
                time = dateFormat("yyyy-MM-dd").parse(end) ?: return 0
            }
            var years = endCal.get(Calendar.YEAR) - startCal.get(Calendar.YEAR)
            val endMonth = endCal.get(Calendar.MONTH)
            val startMonth = startCal.get(Calendar.MONTH)
            if (endMonth < startMonth ||
                (endMonth == startMonth && endCal.get(Calendar.DAY_OF_MONTH) < startCal.get(Calendar.DAY_OF_MONTH))
            ) years--
            years.coerceAtLeast(0)
        } catch (_: Exception) {
            0
        }
    }

    /** Días de vacaciones que le corresponden por ley, por su antigüedad. */
    fun vacationEntitlement(createdAt: String, today: String): Int =
        vacationDaysForYears(yearsOfService(createdAt, today))

    /** Días de vacaciones ya tomados en un año ("2026"): días con excepción VACACIONES. */
    fun vacationDaysTaken(days: Map<String, DayRecord>, year: String): Int {
        if (year.length != 4) return 0
        return days.count { (date, day) -> date.startsWith("$year-") && day.exception == EXCEPTION_VACACIONES }
    }

    // ---- Serialización (Mapas planos: la tienda los convierte a JSONObject) ----
    // Las claves coinciden con `attendance_days` de OwnerPayrollStore para
    // que la nómina siga leyendo los turnos sin cambios.

    fun shiftToMap(shift: ShiftRecord): Map<String, Any?> {
        val map = linkedMapOf<String, Any?>()
        map["startedAt"] = shift.inTs
        map["closedAt"] = shift.outTs
        map["started"] = displayInHour(shift)
        map["closed"] = if (shift.outTs > 0L) hourMinute(shift.outTs) else ""
        map["status"] = legacyShiftStatus(shift.status, shift.inTs)
        map["source"] = shift.source
        map["reason"] = shift.motive
        map["lateMinutes"] = shift.lateMinutes
        map["late"] = shift.late
        map["shiftLabel"] = shift.shiftLabel
        map["inEventId"] = shift.inEventId
        map["outEventId"] = shift.outEventId
        map["inconsistent"] = shift.inconsistent
        map["corrected"] = shift.corrected
        return map
    }

    fun shiftFromMap(map: Map<String, Any?>): ShiftRecord? {
        val inTs = (map["startedAt"] as? Number)?.toLong() ?: return null
        val outTs = (map["closedAt"] as? Number)?.toLong() ?: 0L
        val employeeId = map["employeeId"] as? String ?: ""
        val date = map["date"] as? String ?: ""
        val legacy = map["status"] as? String ?: LEGACY_WORKED
        val status = coreShiftStatus(legacy, inTs)
        // El id de una salida huérfana se construye igual que en registerOut
        // (emp|fecha|outTs|OUT) para que no cambie al recargar el día.
        val id = if (inTs > 0L) shiftId(employeeId, date, inTs) else "$employeeId|$date|$outTs|OUT"
        return ShiftRecord(
            id = id, employeeId = employeeId, date = date,
            inTs = inTs, outTs = outTs,
            shiftLabel = map["shiftLabel"] as? String ?: "",
            lateMinutes = (map["lateMinutes"] as? Number)?.toInt() ?: 0,
            late = map["late"] as? Boolean ?: false,
            status = status,
            source = map["source"] as? String ?: SOURCE_REPORT,
            inEventId = map["inEventId"] as? String ?: "",
            outEventId = map["outEventId"] as? String ?: "",
            inconsistent = map["inconsistent"] as? Boolean ?: false,
            corrected = map["corrected"] as? Boolean ?: false,
            motive = map["reason"] as? String ?: ""
        )
    }

    fun dayToMap(day: DayRecord): Map<String, Any?> {
        val map = linkedMapOf<String, Any?>()
        map["shifts"] = day.shifts.map { shiftToMap(it) }
        map["status"] = legacyDayStatus(day.shifts)
        val closed = day.shifts.filter { it.inTs > 0L }
        map["started"] = closed.firstOrNull()?.let { displayInHour(it) } ?: ""
        map["closed"] = day.shifts.filter { it.outTs > 0L }.lastOrNull()?.let { hourMinute(it.outTs) } ?: ""
        map["startedAt"] = closed.firstOrNull()?.inTs ?: 0L
        map["closedAt"] = day.shifts.filter { it.outTs > 0L }.lastOrNull()?.outTs ?: 0L
        map["exception"] = day.exception
        map["exceptionMotive"] = day.exceptionMotive
        map["exceptionBy"] = day.exceptionBy
        map["exceptionAt"] = day.exceptionAtMillis
        map["exceptionPaid"] = day.exceptionPaid
        return map
    }

    @Suppress("UNCHECKED_CAST")
    fun dayFromMap(employeeId: String, date: String, map: Map<String, Any?>): DayRecord {
        val rawShifts = map["shifts"] as? List<*> ?: emptyList<Any?>()
        val shifts = rawShifts.mapNotNull { item ->
            val shiftMap = (item as? Map<String, Any?>)?.toMutableMap() ?: return@mapNotNull null
            shiftMap["employeeId"] = employeeId
            shiftMap["date"] = date
            shiftFromMap(shiftMap)
        }.sortedBy { if (it.inTs > 0L) it.inTs else Long.MAX_VALUE }
        val exception = map["exception"] as? String ?: EXCEPTION_NONE
        // Sin el dato guardado (días viejos): las vacaciones se
        // pagan y los permisos no, como antes.
        val exceptionPaid = if (map.containsKey("exceptionPaid")) {
            (map["exceptionPaid"] as? Boolean) ?: true
        } else {
            exception == EXCEPTION_VACACIONES
        }
        return DayRecord(
            employeeId = employeeId, date = date, shifts = shifts,
            exception = exception,
            exceptionMotive = map["exceptionMotive"] as? String ?: "",
            exceptionBy = map["exceptionBy"] as? String ?: "",
            exceptionAtMillis = (map["exceptionAt"] as? Number)?.toLong() ?: 0L,
            exceptionPaid = exceptionPaid
        )
    }

    fun scheduleToMap(schedule: Schedule): Map<String, Any?> = mapOf(
        "employeeId" to schedule.employeeId,
        "entryHour" to schedule.entryHour,
        "exitHour" to schedule.exitHour,
        "toleranceMin" to schedule.toleranceMin
    )

    fun scheduleFromMap(map: Map<String, Any?>): Schedule? {
        val employeeId = map["employeeId"] as? String ?: return null
        val entryHour = map["entryHour"] as? String ?: return null
        val exitHour = map["exitHour"] as? String ?: return null
        val tolerance = (map["toleranceMin"] as? Number)?.toInt() ?: 0
        if (!validHour(entryHour) || !validHour(exitHour)) return null
        return Schedule(employeeId, entryHour, exitHour, tolerance.coerceAtLeast(0))
    }

    fun correctionToMap(correction: Correction): Map<String, Any?> = mapOf(
        "id" to correction.id,
        "employeeId" to correction.employeeId,
        "date" to correction.date,
        "shiftId" to correction.shiftId,
        "originalInTs" to correction.originalInTs,
        "originalOutTs" to correction.originalOutTs,
        "originalStatus" to correction.originalStatus,
        "correctedInTs" to correction.correctedInTs,
        "correctedOutTs" to correction.correctedOutTs,
        "correctedStatus" to correction.correctedStatus,
        "motive" to correction.motive,
        "by" to correction.by,
        "atMillis" to correction.atMillis,
        "payrollPaid" to correction.payrollPaid,
        "applied" to correction.applied
    )

    fun correctionFromMap(map: Map<String, Any?>): Correction? {
        val id = map["id"] as? String ?: return null
        return Correction(
            id = id,
            employeeId = map["employeeId"] as? String ?: "",
            date = map["date"] as? String ?: "",
            shiftId = map["shiftId"] as? String ?: "",
            originalInTs = (map["originalInTs"] as? Number)?.toLong() ?: 0L,
            originalOutTs = (map["originalOutTs"] as? Number)?.toLong() ?: 0L,
            originalStatus = map["originalStatus"] as? String ?: "",
            correctedInTs = (map["correctedInTs"] as? Number)?.toLong() ?: 0L,
            correctedOutTs = (map["correctedOutTs"] as? Number)?.toLong() ?: 0L,
            correctedStatus = map["correctedStatus"] as? String ?: "",
            motive = map["motive"] as? String ?: "",
            by = map["by"] as? String ?: "",
            atMillis = (map["atMillis"] as? Number)?.toLong() ?: 0L,
            payrollPaid = map["payrollPaid"] as? Boolean ?: false,
            applied = map["applied"] as? Boolean ?: false
        )
    }
}
