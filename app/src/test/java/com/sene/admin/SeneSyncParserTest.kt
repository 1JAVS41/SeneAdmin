package com.sene.admin

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pruebas del parser [EC] / [SYNC] (diccionario v1 §3–§4).
 * Kotlin puro: no necesita teléfono ni servidor.
 */
class SeneSyncParserTest {

    private val packageText = """
        [SYNC]
        V=1
        FROM=VENTAS
        TO=SENEADMIN
        INST=976e2d2b-1a9e-4a1b-99c9-f63eed15dbed
        BATCH=000125
        N=3
        [EC] ID=E1732958400000-001|T=V|TS=1732958400000|D=SENE-TICKET:550e8400|P=12:2,18:1|TOT=350.00|EMP=15|TUR=08
        [EC] ID=E1732958400000-002|T=IE|TS=1732958400000|P=12|Q=20|EMP=15
        [EC] ID=E1732958400000-003|T=PD|TS=1732958400000|P=18|Q=2|M=roto por golpe|D=SENE-TICKET:550e8400|EMP=15
        [/SYNC]
    """.trimIndent()

    @Test
    fun parseValidPackage() {
        val result = SeneSyncProtocol.parsePackage(packageText)
        assertNull(result.error)
        val pkg = result.pkg ?: throw AssertionError("pkg es null")
        assertEquals("000125", pkg!!.batch)
        assertEquals("976e2d2b-1a9e-4a1b-99c9-f63eed15dbed", pkg.installationId)
        assertEquals(3, pkg.events.size)
        val sale = pkg.events[0]
        assertEquals("E1732958400000-001", sale.id)
        assertEquals("V", sale.type)
        assertEquals(1732958400000L, sale.tsMillis)
        assertEquals("SENE-TICKET:550e8400", sale.field("D"))
        assertEquals(listOf("12" to 2, "18" to 1), sale.products())
        assertEquals(35000L, sale.money("TOT"))
    }

    @Test
    fun parseEventWithEqualsInValue() {
        // Un `=` dentro del valor está permitido: se corta por el primer `=`.
        val event = SeneSyncProtocol.parseEventLine(
            "[EC] ID=E1|T=PR|TS=1732958400000|D=doc-1|EMP=15|IMP=500.00|M=motivo=a=b"
        )
        assertNotNull(event)
        assertEquals("motivo=a=b", event!!.field("M"))
        assertNull(SeneSyncProtocol.validate(event))
    }

    @Test
    fun parseBrokenLineIsUnparseableNotFatal() {
        // Línea rota (sin TS): no se interpreta, no tumba el paquete.
        val text = """
            [SYNC]
            V=1
            FROM=VENTAS
            TO=SENEADMIN
            BATCH=000126
            N=2
            [EC] ID=E1|T=V|D=X|P=12:1|TOT=10.00
            [EC] ID=E2|T=IE|TS=1732958400000|P=12|Q=5
            [/SYNC]
        """.trimIndent()
        val result = SeneSyncProtocol.parsePackage(text)
        assertNull(result.error)
        val pkg = result.pkg ?: throw AssertionError("pkg es null")
        assertEquals(1, pkg!!.events.size)
        assertEquals("E2", pkg.events[0].id)
        assertEquals(1, pkg.unparseableLines.size)
        assertTrue(result.warnings.isNotEmpty())
    }

    @Test
    fun parsePackageRejectsWrongVersion() {
        val result = SeneSyncProtocol.parsePackage(
            "[SYNC]\nV=2\nBATCH=000127\n[/SYNC]"
        )
        assertNull(result.pkg)
        assertNotNull(result.error)
    }

    @Test
    fun parsePackageRejectsMissingBatch() {
        val result = SeneSyncProtocol.parsePackage("[SYNC]\nV=1\n[/SYNC]")
        assertNull(result.pkg)
        assertNotNull(result.error)
    }

    @Test
    fun moneyParsing() {
        assertEquals(35000L, SeneSyncProtocol.moneyToCents("350.00"))
        assertEquals(3550L, SeneSyncProtocol.moneyToCents("35.50"))
        assertEquals(35000L, SeneSyncProtocol.moneyToCents("350"))
        assertEquals(5L, SeneSyncProtocol.moneyToCents("0.05"))
        assertNull(SeneSyncProtocol.moneyToCents("\$350"))
        assertNull(SeneSyncProtocol.moneyToCents("350,00"))
        assertNull(SeneSyncProtocol.moneyToCents("350.005"))
        assertNull(SeneSyncProtocol.moneyToCents("abc"))
        assertNull(SeneSyncProtocol.moneyToCents(""))
    }

