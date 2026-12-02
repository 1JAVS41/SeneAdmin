package com.sene.admin

import com.sene.admin.SeneSyncProtocol.SyncEvent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pruebas del aplicador idempotente (protocolo §7–§8).
 *
 * El backend falso guarda en memoria y reproduce la regla que cumple el
 * backend real de Android: cada efecto es idempotente por ID de evento.
 * Así se comprueba la lógica del aplicador sin teléfono ni servidor.
 */
class SeneSyncApplierTest {

    private class FakeBackend : SeneSyncBackend {
        val stock = mutableMapOf("12" to 10, "18" to 5)
        val prices = mutableMapOf("12" to 2500L, "18" to 3500L)
        val sales = mutableListOf<SyncEvent>()
        val damaged = mutableListOf<SyncEvent>()
        val cash = mutableListOf<SyncEvent>()
        val providerPayments = mutableListOf<SyncEvent>()
        val attendance = mutableListOf<JSONObjectRecord>()
        val loans = mutableListOf<SyncEvent>()
        val loanPayments = mutableListOf<SyncEvent>()
        val consumptions = mutableListOf<SyncEvent>()
        val payrollPayments = mutableListOf<SyncEvent>()
        val profiles = mutableListOf<SyncEvent>()
        // Tope 50% (2026-12-01): devengado de mentira para las pruebas del
        // tope. Por defecto sin límite, para no cambiar las demás pruebas.
        var accruedGrossCents: Long = Long.MAX_VALUE / 2
        private val stockEffects = mutableSetOf<String>()
        private val payrollMoves = mutableSetOf<String>()

        data class JSONObjectRecord(
            val eventId: String, val employeeId: String, val date: String,
            var inHour: String, var outHour: String, var status: String
        )

        override fun productExists(code: String) = code in stock

        override fun adjustStock(code: String, delta: Int, eventId: String): Boolean {
            val mark = "$eventId|$code"
            if (mark in stockEffects) return true
            val current = stock[code] ?: return false
            stock[code] = maxOf(0, current + delta)
            stockEffects.add(mark)
            return true
        }

        override fun setStock(
            code: String, name: String, priceCents: Long, category: String, stock: Int, eventId: String
        ): Boolean {
            this.stock[code] = stock
            prices[code] = priceCents
            return true
        }

        override fun updateCatalog(
            code: String, priceCents: Long?, category: String?, eventId: String
        ): Boolean {
            if (priceCents != null) prices[code] = priceCents
            stock.putIfAbsent(code, 0)
            return true
        }

        override fun deleteProduct(code: String, eventId: String): Boolean {
            stock.remove(code)
            prices.remove(code)
            return true
        }

        override fun recordSale(event: SyncEvent, items: List<Pair<String, Int>>, totalCents: Long): Boolean {
            if (sales.any { it.id == event.id }) return true
            sales.add(event)
            return true
        }

        override fun recordDamaged(
            event: SyncEvent, code: String, qty: Int, motive: String?, doc: String?
        ): Boolean {
            if (damaged.any { it.id == event.id }) return true
            damaged.add(event)
            return true
        }

        override fun recordCashOpen(event: SyncEvent, shift: String, initialCents: Long): Boolean {
            if (cash.any { it.id == event.id }) return true
            cash.add(event)
            return true
        }

        override fun recordCashClose(
            event: SyncEvent, shift: String, expectedCents: Long, countedCents: Long?
        ): Boolean {
            if (cash.any { it.id == event.id }) return true
            cash.add(event)
            return true
        }

        override fun recordProviderPayment(
            event: SyncEvent, code: String, qty: Int, amountCents: Long
        ): Boolean {
            if (providerPayments.any { it.id == event.id }) return true
            providerPayments.add(event)
            return true
        }

        override fun recordAttendanceIn(
            event: SyncEvent, employeeId: String, date: String, hour: String, shift: String?
        ): Boolean {
            if (attendance.any { it.eventId == event.id }) return true
            attendance.add(JSONObjectRecord(event.id, employeeId, date, hour, "", "EN_CURSO"))
            return true
        }

