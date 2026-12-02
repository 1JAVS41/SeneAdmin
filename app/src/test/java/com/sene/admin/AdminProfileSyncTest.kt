package com.sene.admin

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pruebas del camino inverso SeneAdmin -> SENE VENTAS (cambio 6, 2026-12-01).
 * Todo es Kotlin puro: el paquete se construye igual que el de VENTAS.
 */
class AdminProfileSyncTest {

    @Test
    fun testPayDayToNumber() {
        assertEquals(1, AdminProfileSync.payDayToNumber("domingo"))
        assertEquals(2, AdminProfileSync.payDayToNumber("lunes"))
        assertEquals(3, AdminProfileSync.payDayToNumber("martes"))
        assertEquals(4, AdminProfileSync.payDayToNumber("miércoles"))
        assertEquals(4, AdminProfileSync.payDayToNumber("miercoles"))
        assertEquals(5, AdminProfileSync.payDayToNumber("jueves"))
        assertEquals(6, AdminProfileSync.payDayToNumber("viernes"))
        assertEquals(7, AdminProfileSync.payDayToNumber("sábado"))
        assertEquals(7, AdminProfileSync.payDayToNumber("7"))
        assertEquals(0, AdminProfileSync.payDayToNumber(""))
        assertEquals(0, AdminProfileSync.payDayToNumber("otro"))
    }

    @Test
    fun testWorkDaysToNumbers() {
        assertEquals(setOf(2, 3, 4, 5, 6), AdminProfileSync.workDaysToNumbers("lunes,martes,miércoles,jueves,viernes"))
        assertEquals(setOf(1, 7), AdminProfileSync.workDaysToNumbers("sábado,domingo"))
        assertEquals(emptySet<Int>(), AdminProfileSync.workDaysToNumbers(""))
        assertEquals(setOf(2), AdminProfileSync.workDaysToNumbers("lunes,lunes"))
    }

    @Test
    fun testMoneyCentsToPesos() {
        assertEquals("2500.00", AdminProfileSync.moneyCentsToPesos(250000))
        assertEquals("0.00", AdminProfileSync.moneyCentsToPesos(0))
        assertEquals("208.33", AdminProfileSync.moneyCentsToPesos(20833))
        assertEquals("100.05", AdminProfileSync.moneyCentsToPesos(10005))
    }

    @Test
    fun testParseCreatedAtMillis() {
        // Solo se comprueba que parsea y que la fecha con hora es mayor que la fecha sola.
        val withTime = AdminProfileSync.parseCreatedAtMillis("2026-12-01 10:23:45")
        val dayOnly = AdminProfileSync.parseCreatedAtMillis("2026-12-01")
        assertTrue(withTime != null && dayOnly != null)
        assertTrue(withTime!! > dayOnly!!)
        assertEquals(null, AdminProfileSync.parseCreatedAtMillis(""))
        assertEquals(null, AdminProfileSync.parseCreatedAtMillis("No disponible"))
        assertEquals(null, AdminProfileSync.parseCreatedAtMillis("01/12/2026"))
    }

    @Test
    fun testReversePackageFormat() {
        val ts = 1796000000000L
        val line = AdminProfileSync.profileEventLine(
            eventId = "E1796000000000-001", tsMillis = ts,
            employeeId = "15", name = "Mónica Morales", phone = "3325142147",
            salaryCents = 250000, payDayName = "sábado", dailyHours = 9,
            workDaysRaw = "lunes,martes,miércoles,jueves,viernes",
            createdAtRaw = "2026-12-01", position = "Vendedora",
            entryHour = "08:00", exitHour = "17:00", toleranceMin = 5
        )
        // El PIN no aparece en ningún campo.
        assertFalse(line.contains("1234"))
        assertTrue(line.startsWith("[EC] ID=E1796000000000-001|T=TR|TS=1796000000000"))
        assertTrue(line.contains("|EMP=15|"))
        assertTrue(line.contains("|NOM=Mónica Morales|"))
        assertTrue(line.contains("|SUE=2500.00|"))
        assertTrue(line.contains("|DIA=7|"))
        assertTrue(line.contains("|HOR=9|"))
        assertTrue(line.contains("|DLAB=2,3,4,5,6|"))
        assertTrue(line.contains("|HE=08:00|"))
        assertTrue(line.contains("|HX=17:00|"))
        assertTrue(line.contains("|TOL=5"))
        val pkg = AdminProfileSync.buildPackage(listOf(line), 12L, "inst-abc-123")
        assertTrue(pkg != null)
        assertTrue(pkg!!.startsWith("[SYNC]\nV=1\nFROM=SENEADMIN\nTO=VENTAS\nINST=inst-abc-123\nBATCH=000012\nN=1\n"))
        assertTrue(pkg.endsWith("\n[/SYNC]"))
        assertEquals(null, AdminProfileSync.buildPackage(emptyList(), 1L, "inst-abc-123"))
    }

    @Test
    fun testReversePackageOmitsUnknownFields() {
        // Sin fecha de creación, sin días, sin horario: no se inventa nada.
        val line = AdminProfileSync.profileEventLine(
            eventId = "E1796000000000-002", tsMillis = 1796000000000L,
            employeeId = "15", name = "Mónica", phone = "",
            salaryCents = 200000, payDayName = "", dailyHours = 0,
            workDaysRaw = "", createdAtRaw = "", position = "",
            entryHour = null, exitHour = null, toleranceMin = null
        )
        assertFalse(line.contains("DIA="))
        assertFalse(line.contains("HOR="))
        assertFalse(line.contains("DLAB="))
        assertFalse(line.contains("FCH="))
        assertFalse(line.contains("HE="))
        assertFalse(line.contains("HX="))
        assertFalse(line.contains("TOL="))
        assertTrue(line.contains("|SUE=2000.00"))
    }

    @Test
    fun testNewEventId() {
        assertEquals("E1796000000000-001", AdminProfileSync.newEventId(1796000000000L, 1L))
        assertEquals("E1796000000000-007", AdminProfileSync.newEventId(1796000000000L, 1007L))
    }
}