    @Test
    fun productListParsing() {
        assertEquals(listOf("12" to 2, "18" to 1), SeneSyncProtocol.parseProductList("12:2,18:1"))
        assertNull(SeneSyncProtocol.parseProductList("12:0"))
        assertNull(SeneSyncProtocol.parseProductList("12"))
        assertNull(SeneSyncProtocol.parseProductList("12:x"))
        assertNull(SeneSyncProtocol.parseProductList(""))
        // F-06: cantidad negativa (corrección de venta: devuelve unidades).
        assertEquals(listOf("12" to -1), SeneSyncProtocol.parseProductList("12:-1"))
        assertEquals(listOf("12" to -1, "18" to 1), SeneSyncProtocol.parseProductList("12:-1,18:1"))
    }

    @Test
    fun validateSaleRequiresDocProductsAndTotal() {
        val base = "[EC] ID=E1|T=V|TS=1732958400000|D=T1|P=12:2|TOT=350.00"
        assertNull(SeneSyncProtocol.validate(SeneSyncProtocol.parseEventLine(base)!!))
        assertNotNull(
            SeneSyncProtocol.validate(
                SeneSyncProtocol.parseEventLine("[EC] ID=E1|T=V|TS=1732958400000|P=12:2|TOT=350.00")!!
            )
        )
        assertNotNull(
            SeneSyncProtocol.validate(
                SeneSyncProtocol.parseEventLine("[EC] ID=E1|T=V|TS=1732958400000|D=T1|P=12:2")!!
            )
        )
    }

    @Test
    fun validateCorrectionSaleAllowsNegativeTotal() {
        // F-06: devolución (TOT negativo), cambio (TOT = diferencia) y
        // cambio sin diferencia (TOT cero) son V válidas.
        val ret = SeneSyncProtocol.parseEventLine("[EC] ID=E1|T=V|TS=1732958400000|D=T1|P=12:-1|TOT=-100.00")!!
        assertNull(SeneSyncProtocol.validate(ret))
        val exch = SeneSyncProtocol.parseEventLine("[EC] ID=E1|T=V|TS=1732958400000|D=T1|P=12:-1,18:1|TOT=25.00")!!
        assertNull(SeneSyncProtocol.validate(exch))
        val zero = SeneSyncProtocol.parseEventLine("[EC] ID=E1|T=V|TS=1732958400000|D=T1|P=12:-1,18:1|TOT=0.00")!!
        assertNull(SeneSyncProtocol.validate(zero))
    }

    @Test
    fun validateUnknownTypeRejected() {
        val event = SeneSyncProtocol.parseEventLine("[EC] ID=E1|T=ZZ|TS=1732958400000")!!
        assertNotNull(SeneSyncProtocol.validate(event))
    }

    @Test
    fun validateInventoryInWithProviderPayment() {
        // F-29: el IE con PAG válido pasa; sin PAG también pasa.
        val withPayment = SeneSyncProtocol.parseEventLine(
            "[EC] ID=E1|T=IE|TS=1732958400000|P=12|Q=10|EMP=15|PAG=500.00"
        )!!
        assertNull(SeneSyncProtocol.validate(withPayment))
        assertEquals(50000L, withPayment.money("PAG"))
        val withoutPayment = SeneSyncProtocol.parseEventLine(
            "[EC] ID=E1|T=IE|TS=1732958400000|P=12|Q=10|EMP=15"
        )!!
        assertNull(SeneSyncProtocol.validate(withoutPayment))
    }

    @Test
    fun validateInventoryInRejectsBadProviderPayment() {
        // PAG negativo o con texto no es dinero válido: el evento va a ERROR.
        val negative = SeneSyncProtocol.parseEventLine(
            "[EC] ID=E1|T=IE|TS=1732958400000|P=12|Q=10|EMP=15|PAG=-5.00"
        )!!
        assertNotNull(SeneSyncProtocol.validate(negative))
        val text = SeneSyncProtocol.parseEventLine(
            "[EC] ID=E1|T=IE|TS=1732958400000|P=12|Q=10|EMP=15|PAG=abc"
        )!!
        assertNotNull(SeneSyncProtocol.validate(text))
    }

