package com.sene.admin

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Calendar

/**
 * Decisiones fijas del dueño 2026-12-27 (nómina a fondo).
 * Sueldo $2,500 / 6 días / 8 h. Semana lun 2026-11-30 a sáb 2026-12-05.
 */
class Nomina20261227Test {
    private fun at(day: Int, hour: Int, minute: Int = 0, month: Int = Calendar.NOVEMBER): Long =
        Calendar.getInstance().apply {
            set(2026, month, day, hour, minute, 0); set(Calendar.MILLISECOND, 0)
        }.timeInMillis

    private val weekStart = at(29, 0) // domingo 29/11
    private val satEnd = at(5, 23, 59, Calendar.DECEMBER) + 59999L
    private fun shift(date: String, start: Long, end: Long) =
        OwnerPayrollStore.WorkedShift("emp1", date, start, end)

    private fun fullDays(days: List<Int>): List<OwnerPayrollStore.WorkedShift> =
        days.map { d ->
            val month = if (d >= 30) Calendar.NOVEMBER else Calendar.DECEMBER
            val date = if (d >= 30) "2026-11-$d" else "2026-12-0$d"
            shift(date, at(d, 8, month = month), at(d, 16, month = month))
        }

    private fun earned(shifts: List<OwnerPayrollStore.WorkedShift>, now: Long = satEnd, start: Long = weekStart) =
        OwnerPayrollStore.earnedSoFarCents(250000L, 6, 8, "emp1", shifts, start, now)

    @Test
    fun unaFaltaNeto208335SinDobleDescuento() {
        val gross = earned(fullDays(listOf(30, 1, 2, 3, 4))) // falta sábado
        assertEquals(208335L, gross)
        val net = OwnerPayrollStore.payrollNetCents(gross, 41667L, 0L, 0L, 0L)
        assertEquals(208335L, net.netCents)
        assertEquals(0L, net.absenceCents)
    }

    @Test
    fun retardo30MinNeto247398() {
        val shifts = fullDays(listOf(30, 1, 2, 3, 4)) +
            shift("2026-12-05", at(5, 8, 30, Calendar.DECEMBER), at(5, 16, month = Calendar.DECEMBER))
        val gross = earned(shifts)
        assertEquals(247398L, gross)
        assertEquals(247398L, OwnerPayrollStore.payrollNetCents(gross, 0L, 2604L, 0L, 0L).netCents)
    }

    @Test
    fun salidaUnaHoraAntesNeto244793() {
        val shifts = fullDays(listOf(30, 1, 2, 3, 4)) +
            shift("2026-12-05", at(5, 8, month = Calendar.DECEMBER), at(5, 15, month = Calendar.DECEMBER))
        val gross = earned(shifts)
        assertEquals(244793L, gross)
        assertEquals(244793L, OwnerPayrollStore.payrollNetCents(gross, 0L, 5208L, 0L, 0L).netCents)
    }

    @Test
    fun prestamoDentroDel50SinQueLaFaltaLoRecorte() {
        // Bruto con 1 falta $2,083.35; tope 50% = $1,041.67 entero
        // para préstamo: la falta ya no ocupa el tope.
        val net = OwnerPayrollStore.payrollNetCents(208335L, 41667L, 0L, 104167L, 0L)
        assertEquals(104167L, net.loanCents)
        assertEquals(104168L, net.netCents)
    }

    @Test
    fun turnoOlvidadoAcreditaHastaJornadaSinExtra() {
        val shifts = listOf(shift("2026-11-30", at(30, 8), 0L))
        // Revisado el miércoles: día completo máximo, no más.
        assertEquals(41667L, earned(shifts, at(2, 10, month = Calendar.DECEMBER)))
        assertEquals(41667L, OwnerPayrollStore.payrollNetCents(41667L, 0L, 5208L, 0L, 0L).netCents)
    }

    @Test
    fun traslapadosSeUnenNoInflan() {
        val shifts = listOf(
            shift("2026-11-30", at(30, 8), at(30, 12)),
            shift("2026-11-30", at(30, 8), at(30, 12))
        )
        // 4 h reales unidas = $208.33, no jornada completa.
        assertEquals(20833L, earned(shifts))
        assertEquals(4L * 3600000L, OwnerPayrollStore.unionMillis(
            listOf(at(30, 8) to at(30, 12), at(30, 10) to at(30, 12))))
    }