        override fun recordAttendanceOut(
            event: SyncEvent, employeeId: String, date: String, hour: String, shift: String?, motive: String?
        ): Boolean {
            if (attendance.any { it.eventId == event.id }) return true
            val open = attendance.firstOrNull {
                it.employeeId == employeeId && it.date == date && it.status == "EN_CURSO"
            }
            if (open != null) {
                open.outHour = hour
                open.status = "COMPLETADA"
                return true
            }
            attendance.add(JSONObjectRecord(event.id, employeeId, date, "", hour, "SALIDA_SIN_ENTRADA"))
            return true
        }

        override fun recordLoan(
            event: SyncEvent, employeeId: String, doc: String?, amountCents: Long, motive: String?
        ): Boolean {
            if (event.id in payrollMoves) return true
            loans.add(event)
            payrollMoves.add(event.id)
            return true
        }

        override fun recordLoanPayment(
            event: SyncEvent, employeeId: String, doc: String?, amountCents: Long
        ): Boolean {
            if (loanPayments.any { it.id == event.id }) return true
            loanPayments.add(event)
            return true
        }

        override fun recordConsumption(
            event: SyncEvent, employeeId: String, doc: String?, code: String, qty: Int, amountCents: Long
        ): Boolean {
            if (event.id in payrollMoves) return true
            consumptions.add(event)
            payrollMoves.add(event.id)
            return true
        }

        override fun recordPayrollPayment(
            event: SyncEvent, employeeId: String, period: String, netCents: Long
        ): Boolean {
            if (payrollPayments.any { it.id == event.id }) return true
            payrollPayments.add(event)
            return true
        }

        override fun canTakeLoanOrConsumption(employeeId: String, amountCents: Long, eventDate: String): Boolean {
            val taken = loans.sumOf { it.money("IMP") ?: 0L } + consumptions.sumOf { it.money("IMP") ?: 0L }
            val available = (accruedGrossCents / 2L - taken).coerceAtLeast(0L)
            return amountCents > 0L && amountCents <= available
        }

        override fun recordWorkerProfile(
            event: SyncEvent, employeeId: String, name: String, phone: String?,
            salaryCents: Long, payDay: String, workDays: String, hours: Int,
            createdAt: String, position: String?, active: Boolean?
        ): Boolean {
            if (profiles.any { it.id == event.id }) return true
            profiles.add(event)
            return true
        }
    }

    private class FakeIds : SeneSyncAppliedIds {
        private val ids = mutableSetOf<String>()
        override fun hasApplied(eventId: String) = eventId in ids
        override fun markApplied(eventId: String): Boolean {
            ids.add(eventId)
            return true
        }
    }

    private fun event(line: String): SyncEvent = SeneSyncProtocol.parseEventLine(line)!!

    private fun packageOf(vararg lines: String): SeneSyncProtocol.SyncPackage {
        val text = buildString {
            append("[SYNC]\nV=1\nFROM=VENTAS\nTO=SENEADMIN\nBATCH=000125\nN=${lines.size}\n")
            lines.forEach { append(it).append("\n") }
            append("[/SYNC]")
        }
        val parsed = SeneSyncProtocol.parsePackage(text)
        assertEquals(null, parsed.error)
        return parsed.pkg!!
    }

    @Test
    fun saleAppliesOnceAndLowersStock() {
        val backend = FakeBackend()
        val ids = FakeIds()
        val pkg = packageOf(
            "[EC] ID=E1|T=V|TS=1732958400000|D=T1|P=12:2,18:1|TOT=350.00|EMP=15|TUR=08"
        )
        val out = SeneSyncApplier.apply(pkg, backend, ids)
        assertEquals(listOf("E1"), out.ok)
        assertTrue(out.errors.isEmpty())
        assertEquals(1, backend.sales.size)
        assertEquals(8, backend.stock["12"])
        assertEquals(4, backend.stock["18"])
    }

