package com.sene.admin

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Calendar

/**
 * Días en números (1 domingo … 7 sábado, como los manda SENE VENTAS) a
 * nombres: la nómina solo entiende nombres (auditoría 2026-11-30, hallazgo 1).
 * La traducción vive en upsertProfile, así que todo perfil que llega por TR
 * se guarda ya por nombre.
 */
class OwnerPayrollStoreTest {

    @Test
    fun dayNumbersBecomeNames() {
        assertEquals("domingo", OwnerPayrollStore.normalizeDayName("1"))
        assertEquals("lunes", OwnerPayrollStore.normalizeDayName("2"))
        assertEquals("martes", OwnerPayrollStore.normalizeDayName("3"))
        assertEquals("miércoles", OwnerPayrollStore.normalizeDayName("4"))
        assertEquals("jueves", OwnerPayrollStore.normalizeDayName("5"))
        assertEquals("viernes", OwnerPayrollStore.normalizeDayName("6"))
        assertEquals("sábado", OwnerPayrollStore.normalizeDayName("7"))
    }

    @Test
    fun dayNamesStayAsTheyAre() {
        assertEquals("lunes", OwnerPayrollStore.normalizeDayName("lunes"))
        assertEquals("sábado", OwnerPayrollStore.normalizeDayName("sábado"))
        assertEquals("", OwnerPayrollStore.normalizeDayName(""))
    }

    @Test
    fun workDaysNumbersBecomeNames() {
        assertEquals(
            "lunes,martes,miércoles,jueves,viernes,sábado",
            OwnerPayrollStore.normalizeWorkDays("2,3,4,5,6,7")
        )
        assertEquals("lunes,martes", OwnerPayrollStore.normalizeWorkDays("lunes, martes"))
        assertEquals("", OwnerPayrollStore.normalizeWorkDays(""))
    }

    @Test
    fun orphanShiftWithoutEntryCountsZeroWorkedMillis() {
        // 2026-12-01: la salida de las 00:12 quedó como turno huérfano sin
        // entrada (startedAt=0). Su closedAt es una marca de tiempo, no
        // horas: contarla como trabajada inflaba el neto a $179,610,012.00.
        assertEquals(0L, OwnerPayrollStore.workedMillisOfShift(0L, 1796105520000L))
        assertEquals(0L, OwnerPayrollStore.workedMillisOfShift(1796103458937L, 0L))
        assertEquals(0L, OwnerPayrollStore.workedMillisOfShift(1796105553415L, 1796103458937L))
        assertEquals(2094478L, OwnerPayrollStore.workedMillisOfShift(1796103458937L, 1796105553415L))
    }

    // Falta por fecha de creación del perfil (nómina): la fecha guardada
    // manda; si no se guardó, la evidencia más antigua de este perfil.
    @Test
    fun faltaStartDateUsesKnownDatesFirst() {
        val withDates = OwnerPayrollStore.Profile("15", "Mónica Isabel", "3325142147", 250000L,
            "viernes", "lunes,martes,miércoles,jueves,viernes,sábado", 9, "2026-12-01 18:00:00", "2026-12-01", "")
        assertEquals("2026-12-01", OwnerPayrollStore.faltaStartDate(withDates, "2026-11-20"))
        val onlyFirstShift = withDates.copy(createdAt = "", firstShiftAt = "2026-12-01 18:41:00")
        assertEquals("2026-12-01", OwnerPayrollStore.faltaStartDate(onlyFirstShift, "2026-11-20"))
    }

    @Test
    fun faltaStartDateFallsBackToEarliestDayOfThisProfile() {
        // Caso del dueño (Mónica, perfil creado 01/12/2026 sin fecha
        // guardada): su primer día guardado es el 01/12, así que el
        // lunes 30/11 queda antes del inicio y no es falta.
        val noDates = OwnerPayrollStore.Profile("15", "Mónica Isabel", "3325142147", 250000L,
            "viernes", "lunes,martes,miércoles,jueves,viernes,sábado", 9, "", "", "")
        assertEquals("2026-12-01", OwnerPayrollStore.faltaStartDate(noDates, "2026-12-01"))
        assertEquals("", OwnerPayrollStore.faltaStartDate(noDates, ""))
        assertEquals("", OwnerPayrollStore.faltaStartDate(noDates.copy(createdAt = "No disponible"), ""))
    }
    // Tope 50% de préstamos y consumos (2026-12-01). Los ejemplos salen
    // de la cuenta real de nómina: Mónica, sueldo semanal $2,500.00
    // (250000 centavos), 6 días laborales. Un día trabajado devenga
    // (250000*1+3)/6 = 41667 centavos ($416.67, igual que una falta de
    // un día); la mitad es 20833 centavos ($208.33).

