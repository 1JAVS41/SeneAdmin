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

    // Neto al pagar alineado con VENTAS (2026-12-01): devengado por minutos
    // realmente trabajados menos los descuentos, en orden faltas → cierre
    // anticipado → préstamo → consumo, con el tope del 50% del devengado.
    // Fixture común (Mónica): sueldo $2,500.00 (250000 centavos), 6 días
    // (lunes a sábado), 8 h/día, día de pago viernes. Semana sábado 28/11
    // a viernes 04/12/2026. Perfil sin fecha de creación ni primer turno
    // guardados: el inicio pagable es el inicio de la semana (28/11) y la
    // primera evidencia es el lunes 30/11.

    @Test
    fun twoFullDaysRoundPerDay() {
        // Redondeo por día: 2 días completos son $833.34 (41667 x 2), no
        // $833.33 como daba el devengado viejo (redondeo sobre el total).
        val shifts = listOf(
            topeShift("2026-11-30", topeAt(2026, Calendar.NOVEMBER, 30, 8, 0), topeAt(2026, Calendar.NOVEMBER, 30, 16, 0)),
            topeShift("2026-12-01", topeAt(2026, Calendar.DECEMBER, 1, 8, 0), topeAt(2026, Calendar.DECEMBER, 1, 16, 0))
        )
        assertEquals(83334L, topeEarned(shifts, topeAt(2026, Calendar.DECEMBER, 2, 10, 0)))
    }

    @Test
    fun splitShiftFourPlusFourEarnsFullDayAndNoEarlyExit() {
        // Turno partido 4 h + 4 h el mismo lunes: el día suma 8 h, vale el
        // día completo ($416.67) y el faltante por cierre anticipado es 0.
        val shifts = listOf(
            topeShift("2026-11-30", topeAt(2026, Calendar.NOVEMBER, 30, 8, 0), topeAt(2026, Calendar.NOVEMBER, 30, 12, 0)),
            topeShift("2026-11-30", topeAt(2026, Calendar.NOVEMBER, 30, 13, 0), topeAt(2026, Calendar.NOVEMBER, 30, 17, 0))
        )
        assertEquals(41667L, topeEarned(shifts))
        assertEquals(0L, OwnerPayrollStore.earlyExitMissingMinutes(8, shifts))
        assertEquals(0L, OwnerPayrollStore.earlyExitDayDeductionCents(topeWeeklySalaryCents, topeWorkDays, topeDailyHours, 0L))
    }

    @Test
    fun earlyExitMissingMinutesPerDay() {
        // Día cerrado corto (6 de 8 h): faltan 120 minutos -> $104.17.
        val short = listOf(topeShift("2026-11-30", topeAt(2026, Calendar.NOVEMBER, 30, 8, 0), topeAt(2026, Calendar.NOVEMBER, 30, 14, 0)))
        assertEquals(120L, OwnerPayrollStore.earlyExitMissingMinutes(8, short))
        assertEquals(10417L, OwnerPayrollStore.earlyExitDayDeductionCents(topeWeeklySalaryCents, topeWorkDays, topeDailyHours, 120L))
        // Día con un turno abierto no descuenta nada, aunque el turno
        // cerrado del mismo día sea corto: sus minutos ya cuentan como
        // parcial del día en el devengado.
        val openDay = listOf(
            topeShift("2026-11-30", topeAt(2026, Calendar.NOVEMBER, 30, 8, 0), topeAt(2026, Calendar.NOVEMBER, 30, 12, 0)),
            topeShift("2026-11-30", topeAt(2026, Calendar.NOVEMBER, 30, 13, 0), 0L)
        )
        assertEquals(0L, OwnerPayrollStore.earlyExitMissingMinutes(8, openDay))
        // Día completo no descuenta; día con solo un huérfano tampoco.
        val full = listOf(topeShift("2026-11-30", topeAt(2026, Calendar.NOVEMBER, 30, 8, 0), topeAt(2026, Calendar.NOVEMBER, 30, 16, 0)))
        assertEquals(0L, OwnerPayrollStore.earlyExitMissingMinutes(8, full))
        val orphan = listOf(topeShift("2026-11-30", 0L, topeAt(2026, Calendar.NOVEMBER, 30, 0, 12)))
        assertEquals(0L, OwnerPayrollStore.earlyExitMissingMinutes(8, orphan))
    }

    @Test
    fun earlyExitSubMinuteTruncates() {
        // 7 h 59 min 30 s trabajadas: faltan 30 segundos, menos de 1
        // minuto -> no descuenta nada (truncar, no redondear hacia arriba).
        val almost = listOf(OwnerPayrollStore.WorkedShift(topeProfileId, "2026-11-30",
            topeAt(2026, Calendar.NOVEMBER, 30, 8, 0),
            topeAt(2026, Calendar.NOVEMBER, 30, 15, 59) + 30000L))
        assertEquals(0L, OwnerPayrollStore.earlyExitMissingMinutes(8, almost))
        // 7 h 59 min exactos: falta 1 minuto -> $0.87 (un minuto a tarifa).
        val oneMinute = listOf(topeShift("2026-11-30", topeAt(2026, Calendar.NOVEMBER, 30, 8, 0), topeAt(2026, Calendar.NOVEMBER, 30, 15, 59)))
        assertEquals(1L, OwnerPayrollStore.earlyExitMissingMinutes(8, oneMinute))
        assertEquals(87L, OwnerPayrollStore.earlyExitDayDeductionCents(topeWeeklySalaryCents, topeWorkDays, topeDailyHours, 1L))
    }

    @Test
    fun absenceDeductionRoundsPerDay() {
        // Redondeo por día: cada falta vale $416.67 (tarifa diaria
        // redondeada); 2 faltas son $833.34, no $833.33.
        assertEquals(41667L, OwnerPayrollStore.absenceDeductionCents(topeWeeklySalaryCents, topeWorkDays, 1))
        assertEquals(83334L, OwnerPayrollStore.absenceDeductionCents(topeWeeklySalaryCents, topeWorkDays, 2))
        assertEquals(125001L, OwnerPayrollStore.absenceDeductionCents(topeWeeklySalaryCents, topeWorkDays, 3))
        assertEquals(250000L, OwnerPayrollStore.absenceDeductionCents(topeWeeklySalaryCents, topeWorkDays, 6))
        assertEquals(0L, OwnerPayrollStore.absenceDeductionCents(topeWeeklySalaryCents, topeWorkDays, 0))
    }

    @Test
    fun payrollNetKeepsDiscountOrderAndFiftyPercentCap() {
        // Orden faltas → cierre → préstamo → consumo, con el tope del 50%
        // del devengado: con $1,000.00 devengados y $400.00 de faltas,
        // $200.00 de cierre, $300.00 de préstamo y $100.00 de consumo, el
        // tope ($500.00) se come las faltas ($400.00) y $100.00 del cierre;
        // préstamo y consumo quedan en $0 y el neto es $500.00.
        val net = OwnerPayrollStore.payrollNetCents(100000L, 40000L, 20000L, 30000L, 10000L)
        assertEquals(40000L, net.absenceCents)
        assertEquals(10000L, net.earlyExitCents)
        assertEquals(0L, net.loanCents)
        assertEquals(0L, net.consumptionCents)
        assertEquals(50000L, net.netCents)
    }

    @Test
    fun payrollNetCaseA() {
        // CASO A: semana 28/11–04/12, solo el lunes 30/11 completo (8 h),
        // nómina el viernes 04/12. Devengado $416.67 (el lunes); faltas
        // mar–jue (3 días x $416.67 = $1,250.01) recortadas al tope del 50%
        // ($208.33). Neto $208.34, igual que VENTAS. Antes SeneAdmin daba
        // $1,041.67 (devengado $2,083.33 por 5 días transcurridos).
        val shifts = listOf(topeShift("2026-11-30", topeAt(2026, Calendar.NOVEMBER, 30, 8, 0), topeAt(2026, Calendar.NOVEMBER, 30, 16, 0)))
        val earned = topeEarned(shifts, topeAt(2026, Calendar.DECEMBER, 4, 10, 0))
        assertEquals(41667L, earned)
        val absences = OwnerPayrollStore.absenceDeductionCents(topeWeeklySalaryCents, topeWorkDays, 3)
        assertEquals(125001L, absences)
        val net = OwnerPayrollStore.payrollNetCents(earned, absences, 0L, 0L, 0L)
        assertEquals(20833L, net.absenceCents)
        assertEquals(20834L, net.netCents)
    }

    @Test
    fun payrollNetCaseB() {
        // CASO B: Mónica 01/12 con el préstamo de $500.00 pendiente y sin
        // faltas. Nómina generada el martes 01/12 a las 19:21 (cuando el
        // dueño mandó la captura de VENTAS): lunes 30/11 completo ($416.67)
        // + martes 01/12 con el turno abierto desde las 18:41, 40 minutos
        // hasta las 19:21 ($34.72) = devengado $451.39. Tope del 50%:
        // $225.69; el préstamo queda en $225.69 y el neto es $225.70, con
        // $274.31 de resto para la siguiente semana. Antes SeneAdmin daba
        // neto $416.67 con $83.34 de resto (devengado $833.33 por 2 días
        // transcurridos) y VENTAS mostraba $2,000.00 (sueldo completo menos
        // el préstamo entero, sin tope).
        val shifts = listOf(
            topeShift("2026-11-30", topeAt(2026, Calendar.NOVEMBER, 30, 8, 0), topeAt(2026, Calendar.NOVEMBER, 30, 16, 0)),
            topeShift("2026-12-01", topeAt(2026, Calendar.DECEMBER, 1, 18, 41), 0L)
        )
        val earned = topeEarned(shifts, topeAt(2026, Calendar.DECEMBER, 1, 19, 21))
        assertEquals(45139L, earned)
        val net = OwnerPayrollStore.payrollNetCents(earned, 0L, 0L, 50000L, 0L)
        assertEquals(22569L, net.loanCents)
        assertEquals(22570L, net.netCents)
        // Resto del préstamo que no cupo en el tope: pasa a la siguiente
        // semana (carryOverCapRemainder), no se pierde.
        assertEquals(27431L, 50000L - net.loanCents)
    }

}