    @Test
    fun returnCorrectionRestoresStockAndSubtractsTotal() {
        // F-06: venta de 2 unidades del 12 ($200.00) y devolución de 1 ($100.00).
        val backend = FakeBackend()
        val ids = FakeIds()
        val pkg = packageOf(
            "[EC] ID=E1|T=V|TS=1732958400000|D=T1|P=12:2|TOT=200.00|EMP=15|TUR=08",
            "[EC] ID=E2|T=V|TS=1732958401000|D=T1|P=12:-1|TOT=-100.00|EMP=15|TUR=08"
        )
        val out = SeneSyncApplier.apply(pkg, backend, ids)
        assertTrue(out.errors.isEmpty())
        assertEquals(2, backend.sales.size)
        // Venta 8 unidades, devolución 1: quedan 9.
        assertEquals(9, backend.stock["12"])
        // El total neto es 200 - 100 = 100 (lo que suma el tablero).
        val net = backend.sales.sumOf { it.money("TOT") ?: 0L }
        assertEquals(10000L, net)
    }

    @Test
    fun exchangeCorrectionSwapsStockAndAdjustsTotal() {
        // F-06: cambio del 12 ($100.00) por el 18 ($125.00): diferencia +$25.00.
        val backend = FakeBackend()
        val ids = FakeIds()
        val pkg = packageOf(
            "[EC] ID=E1|T=V|TS=1732958400000|D=T1|P=12:1|TOT=100.00|EMP=15|TUR=08",
            "[EC] ID=E2|T=V|TS=1732958401000|D=T1|P=12:-1,18:1|TOT=25.00|EMP=15|TUR=08"
        )
        val out = SeneSyncApplier.apply(pkg, backend, ids)
        assertTrue(out.errors.isEmpty())
        assertEquals(10, backend.stock["12"])
        assertEquals(4, backend.stock["18"])
        val net = backend.sales.sumOf { it.money("TOT") ?: 0L }
        assertEquals(12500L, net)
    }

    @Test
    fun damagedReturnCorrectionPlusDamagedKeepsStock() {
        // F-06: devolución dañada: la V devuelve la unidad (+1) y el PD la
        // baja a dañados (-1). El neto en existencia es cero y queda registrada.
        val backend = FakeBackend()
        val ids = FakeIds()
        val pkg = packageOf(
            "[EC] ID=E1|T=V|TS=1732958400000|D=T1|P=12:1|TOT=100.00|EMP=15|TUR=08",
            "[EC] ID=E2|T=V|TS=1732958401000|D=T1|P=12:-1|TOT=-100.00|EMP=15|TUR=08",
            "[EC] ID=E3|T=PD|TS=1732958401000|P=12|Q=1|M=roto|D=T1|EMP=15"
        )
        val out = SeneSyncApplier.apply(pkg, backend, ids)
        assertTrue(out.errors.isEmpty())
        assertEquals(9, backend.stock["12"])
        assertEquals(1, backend.damaged.size)
        val net = backend.sales.sumOf { it.money("TOT") ?: 0L }
        assertEquals(0L, net)
    }

    @Test
    fun sameEventTwiceDoesNotDuplicate() {
        val backend = FakeBackend()
        val ids = FakeIds()
        val pkg = packageOf(
            "[EC] ID=E1|T=V|TS=1732958400000|D=T1|P=12:2|TOT=100.00|EMP=15|TUR=08"
        )
        val first = SeneSyncApplier.apply(pkg, backend, ids)
        val second = SeneSyncApplier.apply(pkg, backend, ids)
        assertEquals(listOf("E1"), first.ok)
        assertEquals(listOf("E1"), second.ok)
        assertEquals(listOf("E1"), second.skipped)
        assertEquals(1, backend.sales.size)
        assertEquals(8, backend.stock["12"])
    }

    @Test
    fun failedEventIsNotConfirmedAndStaysPending() {
        val backend = FakeBackend()
        val ids = FakeIds()
        // Producto 99 no existe en el inventario local: la venta no se guarda.
        val pkg = packageOf(
            "[EC] ID=E1|T=V|TS=1732958400000|D=T1|P=99:1|TOT=10.00|EMP=15|TUR=08",
            "[EC] ID=E2|T=IE|TS=1732958400000|P=12|Q=5|EMP=15"
        )
        val out = SeneSyncApplier.apply(pkg, backend, ids)
        assertEquals(listOf("E2"), out.ok)
        assertEquals(listOf("E1"), out.errors)
        assertTrue(backend.sales.isEmpty())
        assertEquals(15, backend.stock["12"])
        assertFalse(ids.hasApplied("E1"))
        assertTrue(ids.hasApplied("E2"))
        // El ACK solo lleva lo guardado.
        val ack = SeneSyncProtocol.buildAckText("000125", out.ok, out.errors)
        assertEquals("ACK\nBATCH=000125\nOK=E2\nERROR=E1", ack)
        // Reintento del evento fallido: sigue sin confirmarse.
        val retry = SeneSyncApplier.apply(pkg, backend, ids)
        assertEquals(listOf("E1"), retry.errors)
        assertEquals(listOf("E2"), retry.skipped)
    }