    @Test
    fun loanConsumptionCapIsHalfOfAccrued() {
        assertEquals(0L, OwnerPayrollStore.loanConsumptionCapCents(0L))
        assertEquals(20833L, OwnerPayrollStore.loanConsumptionCapCents(41667L))
        assertEquals(0L, OwnerPayrollStore.loanConsumptionCapCents(-100L))
    }

    @Test
    fun loanConsumptionAvailableSubtractsAlreadyTaken() {
        assertEquals(20833L, OwnerPayrollStore.loanConsumptionAvailableCents(41667L, 0L, 0L))
        assertEquals(5833L, OwnerPayrollStore.loanConsumptionAvailableCents(41667L, 10000L, 5000L))
        assertEquals(0L, OwnerPayrollStore.loanConsumptionAvailableCents(41667L, 20833L, 1L))
        assertEquals(0L, OwnerPayrollStore.loanConsumptionAvailableCents(0L, 0L, 0L))
    }

    @Test
    fun canTakeLoanOrConsumptionChecksAmountAgainstAvailable() {
        assertFalse(OwnerPayrollStore.canTakeLoanOrConsumption(0L, 0L, 0L, 100L))
        assertFalse(OwnerPayrollStore.canTakeLoanOrConsumption(0L, 0L, 0L, 0L))
        assertTrue(OwnerPayrollStore.canTakeLoanOrConsumption(41667L, 0L, 0L, 20833L))
        assertFalse(OwnerPayrollStore.canTakeLoanOrConsumption(41667L, 0L, 0L, 20834L))
        assertTrue(OwnerPayrollStore.canTakeLoanOrConsumption(41667L, 10000L, 5000L, 5833L))
        assertFalse(OwnerPayrollStore.canTakeLoanOrConsumption(41667L, 10000L, 5000L, 5834L))
    }

    // Devengado por minutos realmente trabajados (2026-12-01, alineado
    // con VENTAS `earnedSoFarCents`): los mismos números que
    // EarnedSoFarTest en VENTAS. Sueldo semanal $2,500.00 (250000
    // centavos), 6 días laborales, 8 horas por día. Un día completo vale
    // 250000/6 = $416.67 (41667 centavos). Periodo de ejemplo: empieza el
    // sábado 28/11/2026; hoy es viernes 04/12/2026 a las 10:00.
    private val topeWeeklySalaryCents = 250000L
    private val topeWorkDays = 6
    private val topeDailyHours = 8
    private val topeProfileId = "emp1"

    private fun topeAt(year: Int, month: Int, day: Int, hour: Int = 10, minute: Int = 0): Long =
        Calendar.getInstance().apply {
            set(year, month, day, hour, minute, 0)
            set(Calendar.MILLISECOND, 0)
        }.timeInMillis

    private val topePeriodStart = topeAt(2026, Calendar.NOVEMBER, 28, 0, 0)
    private val topeToday = topeAt(2026, Calendar.DECEMBER, 4, 10, 0)

    private fun topeShift(date: String, start: Long, end: Long, id: String = topeProfileId) =
        OwnerPayrollStore.WorkedShift(id, date, start, end)

    private fun topeEarned(shifts: List<OwnerPayrollStore.WorkedShift>, now: Long = topeToday): Long =
        OwnerPayrollStore.earnedSoFarCents(topeWeeklySalaryCents, topeWorkDays, topeDailyHours, topeProfileId, shifts, topePeriodStart, now)

