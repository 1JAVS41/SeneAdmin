package com.sene.admin

import android.content.Context
import com.sene.admin.SeneSyncProtocol.SyncEvent
import org.json.JSONObject

/**
 * Receptor [SYNC] — efectos sobre los almacenes locales reales.
 *
 * Dónde queda cada tipo de evento:
 * - Inventario (V, IE, IS, SI, MC, PD): el snapshot local de
 *   InventoryLocalStore (categoría INVENTARIO_MAESTRO, o INVENTARIO_SENE si
 *   es la única que existe). Es el mismo inventario que muestran el tablero
 *   y la pantalla de inventario; las pantallas no cambian, solo leen local.
 *   OJO: SharedInventoryManager.Item no tiene campo de categoría; CAT no se
 *   escribe en `aisle` (eso se muestra como "Pasillo" en la pantalla) sino
 *   que se conserva en el log de catálogo de SeneSyncStore, para el futuro
 *   módulo de catálogo.
 * - Ventas (V), dañados (PD), caja (CA/CC): registro en SeneSyncStore
 *   (logs locales nuevos; SeneAdmin aún no tiene almacén propio de ventas
 *   ni de caja para eventos [EC]).
 * - Asistencias (AE/AS): registro en SeneSyncStore (almacén PROVISIONAL).
 *   El módulo completo de asistencias (panel, retardos, faltas, nómina)
 *   es trabajo posterior y leerá de aquí o migrará estos registros.
 * - Préstamos (PR) y consumos (CO): OwnerPayrollStore.addEntry, el
 *   almacén real de nómina (tipos PRESTAMO y CONSUMO). El consumo además
 *   baja la existencia del producto.
 * - Abonos (AB): solo registro en SeneSyncStore (provisional):
 *   OwnerPayrollStore no tiene tipo de abono; VENTAS tampoco emite AB hoy
 *   (diccionario §6: sin emisor).
 * - Pago de nómina (NP): registro en SeneSyncStore; si ya existe una
 *   nómina local para ese trabajador y periodo sin pagar, se marca PAGADA
 *   con el neto recibido. No se crea una nómina local nueva a partir de NP:
 *   el desglose (bruto, faltas, préstamos) vive en VENTAS.
 *
 * Cada método es idempotente por ID de evento: si el efecto ya quedó
 * guardado, no lo duplica y devuelve true.
 */
class SeneSyncAndroidBackend(private val context: Context) : SeneSyncBackend {

    private val app: Context get() = context.applicationContext

    // ---- Inventario (InventoryLocalStore) ----

    private fun currentSnapshot(): SharedInventoryManager.Snapshot? =
        InventoryLocalStore.snapshot(app, "INVENTARIO_MAESTRO")
            ?: InventoryLocalStore.snapshot(app, "INVENTARIO_SENE")

    private fun saveSnapshot(snapshot: SharedInventoryManager.Snapshot): Boolean =
        InventoryLocalStore.save(app, snapshot)

    private fun findItem(snapshot: SharedInventoryManager.Snapshot, code: String) =
        snapshot.items.indexOfFirst { it.code.equals(code, ignoreCase = true) }

    override fun productExists(code: String): Boolean {
        val snapshot = try { currentSnapshot() } catch (_: Exception) { null } ?: return false
        return findItem(snapshot, code) >= 0
    }

    override fun adjustStock(code: String, delta: Int, eventId: String): Boolean {
        if (SeneSyncStore.hasStockEffect(app, eventId, code)) return true
        val snapshot = try { currentSnapshot() } catch (_: Exception) { null } ?: return false
        val index = findItem(snapshot, code)
        if (index < 0) return false
        val items = snapshot.items.toMutableList()
        val old = items[index]
        // Nunca negativo: si el descuento supera la existencia, queda en 0.
        items[index] = old.copy(stock = maxOf(0, old.stock + delta))
        val next = snapshot.copy(
            fileName = "SYNC-$eventId",
            updated = SeneSyncProtocol.dateTimeOf(System.currentTimeMillis()),
            items = items
        )
        if (!saveSnapshot(next)) return false
        return SeneSyncStore.markStockEffect(app, eventId, code)
    }