    @Test
    fun invalidEventIsNotSaved() {
        val backend = FakeBackend()
        val ids = FakeIds()
        val pkg = packageOf(
            "[EC] ID=E1|T=V|TS=1732958400000|D=T1|P=12:2"
        )
        val out = SeneSyncApplier.apply(pkg, backend, ids)
        assertEquals(listOf("E1"), out.errors)
        assertTrue(backend.sales.isEmpty())
        assertEquals(10, backend.stock["12"])
    }

    @Test
    fun stockInAndOutAdjust() {
        val backend = FakeBackend()
        val ids = FakeIds()
        val pkg = packageOf(
            "[EC] ID=E1|T=IE|TS=1732958400000|P=12|Q=20|EMP=15",
            "[EC] ID=E2|T=IS|TS=1732958400000|P=12|Q=3|EMP=15"
        )
        val out = SeneSyncApplier.apply(pkg, backend, ids)
        assertTrue(out.errors.isEmpty())
        assertEquals(27, backend.stock["12"])
    }

    @Test
    fun stockInitialSetsAbsoluteValue() {
        val backend = FakeBackend()
        val ids = FakeIds()
        val pkg = packageOf(
            "[EC] ID=E1|T=SI|TS=1732958400000|P=12|NOM=Coca-Cola 600ml|PRC=25.00|CAT=Bebidas|STOCK=48"
        )
        val out = SeneSyncApplier.apply(pkg, backend, ids)
        assertTrue(out.errors.isEmpty())
        assertEquals(48, backend.stock["12"])
        assertEquals(2500L, backend.prices["12"])
    }

    @Test
    fun productDeleteRemovesItFromInventory() {
        // PE (2026-12-02): el producto borrado en VENTAS se quita del
        // inventario local; los demás quedan igual.
        val backend = FakeBackend()
        val ids = FakeIds()
        val pkg = packageOf(
            "[EC] ID=E1|T=PE|TS=1732958400000|P=18"
        )
        val out = SeneSyncApplier.apply(pkg, backend, ids)
        assertTrue(out.errors.isEmpty())
        assertEquals(listOf("E1"), out.ok)
        assertFalse(backend.productExists("18"))
        assertTrue(backend.productExists("12"))
        assertEquals(10, backend.stock["12"])
    }

    @Test
    fun productDeleteOfMissingProductIsOk() {
        // PE de un producto que ya no está: no va a ERROR ni bloquea el
        // paquete; el resto del paquete se guarda igual.
        val backend = FakeBackend()
        val ids = FakeIds()
        val pkg = packageOf(
            "[EC] ID=E1|T=PE|TS=1732958400000|P=99",
            "[EC] ID=E2|T=IE|TS=1732958400000|P=12|Q=5|EMP=15"
        )
        val out = SeneSyncApplier.apply(pkg, backend, ids)
        assertTrue(out.errors.isEmpty())
        assertEquals(listOf("E1", "E2"), out.ok)
        assertEquals(15, backend.stock["12"])
    }

    @Test
    fun productDeleteWithoutCodeIsNotSaved() {
        val backend = FakeBackend()
        val ids = FakeIds()
        val pkg = packageOf(
            "[EC] ID=E1|T=PE|TS=1732958400000"
        )
        val out = SeneSyncApplier.apply(pkg, backend, ids)
        assertEquals(listOf("E1"), out.errors)
        assertTrue(backend.productExists("12"))
        assertTrue(backend.productExists("18"))
    }