    @Test
    fun monicaTwelveMinutesEarnsAboutTenPesos() {
        // (a) Caso del dueño: Mónica, 01/12/2026, entró 18:41 y pidió el
        // préstamo 18:53, con 12 minutos trabajados: devengado $10.42
        // (1042 centavos), disponible $5.21 (521 centavos). Un préstamo
        // de $500.00 no cabe; uno de $5.00 sí, y de $5.21 también.
        val shifts = listOf(topeShift("2026-12-01", topeAt(2026, Calendar.DECEMBER, 1, 18, 41), 0L))
        val now = topeAt(2026, Calendar.DECEMBER, 1, 18, 53)
        assertEquals(1042L, topeEarned(shifts, now))
        assertEquals(521L, OwnerPayrollStore.loanConsumptionAvailableCents(1042L, 0L, 0L))
        assertTrue(OwnerPayrollStore.canTakeLoanOrConsumption(1042L, 0L, 0L, 500L))
        assertTrue(OwnerPayrollStore.canTakeLoanOrConsumption(1042L, 0L, 0L, 521L))
        assertFalse(OwnerPayrollStore.canTakeLoanOrConsumption(1042L, 0L, 0L, 522L))
        assertFalse(OwnerPayrollStore.canTakeLoanOrConsumption(1042L, 0L, 0L, 50000L))
    }

    @Test
    fun oneFullDayEarnsOneDailyWage() {
        // (b) Lunes 30/11, turno completo de 8:00 a 16:00: un día =
        // $416.67; disponible $208.33, no la mitad del sueldo semanal.
        val shifts = listOf(topeShift("2026-11-30", topeAt(2026, Calendar.NOVEMBER, 30, 8, 0), topeAt(2026, Calendar.NOVEMBER, 30, 16, 0)))
        assertEquals(41667L, topeEarned(shifts))
        assertEquals(20833L, OwnerPayrollStore.loanConsumptionAvailableCents(41667L, 0L, 0L))
    }

    @Test
    fun shortClosedDayEarnsLess() {
        // (c) Lunes 30/11, salió antes: 6 de 8 horas = $312.50, no el día
        // completo. La salida anticipada ya viene descontada aquí.
        val shifts = listOf(topeShift("2026-11-30", topeAt(2026, Calendar.NOVEMBER, 30, 8, 0), topeAt(2026, Calendar.NOVEMBER, 30, 14, 0)))
        assertEquals(31250L, topeEarned(shifts))
        assertEquals(15625L, OwnerPayrollStore.loanConsumptionAvailableCents(31250L, 0L, 0L))
    }

    @Test
    fun openDayCountsMinutesSoFar() {
        // (c) Hoy viernes 04/12, turno abierto desde las 8:00 y son las
        // 10:00: 2 horas trabajadas = $104.17; disponible $52.08.
        val shifts = listOf(topeShift("2026-12-04", topeAt(2026, Calendar.DECEMBER, 4, 8, 0), 0L))
        assertEquals(10417L, topeEarned(shifts))
        assertEquals(5208L, OwnerPayrollStore.loanConsumptionAvailableCents(10417L, 0L, 0L))
    }

    @Test
    fun noRecordEarnsNothing() {
        // (d) Día sin registro: $0. Sin trabajar nada no hay nada
        // generado: disponible 0, no se puede pedir prestado ni consumir.
        assertEquals(0L, topeEarned(emptyList()))
        assertEquals(0L, OwnerPayrollStore.loanConsumptionAvailableCents(0L, 0L, 0L))
        assertFalse(OwnerPayrollStore.canTakeLoanOrConsumption(0L, 0L, 0L, 100L))
    }

    @Test
    fun absenceDayEarnsNothingWhileWorkedDaysCount() {
        // (d) Lunes 30/11 completo ($416.67) y martes 01/12 sin registro
        // ($0): el martes no suma nada, solo cuenta lo trabajado.
        val shifts = listOf(topeShift("2026-11-30", topeAt(2026, Calendar.NOVEMBER, 30, 8, 0), topeAt(2026, Calendar.NOVEMBER, 30, 16, 0)))
        assertEquals(41667L, topeEarned(shifts, topeAt(2026, Calendar.DECEMBER, 2, 10, 0)))
    }

    @Test
    fun closeOnlyRecordEarnsNothing() {
        // Registro solo con cierre y sin entrada: no se sabe cuánto se
        // trabajó, no genera nada.
        val shifts = listOf(topeShift("2026-11-30", 0L, topeAt(2026, Calendar.NOVEMBER, 30, 16, 0)))
        assertEquals(0L, topeEarned(shifts))
    }

