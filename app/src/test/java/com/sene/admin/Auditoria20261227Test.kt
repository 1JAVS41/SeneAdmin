package com.sene.admin

import com.sene.admin.SeneSyncProtocol.SyncEvent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Auditoría 2026-12-27 bloque A1 (SeneAdmin): venta libre, producto
 * nuevo, inválidos, entrega confirmada, FIN DE SEMANA, permiso/turno.
 * Lógica pura, sin teléfono ni servidor.
 */
class Auditoria20261227Test {

    private class FakeBackend : SeneSyncBackend {
        val stock = mutableMapOf("12" to 10)
        val ensured = mutableListOf<Triple<String, String?, Long?>>()
        val sales = mutableListOf<Pair<List<Pair<String, Int>>, Long>>()
        val deliveredDocs = mutableListOf<String>()

        override fun productExists(code: String) = code in stock
        override fun ensureProduct(
            code: String, name: String?, priceCents: Long?, category: String?, eventId: String
        ): Boolean {
            ensured.add(Triple(code, name, priceCents))
            stock.putIfAbsent(code, 0)
            return true
        }
        override fun adjustStock(code: String, delta: Int, eventId: String): Boolean {
            val current = stock[code] ?: return false
            stock[code] = maxOf(0, current + delta)
            return true
        }
        override fun setStock(
            code: String, name: String, priceCents: Long, category: String, stock: Int, eventId: String
        ): Boolean { this.stock[code] = stock; return true }
        override fun updateCatalog(
            code: String, priceCents: Long?, category: String?, eventId: String
        ): Boolean = true
        override fun recordSale(
            event: SyncEvent, items: List<Pair<String, Int>>, totalCents: Long
        ): Boolean { sales.add(items to totalCents); return true }
        override fun recordDamaged(
            event: SyncEvent, code: String, qty: Int, motive: String?, doc: String?
        ): Boolean = true
        override fun recordCashOpen(event: SyncEvent, shift: String, initialCents: Long) = true
        override fun recordCashClose(
            event: SyncEvent, shift: String, expectedCents: Long, countedCents: Long?
        ): Boolean = true
        override fun recordAttendanceIn(
            event: SyncEvent, employeeId: String, date: String, hour: String,
            shift: String?, lateMinutes: Int
        ): Boolean = true
        override fun recordAttendanceOut(
            event: SyncEvent, employeeId: String, date: String, hour: String,
            shift: String?, motive: String?
        ): Boolean = true
        override fun recordLoan(
            event: SyncEvent, employeeId: String, doc: String?, amountCents: Long, motive: String?
        ): Boolean = true
        override fun recordConsumption(
            event: SyncEvent, employeeId: String, doc: String?, code: String, qty: Int, amountCents: Long
        ): Boolean = true
        override fun confirmDecisionDelivered(
            event: SyncEvent, employeeId: String, doc: String
        ): Boolean { deliveredDocs.add(doc); return true }
        override fun recordPayrollPayment(
            event: SyncEvent, employeeId: String, period: String, netCents: Long
        ): Boolean = true
        override fun recordWorkerProfile(
            event: SyncEvent, employeeId: String, name: String, phone: String?,
            salaryCents: Long, payDay: String, workDays: String, hours: Int,
            createdAt: String, position: String?, active: Boolean?
        ): Boolean = true
    }

    private fun event(line: String): SyncEvent =
        SeneSyncProtocol.parseEventLine(line) ?: throw AssertionError("no parseó: $line")

    // A1: ticket solo venta libre (LIB, sin P) se acepta y se registra.
    @Test
    fun freeSaleOnlyIsAcceptedAndRecorded() {
        val e = event("[EC] ID=E1|T=V|TS=1732958400000|D=T1|TOT=125.50|LIB=125.50|LIBNOM=Producto suelto|LIBQ=1|EMP=15")
        assertNull(SeneSyncProtocol.validate(e))
        val backend = FakeBackend()
        assertTrue(SeneSyncApplier.applyOne(e, backend))
        assertEquals(listOf("LIBRE" to 1), backend.sales.single().first)
        assertEquals(12550L, backend.sales.single().second)
        assertTrue(backend.ensured.isEmpty())
    }

    // A1 legado: sin P y sin LIB, el TOT se registra como venta libre.
    @Test
    fun legacySaleWithoutProductsIsRecordedAsFree() {
        val e = event("[EC] ID=E2|T=V|TS=1732958400000|D=T2|TOT=80.00|EMP=15")
        assertNull(SeneSyncProtocol.validate(e))
        val backend = FakeBackend()
        assertTrue(SeneSyncApplier.applyOne(e, backend))
        assertEquals(listOf("LIBRE" to 1), backend.sales.single().first)
    }

    // A1 mezclada: producto con código + LIB; stock solo del código.
    @Test
    fun mixedSaleKeepsFreeLineAndStock() {
        val e = event("[EC] ID=E3|T=V|TS=1732958400000|D=T3|P=12:2|TOT=175.00|LIB=25.00|EMP=15")
        val backend = FakeBackend()
        assertTrue(SeneSyncApplier.applyOne(e, backend))
        assertEquals(8, backend.stock["12"])
        assertTrue(backend.sales.single().first.contains("LIBRE" to 1))
    }