    override fun setStock(
        code: String, name: String, priceCents: Long, category: String, stock: Int, eventId: String
    ): Boolean {
        // SI es absoluto: fijar dos veces el mismo valor no duplica nada.
        val base = try { currentSnapshot() } catch (_: Exception) { null }
        val item = SharedInventoryManager.Item(
            code, name, priceCents / 100.0, stock, "", ""
        )
        val snapshot = if (base == null) {
            SharedInventoryManager.Snapshot(
                "INVENTARIO_MAESTRO", "SYNC-$eventId",
                SeneSyncProtocol.dateTimeOf(System.currentTimeMillis()),
                listOf(item), false
            )
        } else {
            val items = base.items.toMutableList()
            val index = findItem(base, code)
            if (index >= 0) {
                val old = items[index]
                items[index] = old.copy(name = name, price = priceCents / 100.0, stock = stock)
            } else {
                items.add(item)
            }
            base.copy(
                fileName = "SYNC-$eventId",
                updated = SeneSyncProtocol.dateTimeOf(System.currentTimeMillis()),
                items = items
            )
        }
        if (!saveSnapshot(snapshot)) return false
        return logCatalog(eventId, code, name, priceCents, category, stock)
    }

    /** Conserva el hecho de catálogo (CAT no cabe en Item; ver doc de clase). */
    private fun logCatalog(
        eventId: String, code: String, name: String?, priceCents: Long?,
        category: String?, stock: Int?
    ): Boolean {
        if (SeneSyncStore.hasInLog(app, SeneSyncStore.LOG_CATALOG, eventId)) return true
        val record = JSONObject()
            .put("eventId", eventId)
            .put("code", code)
            .put("ts", System.currentTimeMillis())
        if (name != null) record.put("name", name)
        if (priceCents != null) record.put("priceCents", priceCents)
        if (category != null) record.put("category", category)
        if (stock != null) record.put("stock", stock)
        return SeneSyncStore.appendLog(app, SeneSyncStore.LOG_CATALOG, record)
    }

    override fun updateCatalog(
        code: String, priceCents: Long?, category: String?, eventId: String
    ): Boolean {
        // MC es absoluto: aplicarlo dos veces deja el mismo precio/categoría.
        val base = try { currentSnapshot() } catch (_: Exception) { null }
        val snapshot = if (base == null) {
            SharedInventoryManager.Snapshot(
                "INVENTARIO_MAESTRO", "SYNC-$eventId",
                SeneSyncProtocol.dateTimeOf(System.currentTimeMillis()),
                listOf(
                    SharedInventoryManager.Item(
                        code, code, (priceCents ?: 0L) / 100.0, 0, "", ""
                    )
                ), false
            )
        } else {
            val items = base.items.toMutableList()
            val index = findItem(base, code)
            if (index >= 0) {
                val old = items[index]
                items[index] = old.copy(
                    price = if (priceCents != null) priceCents / 100.0 else old.price
                )
            } else {
                items.add(
                    SharedInventoryManager.Item(
                        code, code, (priceCents ?: 0L) / 100.0, 0, "", ""
                    )
                )
            }
            base.copy(
                fileName = "SYNC-$eventId",
                updated = SeneSyncProtocol.dateTimeOf(System.currentTimeMillis()),
                items = items
            )
        }
        if (!saveSnapshot(snapshot)) return false
        return logCatalog(eventId, code, null, priceCents, category, null)
    }

    // ---- Ventas, dañados y caja (logs en SeneSyncStore) ----

    override fun recordSale(event: SyncEvent, items: List<Pair<String, Int>>, totalCents: Long): Boolean {
        if (SeneSyncStore.hasInLog(app, SeneSyncStore.LOG_SALES, event.id)) return true
        val record = JSONObject()
            .put("eventId", event.id)
            .put("doc", event.field("D").orEmpty())
            .put("items", items.joinToString(",") { "${it.first}:${it.second}" })
            .put("totalCents", totalCents)
            .put("employeeId", event.field("EMP").orEmpty())
            .put("shift", event.field("TUR").orEmpty())
            .put("ts", event.tsMillis)
        return SeneSyncStore.appendLog(app, SeneSyncStore.LOG_SALES, record)
    }