    @Test
    fun validateAttendanceRequiresEmployeeAndHour() {
        val ok = SeneSyncProtocol.parseEventLine("[EC] ID=E1|T=AE|TS=1732958400000|EMP=15|H=08:02|TUR=08")!!
        assertNull(SeneSyncProtocol.validate(ok))
        val noHour = SeneSyncProtocol.parseEventLine("[EC] ID=E1|T=AE|TS=1732958400000|EMP=15")!!
        assertNotNull(SeneSyncProtocol.validate(noHour))
        val badHour = SeneSyncProtocol.parseEventLine("[EC] ID=E1|T=AE|TS=1732958400000|EMP=15|H=25:02")!!
        assertNotNull(SeneSyncProtocol.validate(badHour))
    }

    @Test
    fun buildAckTextOnlyListsWhatWasSaved() {
        val ack = SeneSyncProtocol.buildAckText(
            "000125", listOf("E1", "E2"), listOf("E3")
        )
        assertEquals("ACK\nBATCH=000125\nOK=E1,E2\nERROR=E3", ack)
        val empty = SeneSyncProtocol.buildAckText("000125", listOf("E1"), emptyList())
        assertEquals("ACK\nBATCH=000125\nOK=E1\nERROR=", empty)
    }

    @Test
    fun validateWorkerProfileFull() {
        val event = SeneSyncProtocol.parseEventLine(
            "[EC] ID=E1|T=TR|TS=1732958400000|EMP=15|NOM=Maria Torres|TEL=523321234567|SUE=4800.00|DIA=lunes|HOR=9|DLAB=lunes,martes,miercoles,jueves,viernes|FCH=2026-11-30|PUE=Auxiliar de Tienda"
        )!!
        assertNull(SeneSyncProtocol.validate(event))
        assertEquals(480000L, event.money("SUE"))
        assertEquals("Auxiliar de Tienda", event.field("PUE"))
    }

    @Test
    fun validateWorkerProfileWithoutOptionalFields() {
        // TEL y PUE son opcionales: el perfil llega igual.
        val event = SeneSyncProtocol.parseEventLine(
            "[EC] ID=E1|T=TR|TS=1732958400000|EMP=15|NOM=Maria Torres|SUE=4800.00|DIA=lunes|HOR=9|DLAB=lunes,martes,miercoles,jueves,viernes|FCH=2026-11-30"
        )!!
        assertNull(SeneSyncProtocol.validate(event))
    }

    @Test
    fun validateWorkerProfileRequiresNameSalaryAndSchedule() {
        val noName = SeneSyncProtocol.parseEventLine("[EC] ID=E1|T=TR|TS=1732958400000|EMP=15|SUE=4800.00|DIA=lunes|HOR=9|DLAB=lunes|FCH=2026-11-30")!!
        assertNotNull(SeneSyncProtocol.validate(noName))
        val noSalary = SeneSyncProtocol.parseEventLine("[EC] ID=E1|T=TR|TS=1732958400000|EMP=15|NOM=Maria Torres|DIA=lunes|HOR=9|DLAB=lunes|FCH=2026-11-30")!!
        assertNotNull(SeneSyncProtocol.validate(noSalary))
        val badHours = SeneSyncProtocol.parseEventLine("[EC] ID=E1|T=TR|TS=1732958400000|EMP=15|NOM=Maria Torres|SUE=4800.00|DIA=lunes|HOR=25|DLAB=lunes|FCH=2026-11-30")!!
        assertNotNull(SeneSyncProtocol.validate(badHours))
    }

    @Test
    fun countMismatchIsWarningNotError() {
        val result = SeneSyncProtocol.parsePackage(
            "[SYNC]\nV=1\nBATCH=000128\nN=5\n" +
                "[EC] ID=E1|T=IE|TS=1732958400000|P=12|Q=1\n[/SYNC]"
        )
        assertNull(result.error)
        assertEquals(1, result.pkg!!.events.size)
        assertTrue(result.warnings.isNotEmpty())
    }
}