    // A2: producto desconocido en venta crea ficha con DET y no atora.
    @Test
    fun unknownProductInSaleCreatesCardFromDet() {
        val e = event(
            "[EC] ID=E4|T=V|TS=1732958400000|D=T4|P=99:3|TOT=90.00|EMP=15" +
                "|DET=99~Jabon nuevo~30.00~Limpieza"
        )
        val backend = FakeBackend()
        assertTrue(SeneSyncApplier.applyOne(e, backend))
        assertEquals(listOf(Triple("99", "Jabon nuevo", 3000L)), backend.ensured)
        assertEquals(0, backend.stock["99"])
        assertEquals(1, backend.sales.size)
    }

    // A2: entrada de inventario de producto nuevo con NOM/PRC/CAT.
    @Test
    fun unknownProductInventoryInCreatesCard() {
        val e = event("[EC] ID=E5|T=IE|TS=1732958400000|P=77|Q=20|NOM=Cloro|PRC=18.50|CAT=Limpieza|EMP=15")
        val backend = FakeBackend()
        assertTrue(SeneSyncApplier.applyOne(e, backend))
        assertEquals(listOf(Triple("77", "Cloro", 1850L)), backend.ensured)
        assertEquals(20, backend.stock["77"])
    }

    // M18: PR/CO con ENT=1 confirma entrega sin IMP/P/Q.
    @Test
    fun deliveryConfirmationEvent() {
        val e = event("[EC] ID=E6|T=PR|TS=1732958400000|EMP=15|D=prestamo-1|ENT=1")
        assertNull(SeneSyncProtocol.validate(e))
        val backend = FakeBackend()
        assertTrue(SeneSyncApplier.applyOne(e, backend))
        assertEquals(listOf("prestamo-1"), backend.deliveredDocs)
        // Sin D no vale.
        val bad = event("[EC] ID=E7|T=CO|TS=1732958400000|EMP=15|ENT=1")
        assertTrue(SeneSyncProtocol.validate(bad) != null)
    }

    // A1 integración: formato EXACTO de VENTAS, SENELIBRE:<n> en P
    // con LIB1..LIBn nombre~centavos. Sin bajar stock ni crear
    // producto por la línea libre; el detalle queda en el evento.
    @Test
    fun ventasFreeSaleFormatIsAccepted() {
        val e = event(
            "[EC] ID=E9|T=V|TS=1732958400000|D=T9|P=12:2,SENELIBRE:2|TOT=218.00" +
                "|EMP=15|TUR=t1|LIB1=Pan dulce~2500|LIB2=Cafe grande~1800"
        )
        assertNull(SeneSyncProtocol.validate(e))
        assertEquals(
            listOf("Pan dulce" to 2500L, "Cafe grande" to 1800L),
            e.freeSaleItems()
        )
        val backend = FakeBackend()
        assertTrue(SeneSyncApplier.applyOne(e, backend))
        assertEquals(8, backend.stock["12"])
        assertTrue(backend.ensured.none { it.first == "SENELIBRE" })
        assertTrue("SENELIBRE" !in backend.stock)
        assertEquals(21800L, backend.sales.single().second)
        // Solo venta libre, sin producto con código.
        val solo = event(
            "[EC] ID=E10|T=V|TS=1732958400000|D=T10|P=SENELIBRE:1|TOT=25.00" +
                "|EMP=15|LIB1=Pan dulce~2500"
        )
        assertNull(SeneSyncProtocol.validate(solo))
        val backend2 = FakeBackend()
        assertTrue(SeneSyncApplier.applyOne(solo, backend2))
        assertTrue(backend2.ensured.isEmpty())
        assertEquals(2500L, backend2.sales.single().second)
        // SENELIBRE sin su LIBn no se guarda sin detalle.
        val incompleta = event(
            "[EC] ID=E11|T=V|TS=1732958400000|D=T11|P=SENELIBRE:2|TOT=25.00" +
                "|EMP=15|LIB1=Pan dulce~2500"
        )
        assertTrue(SeneSyncProtocol.validate(incompleta) != null)
    }

    // A2 integración: MC con NOM crea la ficha con nombre.
    @Test
    fun catalogChangeWithNameCreatesCard() {
        val e = event(
            "[EC] ID=E12|T=MC|TS=1732958400000|P=88|PRC=27.00|CAT=Bebidas|NOM=Coca 600"
        )
        val backend = FakeBackend()
        assertTrue(SeneSyncApplier.applyOne(e, backend))
        assertEquals(listOf(Triple("88", "Coca 600", 2700L)), backend.ensured)
    }

    // B12: AB ya no es tipo conocido.
    @Test
    fun abTypeIsDead() {
        val e = event("[EC] ID=E8|T=AB|TS=1732958400000|EMP=15|IMP=10.00")
        assertTrue(SeneSyncProtocol.validate(e) != null)
    }

