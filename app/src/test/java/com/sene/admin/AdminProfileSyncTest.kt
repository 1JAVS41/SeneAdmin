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
    fun testVentasPinSaltAndHash() {
        // PIN válido: sal de 32 hex y hash de 64 hex.
        val pair = AdminProfileSync.ventasPinSaltAndHash("1234")
        assertTrue(pair != null)
        val (salt, hash) = pair!!
        assertEquals(32, salt.length)
        assertEquals(64, hash.length)
        assertTrue(salt.all { it.isDigit() || it in 'a'..'f' })
        assertTrue(hash.all { it.isDigit() || it in 'a'..'f' })
        // El hash se reproduce con PBKDF2-HmacSHA256 (120000, 256 bits) y la misma sal:
        // es el formato que VENTAS verifica.
        val spec = javax.crypto.spec.PBEKeySpec("1234".toCharArray(), salt.chunked(2).map { it.toInt(16).toByte() }.toByteArray(), 120000, 256)
        val recomputed = javax.crypto.SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded
        val recomputedHex = recomputed.joinToString("") { "%02x".format(it.toInt() and 0xFF) }
        assertEquals(hash, recomputedHex)
        // Cada llamada genera una sal distinta (el PIN en claro nunca se guarda).
        val pair2 = AdminProfileSync.ventasPinSaltAndHash("1234")
        assertTrue(pair2 != null && pair2!!.first != salt)
        // PIN inválido: null.
        assertEquals(null, AdminProfileSync.ventasPinSaltAndHash(""))
        assertEquals(null, AdminProfileSync.ventasPinSaltAndHash("123"))
        assertEquals(null, AdminProfileSync.ventasPinSaltAndHash("123456789"))
        assertEquals(null, AdminProfileSync.ventasPinSaltAndHash("12a4"))
        // Otro PIN válido de 8 dígitos.
        assertTrue(AdminProfileSync.ventasPinSaltAndHash("87654321") != null)
    }

    @Test
    fun testProfileEventLineWithPin() {
        val pair = AdminProfileSync.ventasPinSaltAndHash("5678")!!
        val base = mapOf(
            "eventId" to "E1796000000000-003", "employeeId" to "15",
            "name" to "Mónica", "phone" to "", "position" to ""
        )
        val withPin = AdminProfileSync.profileEventLine(
            eventId = base["eventId"]!!, tsMillis = 1796000000000L,
            employeeId = base["employeeId"]!!, name = base["name"]!!, phone = base["phone"]!!,
            salaryCents = 200000, payDayName = "", dailyHours = 0,
            workDaysRaw = "", createdAtRaw = "", position = base["position"]!!,
            entryHour = null, exitHour = null, toleranceMin = null,
            pinSalt = pair.first, pinHash = pair.second
        )
        // El par viaja; el PIN en claro, no.
        assertTrue(withPin.contains("|PSL=" + pair.first))
        assertTrue(withPin.contains("|PPH=" + pair.second))
        assertFalse(withPin.contains("5678"))
        // Sin par: no hay PSL/PPH y VENTAS conserva su PIN.
        val withoutPin = AdminProfileSync.profileEventLine(
            eventId = base["eventId"]!!, tsMillis = 1796000000000L,
            employeeId = base["employeeId"]!!, name = base["name"]!!, phone = base["phone"]!!,
            salaryCents = 200000, payDayName = "", dailyHours = 0,
            workDaysRaw = "", createdAtRaw = "", position = base["position"]!!,
            entryHour = null, exitHour = null, toleranceMin = null
        )
        assertFalse(withoutPin.contains("PSL="))
        assertFalse(withoutPin.contains("PPH="))
        // Solo uno de los dos: no se manda ninguno (par incompleto).
        val halfPin = AdminProfileSync.profileEventLine(
            eventId = base["eventId"]!!, tsMillis = 1796000000000L,
            employeeId = base["employeeId"]!!, name = base["name"]!!, phone = base["phone"]!!,
            salaryCents = 200000, payDayName = "", dailyHours = 0,
            workDaysRaw = "", createdAtRaw = "", position = base["position"]!!,
            entryHour = null, exitHour = null, toleranceMin = null,
            pinSalt = pair.first, pinHash = null
        )
        assertFalse(halfPin.contains("PSL="))
        assertFalse(halfPin.contains("PPH="))
    }

    @Test
    fun testMergeDaysToPeriods() {
        // Días seguidos se juntan; un hueco parte el periodo.
        assertEquals(
            listOf("2026-12-20" to "2026-12-22", "2026-12-24" to "2026-12-24"),
            AdminProfileSync.mergeDaysToPeriods(listOf("2026-12-20", "2026-12-21", "2026-12-22", "2026-12-24"))
        )
        // Desordenados y con fecha mala: se ordenan y la mala se ignora.
        assertEquals(
            listOf("2026-12-20" to "2026-12-21"),
            AdminProfileSync.mergeDaysToPeriods(listOf("2026-12-21", "basura", "2026-12-20"))
        )
        assertEquals(emptyList<Pair<String, String>>(), AdminProfileSync.mergeDaysToPeriods(emptyList()))
        assertEquals(
            listOf("2026-12-31" to "2027-01-01"),
            AdminProfileSync.mergeDaysToPeriods(listOf("2026-12-31", "2027-01-01"))
        )
        // Año bisiesto: 28 y 29 de febrero son seguidos.
        assertEquals(
            listOf("2024-02-28" to "2024-02-29"),
            AdminProfileSync.mergeDaysToPeriods(listOf("2024-02-28", "2024-02-29"))
        )
    }

    @Test
    fun testTimeOffFields() {
        // Vacaciones y permisos se separan; lo pasado no se manda.
        val days = mapOf(
            "2026-11-20" to "VACACIONES", // periodo pasado: no viaja
            "2026-11-21" to "VACACIONES",
            "2026-12-20" to "VACACIONES",
            "2026-12-21" to "VACACIONES",
            "2026-12-24" to "PERMISO"
        )
        val (vac, per) = AdminProfileSync.timeOffFields(days, "2026-12-01")
        assertEquals("2026-12-20/2026-12-21", vac)
        assertEquals("2026-12-24/2026-12-24", per)
        // Sin nada: "-" en los dos (la lista vacía sí viaja, para borrar).
        assertEquals("-" to "-", AdminProfileSync.timeOffFields(emptyMap(), "2026-12-01"))
        // Un periodo que sigue vigente (empezó antes, termina después) sí viaja.
        val ongoing = mapOf("2026-11-30" to "VACACIONES", "2026-12-01" to "VACACIONES", "2026-12-02" to "VACACIONES")
        assertEquals("2026-11-30/2026-12-02" to "-", AdminProfileSync.timeOffFields(ongoing, "2026-12-01"))
    }

    @Test
    fun testTimeOffPaidFields() {
        // Orden del dueño 2026-12-06: solo los días marcados con goce
        // van en VAG/PEG; lo pasado no se manda. Días viejos sin el
        // dato (DayRecord por defecto): vacaciones con goce, permisos
        // sin goce.
        val days = mapOf(
            "2026-11-20" to AttendanceCore.DayRecord("15", "2026-11-20", emptyList(), "VACACIONES", exceptionPaid = true),
            "2026-12-20" to AttendanceCore.DayRecord("15", "2026-12-20", emptyList(), "VACACIONES", exceptionPaid = true),
            "2026-12-21" to AttendanceCore.DayRecord("15", "2026-12-21", emptyList(), "VACACIONES", exceptionPaid = false),
            "2026-12-24" to AttendanceCore.DayRecord("15", "2026-12-24", emptyList(), "PERMISO", exceptionPaid = true),
            "2026-12-25" to AttendanceCore.DayRecord("15", "2026-12-25", emptyList(), "PERMISO", exceptionPaid = false)
        )
        val (vacPaid, perPaid) = AdminProfileSync.timeOffPaidFields(days, "2026-12-01")
        assertEquals("2026-12-20/2026-12-20", vacPaid)
        assertEquals("2026-12-24/2026-12-24", perPaid)
        // Sin nada con goce: "-" en los dos.
        assertEquals("-" to "-", AdminProfileSync.timeOffPaidFields(emptyMap(), "2026-12-01"))
    }

    @Test
    fun testProfileEventLineWithTimeOff() {
        val line = AdminProfileSync.profileEventLine(
            eventId = "E1796000000000-004", tsMillis = 1796000000000L,
            employeeId = "15", name = "Mónica", phone = "",
            salaryCents = 200000, payDayName = "sábado", dailyHours = 9,
            workDaysRaw = "lunes,martes,miércoles,jueves,viernes",
            createdAtRaw = "2026-12-01", position = "Vendedora",
            entryHour = null, exitHour = null, toleranceMin = null,
            vacationPeriods = "2026-12-20/2026-12-27", permissionPeriods = "2026-12-24/2026-12-24"
        )
        assertTrue(line.contains("|VAC=2026-12-20/2026-12-27"))
        assertTrue(line.contains("|PER=2026-12-24/2026-12-24"))
        // Lista vacía ("-") también viaja: así VENTAS borra lo aprobado.
        val empty = AdminProfileSync.profileEventLine(
            eventId = "E1796000000000-005", tsMillis = 1796000000000L,
            employeeId = "15", name = "Mónica", phone = "",
            salaryCents = 200000, payDayName = "", dailyHours = 0,
            workDaysRaw = "", createdAtRaw = "", position = "",
            entryHour = null, exitHour = null, toleranceMin = null,
            vacationPeriods = "-", permissionPeriods = "-"
        )
        assertTrue(empty.contains("|VAC=-"))
        assertTrue(empty.contains("|PER=-"))
        // Sin periodos (null): no hay VAC/PER y VENTAS conserva su lista.
        val without = AdminProfileSync.profileEventLine(
            eventId = "E1796000000000-006", tsMillis = 1796000000000L,
            employeeId = "15", name = "Mónica", phone = "",
            salaryCents = 200000, payDayName = "", dailyHours = 0,
            workDaysRaw = "", createdAtRaw = "", position = "",
            entryHour = null, exitHour = null, toleranceMin = null
        )
        assertFalse(without.contains("VAC="))
        assertFalse(without.contains("PER="))
    }

    @Test
    fun testTimeOffEventLine() {
        // El TR de vacaciones/permisos solo lleva EMP + VAC/PER.
        val line = AdminProfileSync.timeOffEventLine(
            eventId = "E1796000000000-007", tsMillis = 1796000000000L,
            employeeId = "15", vacationPeriods = "2026-12-20/2026-12-27",
            permissionPeriods = "-"
        )
        assertTrue(line.startsWith("[EC] ID=E1796000000000-007|T=TR|TS=1796000000000|EMP=15"))
        assertTrue(line.contains("|VAC=2026-12-20/2026-12-27"))
        assertTrue(line.contains("|PER=-"))
        assertFalse(line.contains("NOM="))
        assertFalse(line.contains("SUE="))
        assertFalse(line.contains("PSL="))
    }

    @Test
    fun testWorkerDeleteEventLine() {
        // BT (2026-12-02): la baja de un trabajador solo lleva EMP, el id
        // del trabajador, y viaja en la misma bandeja que el TR inverso.
        val line = AdminProfileSync.workerDeleteEventLine(
            eventId = "E1796000000000-008", tsMillis = 1796000000000L,
            employeeId = "15"
        )
        assertEquals(
            "[EC] ID=E1796000000000-008|T=BT|TS=1796000000000|EMP=15",
            line
        )
        val pkg = AdminProfileSync.buildPackage(listOf(line), 13L, "inst-abc-123")
        assertTrue(pkg != null)
        assertTrue(pkg!!.startsWith("[SYNC]\nV=1\nFROM=SENEADMIN\nTO=VENTAS\nINST=inst-abc-123\nBATCH=000013\nN=1\n"))
        assertTrue(pkg.endsWith("\n[/SYNC]"))
    }

    @Test
    fun testConsumptionDecisionApprovedLine() {
        // Decisión de consumo (orden del dueño 2026-12-02 11:09 CST):
        // mismo tipo CO de la solicitud, con R=S. Sin tipo nuevo y sin
        // cambio en el servidor (CO ya está en SYNC_EVENT_TYPES).
        val line = AdminProfileSync.consumptionDecisionEventLine(
            eventId = "E1796250000000-001", tsMillis = 1796250000000L,
            employeeId = "15", docId = "550e8400-e29b",
            approved = true
        )
        assertEquals(
            "[EC] ID=E1796250000000-001|T=CO|TS=1796250000000|D=550e8400-e29b|EMP=15|R=S",
            line
        )
    }

    @Test
    fun testConsumptionDecisionRejectedLineCarriesReason() {
        val line = AdminProfileSync.consumptionDecisionEventLine(
            eventId = "E1796250000000-002", tsMillis = 1796250000000L,
            employeeId = "15", docId = "550e8400-e29b",
            approved = false, reason = "No cabe en el tope"
        )
        assertEquals(
            "[EC] ID=E1796250000000-002|T=CO|TS=1796250000000|D=550e8400-e29b|EMP=15|R=N|M=No cabe en el tope",
            line
        )
    }

    @Test
    fun testConsumptionDecisionLineParsesAsCoEvent() {
        // La línea debe poder leerse con el mismo parser del protocolo,
        // como evento CO con R/D/EMP y sin P/Q/IMP (VENTAS ya conoce el
        // consumo por D).
        val line = AdminProfileSync.consumptionDecisionEventLine(
            eventId = "E1796250000000-001", tsMillis = 1796250000000L,
            employeeId = "15", docId = "550e8400-e29b",
            approved = true
        )
        val event = SeneSyncProtocol.parseEventLine(line)
        assertTrue(event != null)
        assertEquals("CO", event!!.type)
        assertEquals("S", event.field("R"))
        assertEquals("550e8400-e29b", event.field("D"))
        assertEquals("15", event.field("EMP"))
        assertFalse(line.contains("LDEC"))
        assertFalse(line.contains("IMP="))
        assertFalse(line.contains("|P="))
        assertFalse(line.contains("|Q="))
    }

    @Test
    fun testNewEventId() {
        assertEquals("E1796000000000-001", AdminProfileSync.newEventId(1796000000000L, 1L))
        assertEquals("E1796000000000-007", AdminProfileSync.newEventId(1796000000000L, 1007L))
    }

    @Test
    fun testLoanDecisionApprovedLine() {
        // Decisión de préstamo (orden del dueño 2026-12-02 00:37 CST):
        // mismo tipo PR de la solicitud, con R=S. Formato exacto del
        // diccionario (ventas/docs/DICCIONARIO-SYNC-v1.md, § PR decisión).
        val line = AdminProfileSync.loanDecisionEventLine(
            eventId = "E1796250000000-001", tsMillis = 1796250000000L,
            employeeId = "15", docId = "550e8400-e29b",
            approved = true
        )
        assertEquals(
            "[EC] ID=E1796250000000-001|T=PR|TS=1796250000000|D=550e8400-e29b|EMP=15|R=S",
            line
        )
    }

    @Test
    fun testLoanDecisionRejectedLineCarriesReason() {
        val line = AdminProfileSync.loanDecisionEventLine(
            eventId = "E1796250000000-002", tsMillis = 1796250000000L,
            employeeId = "15", docId = "550e8400-e29b",
            approved = false, reason = "No cabe en el tope"
        )
        assertEquals(
            "[EC] ID=E1796250000000-002|T=PR|TS=1796250000000|D=550e8400-e29b|EMP=15|R=N|M=No cabe en el tope",
            line
        )
    }

    @Test
    fun testLoanDecisionLineParsesAsPrEvent() {
        // La línea debe poder leerse con el mismo parser del protocolo.
        val line = AdminProfileSync.loanDecisionEventLine(
            eventId = "E1796250000000-001", tsMillis = 1796250000000L,
            employeeId = "15", docId = "550e8400-e29b",
            approved = true
        )
        val event = SeneSyncProtocol.parseEventLine(line)
        assertTrue(event != null)
        assertEquals("PR", event!!.type)
        assertEquals("S", event.field("R"))
        assertEquals("550e8400-e29b", event.field("D"))
        assertEquals("15", event.field("EMP"))
        assertFalse(line.contains("LDEC"))
        assertFalse(line.contains("IMP="))
    }
}