    @Test
    fun medianocheFinDeCicloNoPierdeHoras() {
        // Sábado 22:00 -> domingo 06:00 (8 h). Esta semana acredita
        // hasta el cierre del sábado; la siguiente, el resto.
        val night = listOf(shift("2026-12-05",
            at(5, 22, month = Calendar.DECEMBER), at(6, 6, month = Calendar.DECEMBER)))
        val thisWeek = earned(night)
        val nextStart = at(6, 0, month = Calendar.DECEMBER)
        val nextEnd = at(12, 23, 59, Calendar.DECEMBER) + 59999L
        val nextWeek = earned(night, nextEnd, nextStart)
        // 2 h esta semana + 6 h la siguiente = jornada completa.
        assertEquals(10417L, thisWeek)
        assertEquals(31250L, nextWeek)
        assertEquals(41667L, thisWeek + nextWeek)
    }

    @Test
    fun asHuerfanaSeReconciliaAlLlegarAe() {
        val worker = "emp1"; val date = "2026-11-30"
        val schedule = AttendanceCore.Schedule(worker, "08:00", "16:00", 5)
        var day = AttendanceCore.applySyncOut(null, worker, date,
            AttendanceCore.tsOf(date, "16:00"), "", "AS-1", null, schedule)
        assertEquals(1, day.shifts.size)
        assertEquals(AttendanceCore.SHIFT_SALIDA_SIN_ENTRADA, day.shifts[0].status)
        day = AttendanceCore.applySyncIn(day, worker, date,
            AttendanceCore.tsOf(date, "08:00"), "", "AE-1", schedule)
        assertEquals(1, day.shifts.size)
        assertEquals(AttendanceCore.SHIFT_COMPLETADA, day.shifts[0].status)
        assertEquals(8L * 3600000L, AttendanceCore.workedMillis(day))
        // Idempotente: repetir AE/AS no duplica.
        val again = AttendanceCore.applySyncIn(day, worker, date,
            AttendanceCore.tsOf(date, "08:00"), "", "AE-1", schedule)
        assertEquals(1, again.shifts.size)
        val againOut = AttendanceCore.applySyncOut(again, worker, date,
            AttendanceCore.tsOf(date, "16:00"), "", "AS-1", null, schedule)
        assertEquals(1, againOut.shifts.size)
    }

    @Test
    fun trLlevaVersionAlEmitir() {
        val line = AdminProfileSync.profileEventLine(
            eventId = "E1", tsMillis = 1000L, employeeId = "emp1", name = "Ana",
            phone = "", salaryCents = 250000L, payDayName = "sábado",
            dailyHours = 8, workDaysRaw = "lunes", createdAtRaw = "",
            position = "", entryHour = null, exitHour = null, toleranceMin = null,
            version = 123456789L
        )
        assertTrue(line.contains("|VER=123456789"))
        val timeOff = AdminProfileSync.timeOffEventLine("E2", 1000L, "emp1",
            "-", "2026-11-20/2026-11-20", "-", "2026-11-20/2026-11-20", version = 99L)
        assertTrue(timeOff.contains("|VER=99"))
    }

    @Test
    fun permisoPasadoViajaEnLaLista() {
        val days = mapOf("2026-11-20" to "PERMISO")
        // Sin includeDate, un día de semana pasada no viaja.
        assertEquals("-" to "-", AdminProfileSync.timeOffFields(days, "2026-12-27"))
        // Con includeDate (día recién aprobado), sí viaja con su goce.
        assertEquals("-" to "2026-11-20/2026-11-20",
            AdminProfileSync.timeOffFields(days, "2026-12-27", "2026-11-20"))
    }

    @Test
    fun sabadoDeCierreSePuedePagarEseDia() {
        assertTrue(OwnerPayrollStore.payrollPayableOn("2026-12-05", "2026-12-05"))
        assertTrue(OwnerPayrollStore.payrollPayableOn("2026-12-05", "2026-12-06"))
        assertFalse(OwnerPayrollStore.payrollPayableOn("2026-12-05", "2026-12-04"))
    }
}