    // B2/M1: instalación y paquete completo.
    @Test
    fun installationAndUploadChecks() {
        assertTrue(SeneSyncProtocol.installationMatches("inst-1", "inst-1"))
        assertFalse(SeneSyncProtocol.installationMatches("otra", "inst-1"))
        assertTrue(SeneSyncProtocol.installationMatches(null, "inst-1"))
        val pkg = "[SYNC]\nV=1\nBATCH=000001\nN=2\n" +
            "[EC] ID=E1|T=V|TS=1|D=T|TOT=1.00\n[EC] ID=E2|T=V|TS=1|D=T|TOT=1.00\n[/SYNC]"
        assertEquals(2, SeneSyncProtocol.packageEventCount(pkg))
        assertTrue(SeneSyncProtocol.uploadFullyStored(2, 2, 0, emptyList(), emptyList()))
        assertTrue(SeneSyncProtocol.uploadFullyStored(2, 1, 1, emptyList(), emptyList()))
        // Inválido excluido de received: stored+dup < expected, no borrar.
        assertFalse(SeneSyncProtocol.uploadFullyStored(2, 1, 0, emptyList(), emptyList()))
        assertFalse(SeneSyncProtocol.uploadFullyStored(2, 2, 0, emptyList(), listOf("E2")))
        assertFalse(SeneSyncProtocol.uploadFullyStored(2, 2, 0, listOf("E2"), emptyList()))
    }

    // M21/M20: reserva de caja y goce hasta hoy.
    @Test
    fun cashReserveAndPaidTimeOffThrough() {
        assertEquals(30000L, OwnerPayrollStore.reservedCashCents(listOf(10000L, 20000L, -5L, 0L)))
        assertEquals("2026-12-23", OwnerPayrollStore.paidTimeOffThrough("2026-12-26", "2026-12-23"))
        assertEquals("2026-12-26", OwnerPayrollStore.paidTimeOffThrough("2026-12-26", "2026-12-27"))
    }

    // M19: aviso por fuente en su tope, no por la lista más vieja.
    @Test
    fun weekMayBePartialPerSource() {
        val sales = (1..3).map { (1733000000000L + it) to 100L }
        // Ventas en tope (3) y semana anterior a su dato más viejo: avisa,
        // aunque otra lista tenga datos mucho más viejos.
        val oldAuthorized = listOf("2020-01-04" to 100L)
        assertTrue(
            Weekend.weekMayBePartial(
                "2020-06-06", sales, emptyList(), oldAuthorized,
                emptyList(), emptyList(), java.util.Calendar.SATURDAY, logCap = 3
            )
        )
        // Sin llegar al tope no avisa.
        assertFalse(
            Weekend.weekMayBePartial(
                "2020-06-06", sales, emptyList(), oldAuthorized,
                emptyList(), emptyList(), java.util.Calendar.SATURDAY, logCap = 5000
            )
        )
    }

    // M22: nómina pagada en admin cuenta y no se duplica con NP.
    @Test
    fun mergePayrollPaymentsDedupes() {
        val merged = Weekend.mergePayrollPayments(
            fromVentas = listOf(Triple("15", "2026-12-26", 188335L)),
            fromAdmin = listOf(
                Triple("15", "2026-12-26", 188335L),
                Triple("16", "2026-12-26", 100000L)
            )
        )
        assertEquals(2, merged.size)
        assertEquals(288335L, merged.sumOf { it.second })
    }

    // B14/B15: nocturno y fecha real.
    @Test
    fun nightShiftAndRealDate() {
        assertTrue(AttendanceCore.validDate("2026-02-28"))
        assertFalse(AttendanceCore.validDate("2026-02-31"))
        assertFalse(AttendanceCore.validDate("2026-13-01"))
        val out = AttendanceCore.correctedOutTs("2026-12-26", "22:00", "02:00")
        assertEquals(AttendanceCore.tsOf("2026-12-27", "02:00"), out)
        assertEquals(-1L, AttendanceCore.correctedOutTs("2026-12-26", "08:00", "08:00"))
        assertEquals(0L, AttendanceCore.correctedOutTs("2026-12-26", "08:00", ""))
    }

    // M23/B11: formatos salientes.
    @Test
    fun outgoingCorrectionAndRemovalLines() {
        val inTs = AttendanceCore.tsOf("2026-12-26", "22:00")
        val outTs = AttendanceCore.correctedOutTs("2026-12-26", "22:00", "02:00")
        val line = AdminProfileSync.shiftCorrectionEventLine(
            "E1", 1732958400000L, "15", "2026-12-26", "turno-1", inTs, outTs, "salio tarde"
        )
        assertTrue(line.contains("T=AE"))
        assertTrue(line.contains("COR=1"))
        assertTrue(line.contains("FCH=2026-12-26"))
        assertTrue(line.contains("INMS=$inTs"))
        assertTrue(line.contains("OUTMS=$outTs"))
        val removal = AdminProfileSync.timeOffRemovalEventLine(
            "E2", 1732958400000L, "15", "2026-12-20", isVacation = false
        )
        assertTrue(removal.contains("T=TR"))
        assertTrue(removal.contains("QPER=2026-12-20"))
    }
}