    @Test
    fun damagedLowersStockAndIsRecorded() {
        val backend = FakeBackend()
        val ids = FakeIds()
        val pkg = packageOf(
            "[EC] ID=E1|T=PD|TS=1732958400000|P=18|Q=2|M=roto por golpe|D=T1|EMP=15"
        )
        val out = SeneSyncApplier.apply(pkg, backend, ids)
        assertTrue(out.errors.isEmpty())
        assertEquals(3, backend.stock["18"])
        assertEquals(1, backend.damaged.size)
    }

    @Test
    fun attendanceOutClosesSameRecord() {
        val backend = FakeBackend()
        val ids = FakeIds()
        val pkg = packageOf(
            "[EC] ID=E1|T=AE|TS=1732958400000|EMP=15|H=08:02|TUR=08",
            "[EC] ID=E2|T=AS|TS=1732958400000|EMP=15|H=17:05|TUR=08|MOT=fin de jornada"
        )
        val out = SeneSyncApplier.apply(pkg, backend, ids)
        assertTrue(out.errors.isEmpty())
        assertEquals(1, backend.attendance.size)
        val record = backend.attendance[0]
        assertEquals("08:02", record.inHour)
        assertEquals("17:05", record.outHour)
        assertEquals("COMPLETADA", record.status)
    }

    @Test
    fun attendanceOutWithoutInIsKeptUnresolved() {
        val backend = FakeBackend()
        val ids = FakeIds()
        val pkg = packageOf(
            "[EC] ID=E1|T=AS|TS=1732958400000|EMP=15|H=17:05|TUR=08"
        )
        val out = SeneSyncApplier.apply(pkg, backend, ids)
        assertTrue(out.errors.isEmpty())
        assertEquals(1, backend.attendance.size)
        assertEquals("SALIDA_SIN_ENTRADA", backend.attendance[0].status)
        assertEquals("", backend.attendance[0].inHour)
        assertEquals("17:05", backend.attendance[0].outHour)
    }

    @Test
    fun payrollPaymentTwiceIsRecordedOnce() {
        val backend = FakeBackend()
        val ids = FakeIds()
        val pkg = packageOf(
            "[EC] ID=E1|T=NP|TS=1732958400000|EMP=15|PER=2026-11-01|NET=4200.00"
        )
        SeneSyncApplier.apply(pkg, backend, ids)
        val second = SeneSyncApplier.apply(pkg, backend, ids)
        assertEquals(1, backend.payrollPayments.size)
        assertEquals(listOf("E1"), second.skipped)
    }

    @Test
    fun loanAndConsumptionAreRecordedOnce() {
        val backend = FakeBackend()
        val ids = FakeIds()
        val pkg = packageOf(
            "[EC] ID=E1|T=PR|TS=1732958400000|D=doc-1|EMP=15|IMP=500.00|M=emergencia",
            "[EC] ID=E2|T=CO|TS=1732958400000|D=doc-2|EMP=15|P=12|Q=1|IMP=35.00"
        )
        val out = SeneSyncApplier.apply(pkg, backend, ids)
        assertTrue(out.errors.isEmpty())
        assertEquals(1, backend.loans.size)
        assertEquals(1, backend.consumptions.size)
        assertEquals(9, backend.stock["12"])
        SeneSyncApplier.apply(pkg, backend, ids)
        assertEquals(1, backend.loans.size)
        assertEquals(1, backend.consumptions.size)
        assertEquals(9, backend.stock["12"])
    }

    @Test
    fun workerProfileAppliesOnce() {
        val backend = FakeBackend()
        val ids = FakeIds()
        val pkg = packageOf(
            "[EC] ID=E1|T=TR|TS=1732958400000|EMP=15|NOM=Maria Torres|SUE=4800.00|DIA=lunes|HOR=9|DLAB=lunes,martes,miercoles,jueves,viernes|FCH=2026-11-30|PUE=Auxiliar de Tienda"
        )
        val first = SeneSyncApplier.apply(pkg, backend, ids)
        assertTrue(first.errors.isEmpty())
        assertEquals(1, backend.profiles.size)
        val second = SeneSyncApplier.apply(pkg, backend, ids)
        assertEquals(listOf("E1"), second.skipped)
        assertEquals(1, backend.profiles.size)
    }

