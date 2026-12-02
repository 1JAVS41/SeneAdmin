package com.sene.admin

import org.junit.Assert.assertEquals
import org.junit.Test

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

}