    override fun recordDamaged(
        event: SyncEvent, code: String, qty: Int, motive: String?, doc: String?
    ): Boolean {
        if (SeneSyncStore.hasInLog(app, SeneSyncStore.LOG_DAMAGED, event.id)) return true
        val record = JSONObject()
            .put("eventId", event.id)
            .put("code", code)
            .put("qty", qty)
            .put("motive", motive.orEmpty())
            .put("doc", doc.orEmpty())
            .put("employeeId", event.field("EMP").orEmpty())
            .put("ts", event.tsMillis)
        return SeneSyncStore.appendLog(app, SeneSyncStore.LOG_DAMAGED, record)
    }

    override fun recordCashOpen(event: SyncEvent, shift: String, initialCents: Long): Boolean {
        if (SeneSyncStore.hasInLog(app, SeneSyncStore.LOG_CASH, event.id)) return true
        val record = JSONObject()
            .put("eventId", event.id)
            .put("kind", "CA")
            .put("shift", shift)
            .put("initialCents", initialCents)
            .put("ts", event.tsMillis)
        return SeneSyncStore.appendLog(app, SeneSyncStore.LOG_CASH, record)
    }

    override fun recordCashClose(
        event: SyncEvent, shift: String, expectedCents: Long, countedCents: Long?
    ): Boolean {
        if (SeneSyncStore.hasInLog(app, SeneSyncStore.LOG_CASH, event.id)) return true
        val record = JSONObject()
            .put("eventId", event.id)
            .put("kind", "CC")
            .put("shift", shift)
            .put("expectedCents", expectedCents)
            .put("ts", event.tsMillis)
        if (countedCents != null) {
            record.put("countedCents", countedCents)
            record.put("differenceCents", countedCents - expectedCents)
        }
        return SeneSyncStore.appendLog(app, SeneSyncStore.LOG_CASH, record)
    }

    // ---- Asistencias (almacén PROVISIONAL en SeneSyncStore) ----

    override fun recordAttendanceIn(
        event: SyncEvent, employeeId: String, date: String, hour: String, shift: String?
    ): Boolean {
        if (SeneSyncStore.hasInLog(app, SeneSyncStore.LOG_ATTENDANCE, event.id)) return true
        // Si ya hay una jornada abierta para el mismo trabajador, día y
        // turno, se guarda este AE como un registro aparte: el módulo de
        // asistencias debe detectar la inconsistencia y pedir que se
        // resuelva, no mezclar dos entradas en un solo registro.
        val record = JSONObject()
            .put("eventId", event.id)
            .put("employeeId", employeeId)
            .put("date", date)
            .put("inHour", hour)
            .put("outHour", "")
            .put("shift", shift.orEmpty())
            .put("status", "EN_CURSO")
            .put("ts", event.tsMillis)
        return SeneSyncStore.appendLog(app, SeneSyncStore.LOG_ATTENDANCE, record)
    }

    override fun recordAttendanceOut(
        event: SyncEvent, employeeId: String, date: String, hour: String, shift: String?, motive: String?
    ): Boolean {
        if (SeneSyncStore.hasInLog(app, SeneSyncStore.LOG_ATTENDANCE, event.id)) return true
        val shiftValue = shift.orEmpty()
        // La salida cierra el mismo registro que abrió su AE: el registro
        // abierto más antiguo de ese trabajador, día y turno.
        val closed = SeneSyncStore.updateLog(app, SeneSyncStore.LOG_ATTENDANCE,
            match = { row ->
                row.optString("employeeId") == employeeId &&
                    row.optString("date") == date &&
                    row.optString("shift") == shiftValue &&
                    row.optString("status") == "EN_CURSO"
            },
            update = { row ->
                row.put("outHour", hour)
                row.put("status", "COMPLETADA")
                row.put("outEventId", event.id)
                if (!motive.isNullOrBlank()) row.put("motive", motive)
            })
        if (closed) return true
        // Sin AE previo: se guarda la salida como registro a resolver.
        // Nunca se inventa una entrada.
        val record = JSONObject()
            .put("eventId", event.id)
            .put("employeeId", employeeId)
            .put("date", date)
            .put("inHour", "")
            .put("outHour", hour)
            .put("shift", shiftValue)
            .put("status", "SALIDA_SIN_ENTRADA")
            .put("motive", motive.orEmpty())
            .put("ts", event.tsMillis)
        return SeneSyncStore.appendLog(app, SeneSyncStore.LOG_ATTENDANCE, record)
    }