    @Test
    fun workerProfileWithoutNameIsNotSaved() {
        val backend = FakeBackend()
        val ids = FakeIds()
        val pkg = packageOf(
            "[EC] ID=E1|T=TR|TS=1732958400000|EMP=15|SUE=4800.00|DIA=lunes|HOR=9|DLAB=lunes|FCH=2026-11-30"
        )
        val out = SeneSyncApplier.apply(pkg, backend, ids)
        assertEquals(listOf("E1"), out.errors)
        assertTrue(backend.profiles.isEmpty())
    }

    @Test
    fun cashOpenAndCloseAreRecorded() {
        val backend = FakeBackend()
        val ids = FakeIds()
        val pkg = packageOf(
            "[EC] ID=E1|T=CA|TS=1732958400000|TUR=08|INI=500.00",
            "[EC] ID=E2|T=CC|TS=1732958400000|TUR=08|ESP=2350.00|CON=2300.00"
        )
        val out = SeneSyncApplier.apply(pkg, backend, ids)
        assertTrue(out.errors.isEmpty())
        assertEquals(2, backend.cash.size)
    }

    @Test
    fun inventoryInWithProviderPaymentRecordsIt() {
        // F-29: pago de $500 por 10 piezas: llegan las 10 piezas Y los $500.
        val backend = FakeBackend()
        val ids = FakeIds()
        val pkg = packageOf(
            "[EC] ID=E1|T=IE|TS=1732958400000|P=12|Q=10|EMP=15|PAG=500.00"
        )
        val out = SeneSyncApplier.apply(pkg, backend, ids)
        assertTrue(out.errors.isEmpty())
        assertEquals(20, backend.stock["12"])
        assertEquals(1, backend.providerPayments.size)
        assertEquals(50000L, backend.providerPayments[0].money("PAG"))
        // Reintento: no se duplica el pago ni el stock.
        SeneSyncApplier.apply(pkg, backend, ids)
        assertEquals(1, backend.providerPayments.size)
        assertEquals(20, backend.stock["12"])
    }

    @Test
    fun inventoryInWithoutPaymentRecordsNothing() {
        // Entrada sin pago (solo mercancía): igual que antes, no se inventa pago.
        val backend = FakeBackend()
        val ids = FakeIds()
        val pkg = packageOf(
            "[EC] ID=E1|T=IE|TS=1732958400000|P=12|Q=10|EMP=15"
        )
        val out = SeneSyncApplier.apply(pkg, backend, ids)
        assertTrue(out.errors.isEmpty())
        assertEquals(20, backend.stock["12"])
        assertTrue(backend.providerPayments.isEmpty())
    }

    @Test
    fun inventoryInWithZeroPaymentRecordsNothing() {
        // Pago de $0: no se anota ningún pago, no se rompe nada.
        val backend = FakeBackend()
        val ids = FakeIds()
        val pkg = packageOf(
            "[EC] ID=E1|T=IE|TS=1732958400000|P=12|Q=10|EMP=15|PAG=0.00"
        )
        val out = SeneSyncApplier.apply(pkg, backend, ids)
        assertTrue(out.errors.isEmpty())
        assertEquals(20, backend.stock["12"])
        assertTrue(backend.providerPayments.isEmpty())
    }

    // Tope 50% de préstamos y consumos (2026-12-01). Los montos salen de
    // la cuenta real de nómina: sueldo semanal $2,500.00 (250000 centavos),
    // 6 días laborales. Un día trabajado devenga (250000*1+3)/6 = 41667
    // centavos ($416.67, igual que una falta de un día); la mitad es
    // 20833 centavos ($208.33).

    @Test
    fun loanOverHalfOfOneWorkedDayIsRejected() {
        val backend = FakeBackend()
        backend.accruedGrossCents = 41667L
        val ids = FakeIds()
        val pkg = packageOf(
            "[EC] ID=E1|T=PR|TS=1732958400000|D=doc-1|EMP=15|IMP=300.00|M=emergencia"
        )
        val out = SeneSyncApplier.apply(pkg, backend, ids)
        assertEquals(listOf("E1"), out.errors)
        assertTrue(backend.loans.isEmpty())
        assertFalse(ids.hasApplied("E1"))
        assertEquals("Préstamo: supera la mitad de lo que lleva ganado hasta ahora.", out.firstError)
    }