    @Test
    fun alreadyTakenReducesAvailable() {
        // (e) Con $10.42 ganados y $5.00 ya tomados, quedan $5.21 -
        // $5.00 = $0.21. Si ya tomó la mitad o más, disponible 0, nunca
        // negativo. Con un día ganado ($416.67) y $150.00 ya tomados,
        // quedan $208.33 - $150.00 = $58.33.
        assertEquals(21L, OwnerPayrollStore.loanConsumptionAvailableCents(1042L, 500L, 0L))
        assertEquals(0L, OwnerPayrollStore.loanConsumptionAvailableCents(1042L, 521L, 0L))
        assertEquals(5833L, OwnerPayrollStore.loanConsumptionAvailableCents(41667L, 10000L, 5000L))
    }

    @Test
    fun doubleShiftSameDayCappedAtOneDay() {
        // Doble turno el mismo lunes (4 h + 6 h = 10 h): el día vale
        // $416.67, las horas de más no suman otro día.
        val shifts = listOf(
            topeShift("2026-11-30", topeAt(2026, Calendar.NOVEMBER, 30, 8, 0), topeAt(2026, Calendar.NOVEMBER, 30, 12, 0)),
            topeShift("2026-11-30", topeAt(2026, Calendar.NOVEMBER, 30, 13, 0), topeAt(2026, Calendar.NOVEMBER, 30, 19, 0))
        )
        assertEquals(41667L, topeEarned(shifts))
    }

    @Test
    fun otherEmployeeRecordsDoNotCount() {
        // El registro de otro trabajador no genera nada para este.
        val shifts = listOf(topeShift("2026-11-30", topeAt(2026, Calendar.NOVEMBER, 30, 8, 0), topeAt(2026, Calendar.NOVEMBER, 30, 16, 0), id = "emp2"))
        assertEquals(0L, topeEarned(shifts))
    }

    @Test
    fun recordBeforePeriodDoesNotCount() {
        // Un turno del periodo anterior (sábado 21/11) no genera nada
        // en este periodo.
        val shifts = listOf(topeShift("2026-11-21", topeAt(2026, Calendar.NOVEMBER, 21, 8, 0), topeAt(2026, Calendar.NOVEMBER, 21, 16, 0)))
        assertEquals(0L, topeEarned(shifts))
    }

    @Test
    fun earnedNeverExceedsWeeklySalary() {
        // 6 días con registro en el periodo más el día en curso sumarían
        // $2,604.19, pero lo devengado nunca pasa del sueldo semanal:
        // $2,500.00.
        val days = listOf(28 to Calendar.NOVEMBER, 29 to Calendar.NOVEMBER, 30 to Calendar.NOVEMBER, 1 to Calendar.DECEMBER, 2 to Calendar.DECEMBER, 3 to Calendar.DECEMBER)
        val shifts = days.map { (day, month) ->
            topeShift("2026-${if (month == Calendar.NOVEMBER) "11" else "12"}-${"%02d".format(day)}", topeAt(2026, month, day, 8, 0), topeAt(2026, month, day, 16, 0))
        } + topeShift("2026-12-04", topeAt(2026, Calendar.DECEMBER, 4, 8, 0), 0L)
        assertEquals(250000L, topeEarned(shifts))
    }

    @Test
    fun zeroInputsEarnNothing() {
        assertEquals(0L, OwnerPayrollStore.earnedSoFarCents(0L, topeWorkDays, topeDailyHours, topeProfileId, emptyList(), topePeriodStart, topeToday))
        assertEquals(0L, OwnerPayrollStore.earnedSoFarCents(topeWeeklySalaryCents, 0, topeDailyHours, topeProfileId, emptyList(), topePeriodStart, topeToday))
        assertEquals(0L, OwnerPayrollStore.earnedSoFarCents(topeWeeklySalaryCents, topeWorkDays, 0, topeProfileId, emptyList(), topePeriodStart, topeToday))
        assertEquals(0L, OwnerPayrollStore.earnedSoFarCents(topeWeeklySalaryCents, topeWorkDays, topeDailyHours, "", emptyList(), topePeriodStart, topeToday))
    }

}