    // ---- Nómina (OwnerPayrollStore + logs) ----

    override fun recordLoan(
        event: SyncEvent, employeeId: String, doc: String?, amountCents: Long, motive: String?
    ): Boolean {
        if (SeneSyncStore.hasPayrollMove(app, event.id)) return true
        val date = SeneSyncProtocol.dayOf(event.tsMillis)
        val description = "Préstamo SYNC ${event.id}" +
            (if (!doc.isNullOrBlank()) " · Doc $doc" else "") +
            (if (!motive.isNullOrBlank()) " · $motive" else "")
        val saved = try {
            OwnerPayrollStore.addEntry(app, employeeId, "PRESTAMO", amountCents, description, date)
        } catch (_: Exception) {
            false
        }
        if (!saved) return false
        return SeneSyncStore.markPayrollMove(app, event.id)
    }

    override fun recordLoanPayment(
        event: SyncEvent, employeeId: String, doc: String?, amountCents: Long
    ): Boolean {
        // Provisional: OwnerPayrollStore no tiene tipo de abono y VENTAS no
        // emite AB hoy. El abono queda guardado aquí, ligado al documento D.
        if (SeneSyncStore.hasInLog(app, SeneSyncStore.LOG_LOAN_PAYMENTS, event.id)) return true
        val record = JSONObject()
            .put("eventId", event.id)
            .put("employeeId", employeeId)
            .put("doc", doc.orEmpty())
            .put("amountCents", amountCents)
            .put("date", SeneSyncProtocol.dayOf(event.tsMillis))
            .put("ts", event.tsMillis)
        return SeneSyncStore.appendLog(app, SeneSyncStore.LOG_LOAN_PAYMENTS, record)
    }

    override fun recordConsumption(
        event: SyncEvent, employeeId: String, doc: String?, code: String, qty: Int, amountCents: Long
    ): Boolean {
        if (SeneSyncStore.hasPayrollMove(app, event.id)) return true
        val date = SeneSyncProtocol.dayOf(event.tsMillis)
        val description = "Consumo SYNC ${event.id} · $code x$qty" +
            (if (!doc.isNullOrBlank()) " · Doc $doc" else "")
        val saved = try {
            OwnerPayrollStore.addEntry(app, employeeId, "CONSUMO", amountCents, description, date)
        } catch (_: Exception) {
            false
        }
        if (!saved) return false
        return SeneSyncStore.markPayrollMove(app, event.id)
    }

    override fun recordPayrollPayment(
        event: SyncEvent, employeeId: String, period: String, netCents: Long
    ): Boolean {
        if (SeneSyncStore.hasInLog(app, SeneSyncStore.LOG_PAYROLL_PAYMENTS, event.id)) return true
        val record = JSONObject()
            .put("eventId", event.id)
            .put("employeeId", employeeId)
            .put("period", period)
            .put("netCents", netCents)
            .put("date", SeneSyncProtocol.dayOf(event.tsMillis))
            .put("ts", event.tsMillis)
        if (!SeneSyncStore.appendLog(app, SeneSyncStore.LOG_PAYROLL_PAYMENTS, record)) return false
        // Si ya existe una nómina local para ese trabajador y periodo sin
        // pagar, se marca PAGADA con el neto recibido. Los préstamos y
        // consumos del periodo quedan liquidados con este pago: no se
        // vuelven a descontar (no se toca createOrGetPayroll aquí).
        return try {
            val payroll = OwnerPayrollStore.payrolls(app, employeeId)
                .firstOrNull { it.period == period && it.status != "PAGADA" }
            if (payroll != null) OwnerPayrollStore.markPaid(app, payroll.id, netCents) else true
        } catch (_: Exception) {
            true
        }
    }
}