    @Test
    fun loanUpToHalfOfOneWorkedDayIsAllowed() {
        val backend = FakeBackend()
        backend.accruedGrossCents = 41667L
        val ids = FakeIds()
        val pkg = packageOf(
            "[EC] ID=E1|T=PR|TS=1732958400000|D=doc-1|EMP=15|IMP=208.33|M=emergencia"
        )
        val out = SeneSyncApplier.apply(pkg, backend, ids)
        assertTrue(out.errors.isEmpty())
        assertEquals(1, backend.loans.size)
    }

    @Test
    fun loanOneCentOverHalfIsRejected() {
        val backend = FakeBackend()
        backend.accruedGrossCents = 41667L
        val ids = FakeIds()
        val pkg = packageOf(
            "[EC] ID=E1|T=PR|TS=1732958400000|D=doc-1|EMP=15|IMP=208.34|M=emergencia"
        )
        val out = SeneSyncApplier.apply(pkg, backend, ids)
        assertEquals(listOf("E1"), out.errors)
        assertTrue(backend.loans.isEmpty())
    }

    @Test
    fun zeroAccruedRejectsAnyLoanOrConsumption() {
        val backend = FakeBackend()
        backend.accruedGrossCents = 0L
        val ids = FakeIds()
        val pkg = packageOf(
            "[EC] ID=E1|T=PR|TS=1732958400000|D=doc-1|EMP=15|IMP=1.00|M=emergencia",
            "[EC] ID=E2|T=CO|TS=1732958400000|D=doc-2|EMP=15|P=12|Q=1|IMP=1.00"
        )
        val out = SeneSyncApplier.apply(pkg, backend, ids)
        assertEquals(listOf("E1", "E2"), out.errors)
        assertTrue(backend.loans.isEmpty())
        assertTrue(backend.consumptions.isEmpty())
        assertEquals(10, backend.stock["12"])
    }

    @Test
    fun loansAlreadyTakenReduceAvailable() {
        // Disponible al inicio: 20833. Préstamo de $100.00 lo baja a 10833.
        val backend = FakeBackend()
        backend.accruedGrossCents = 41667L
        val ids = FakeIds()
        val first = packageOf(
            "[EC] ID=E1|T=PR|TS=1732958400000|D=doc-1|EMP=15|IMP=100.00|M=emergencia"
        )
        assertTrue(SeneSyncApplier.apply(first, backend, ids).errors.isEmpty())
        val over = packageOf(
            "[EC] ID=E2|T=PR|TS=1732958401000|D=doc-2|EMP=15|IMP=150.00|M=emergencia"
        )
        assertEquals(listOf("E2"), SeneSyncApplier.apply(over, backend, ids).errors)
        assertEquals(1, backend.loans.size)
        // Consumo por el resto exacto ($108.33) sí cabe y baja la existencia.
        val exact = packageOf(
            "[EC] ID=E3|T=CO|TS=1732958402000|D=doc-3|EMP=15|P=12|Q=1|IMP=108.33"
        )
        assertTrue(SeneSyncApplier.apply(exact, backend, ids).errors.isEmpty())
        assertEquals(9, backend.stock["12"])
        // Ya no queda nada disponible: ni un centavo más.
        val none = packageOf(
            "[EC] ID=E4|T=CO|TS=1732958403000|D=doc-4|EMP=15|P=12|Q=1|IMP=0.01"
        )
        assertEquals(listOf("E4"), SeneSyncApplier.apply(none, backend, ids).errors)
        assertEquals(9, backend.stock["12"])
    }

    @Test
    fun consumptionOverCapDoesNotLowerStock() {
        val backend = FakeBackend()
        backend.accruedGrossCents = 41667L
        val ids = FakeIds()
        val pkg = packageOf(
            "[EC] ID=E1|T=CO|TS=1732958400000|D=doc-1|EMP=15|P=12|Q=1|IMP=300.00"
        )
        val out = SeneSyncApplier.apply(pkg, backend, ids)
        assertEquals(listOf("E1"), out.errors)
        assertTrue(backend.consumptions.isEmpty())
        assertEquals(10, backend.stock["12"])
        assertEquals("Consumo: supera la mitad de lo que lleva ganado hasta ahora.", out.firstError)
    }
}
