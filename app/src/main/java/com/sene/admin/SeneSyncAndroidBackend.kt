package com.sene.admin

import android.content.Context
import com.sene.admin.SeneSyncProtocol.SyncEvent
import org.json.JSONArray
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
 * - Asistencias (AE/AS): AttendanceStore (attendance_days en
 *   sene_admin_payroll_v1), el almacén real del módulo de asistencias:
 *   panel, retardos, faltas y nómina leen de ahí. El log provisional de
 *   SeneSyncStore solo queda como rastro crudo y se migra una sola vez
 *   a attendance_days la primera vez que se usa AttendanceStore.
 * - Préstamos (PR, orden del dueño 2026-12-02 00:37 CST): ya NO se
 *   descuentan al llegar. Se guardan como solicitud pendiente en
 *   OwnerPayrollStore (REQUESTS, tipo PRESTAMO, estado PENDING) y el
 *   patrón los autoriza o rechaza en "Solicitudes de trabajadores".
 *   Solo al autorizar se crea el descuento (y se revisa el tope del
 *   50% con lo ganado hasta ese momento). El rechazo no descuenta nada.
 *   El dinero tampoco sale al pedirlo: lo entrega VENTAS al recibir la
 *   autorización (R=S); si se rechaza, no sale nada (corrección del
 *   dueño 2026-12-02 00:48 CST). SeneAdmin no maneja la caja: el
 *   efectivo está solo en VENTAS, aquí no hay ningún movimiento de caja
 *   por préstamos. Lo único de caja que se guarda es el ÚLTIMO SALDO
 *   que VENTAS manda en los eventos (campo CAJ, decisión del dueño
 *   2026-12-02 00:56 CST): solo para revisar si la caja alcanza antes
 *   de autorizar; si no alcanza, no se autoriza (recordCashBalance).
 * - Consumos (CO, orden del dueño 2026-12-02 11:09 CST, igual que el
 *   préstamo): ya NO se descuentan al llegar ni se baja la existencia.
 *   Se guardan como solicitud pendiente en OwnerPayrollStore (REQUESTS,
 *   tipo CONSUMO, estado PENDING) y el patrón los autoriza o rechaza en
 *   "Solicitudes de trabajadores". Solo al autorizar se crea el
 *   descuento en la nómina y se baja la existencia del producto (y se
 *   revisa el tope del 50% con lo ganado hasta ese momento). El rechazo
 *   no descuenta nada ni baja nada. Un consumo es producto, no dinero
 *   de caja: al autorizarlo NO se revisa la caja.
 * - Entrega confirmada (PR/CO con ENT=1, M18): levanta el bloqueo de
 *   nómina/reserva de caja de esa autorización (ver OwnerPayrollStore).
 * - Perfil de trabajador (TR): crea o actualiza el perfil en
 *   OwnerPayrollStore (nombre, teléfono, sueldo, día de pago, días
 *   laborales, horas, fecha de creación y puesto). Sin reactivar perfiles
 *   dados de baja (igual que importProfile con los reportes).
 * - Producto eliminado (PE): quita el producto del inventario local
 *   (InventoryLocalStore). Si no existe, no hace nada y el evento se
 *   confirma igual.
 * - Pago de nómina (NP): registro en SeneSyncStore; la nómina local para
 *   ese trabajador y periodo se CREA si no existe (createOrGetPayroll) y
 *   se marca PAGADA con el neto recibido. El desglose (bruto, faltas,
 *   préstamos) se calcula en local con los datos que ya hay.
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

    /**
     * A2: crea la ficha de un producto que SeneAdmin no conocía, con
     * los datos que viajen o provisional visible. No pisa una ficha
     * real: solo completa nombre/precio de una provisional. Idempotente.
     */
    override fun ensureProduct(
        code: String, name: String?, priceCents: Long?, category: String?, eventId: String
    ): Boolean {
        if (code.isBlank()) return false
        val base = try { currentSnapshot() } catch (_: Exception) { null }
        val cleanName = name?.trim().orEmpty()
        val provisionalName = "Producto $code (sin ficha)"
        if (base == null) {
            val item = SharedInventoryManager.Item(
                code, cleanName.ifBlank { provisionalName },
                (priceCents ?: 0L).coerceAtLeast(0L) / 100.0, 0, "", ""
            )
            val snapshot = SharedInventoryManager.Snapshot(
                "INVENTARIO_MAESTRO", "SYNC-$eventId",
                SeneSyncProtocol.dateTimeOf(System.currentTimeMillis()),
                listOf(item), false
            )
            if (!saveSnapshot(snapshot)) return false
            return logCatalog(eventId, code, item.name, priceCents, category, 0)
        }
        val index = findItem(base, code)
        if (index >= 0) {
            val old = base.items[index]
            val wasProvisional = old.name == provisionalName || old.name == code
            val newName = if (wasProvisional && cleanName.isNotBlank()) cleanName else old.name
            val newPrice = if (old.price <= 0.0 && (priceCents ?: 0L) > 0L) {
                priceCents!! / 100.0
            } else old.price
            if (newName == old.name && newPrice == old.price) return true
            val items = base.items.toMutableList()
            items[index] = old.copy(name = newName, price = newPrice)
            val next = base.copy(
                fileName = "SYNC-$eventId",
                updated = SeneSyncProtocol.dateTimeOf(System.currentTimeMillis()),
                items = items
            )
            if (!saveSnapshot(next)) return false
            return logCatalog(eventId, code, newName, priceCents, category, old.stock)
        }
        val item = SharedInventoryManager.Item(
            code, cleanName.ifBlank { provisionalName },
            (priceCents ?: 0L).coerceAtLeast(0L) / 100.0, 0, "", ""
        )
        val next = base.copy(
            fileName = "SYNC-$eventId",
            updated = SeneSyncProtocol.dateTimeOf(System.currentTimeMillis()),
            items = base.items + item
        )
        if (!saveSnapshot(next)) return false
        return logCatalog(eventId, code, item.name, priceCents, category, 0)
    }

    override fun adjustStock(code: String, delta: Int, eventId: String): Boolean {
        if (SeneSyncStore.hasStockEffect(app, eventId, code)) return true
        val snapshot = try { currentSnapshot() } catch (_: Exception) { null } ?: return false
        val index = findItem(snapshot, code)
        if (index < 0) return false
        val items = snapshot.items.toMutableList()
        val old = items[index]
        // M5 (auditoría 2026-12-27): el stock puede quedar negativo y
        // así se guarda y se muestra, como diferencia por revisar.
        // Recortarlo a 0 escondía faltantes reales.
        items[index] = old.copy(stock = old.stock + delta)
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

    /**
     * PE: quita el producto del inventario local. Si no hay inventario o
     * el producto no está, no hace nada y devuelve true (el evento se
     * confirma y no bloquea el paquete). Quitar dos veces deja lo mismo.
     */
    /**
     * Foto de producto (2026-12-27): guarda el FOTO ya validado en el
     * Item local. Invalida/enorme = se ignora y queda la anterior;
     * FOTO=-/0 la quita; sin producto o sin inventario no hace nada.
     * Siempre true: la foto nunca atora el sync ni tumba el evento que
     * la trajo (precio/stock ya se aplicaron). Idempotente: la misma
     * foto no reescribe la copia ni mete historial nuevo.
     */
    override fun applyProductPhoto(code: String, rawFoto: String, eventId: String): Boolean {
        return try {
            val base = currentSnapshot() ?: return true
            val index = findItem(base, code)
            if (index < 0) return true
            val old = base.items[index]
            val nextPhoto = ProductPhoto.resolve(rawFoto, old.photoBase64)
            if (nextPhoto == old.photoBase64) return true
            val items = base.items.toMutableList()
            items[index] = old.copy(photoBase64 = nextPhoto)
            saveSnapshot(base.copy(
                fileName = "SYNC-$eventId",
                updated = SeneSyncProtocol.dateTimeOf(System.currentTimeMillis()),
                items = items
            ))
            true
        } catch (_: Exception) {
            true
        }
    }

    override fun deleteProduct(code: String, eventId: String): Boolean {
        val base = try { currentSnapshot() } catch (_: Exception) { null } ?: return true
        val index = findItem(base, code)
        if (index < 0) return true
        val items = base.items.toMutableList()
        items.removeAt(index)
        val next = base.copy(
            fileName = "SYNC-$eventId",
            updated = SeneSyncProtocol.dateTimeOf(System.currentTimeMillis()),
            items = items
        )
        return saveSnapshot(next)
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
        // A1: detalle de venta libre (monto ya incluido en
        // totalCents). Formato de VENTAS: LIB1..LIBn
        // nombre~centavos; se guarda cada renglón (freeItems) y el
        // resumen en freeName/freeCents para mostrarlo en el tablero.
        // Legado: LIB/LIBNOM, o ticket solo libre sin detalle.
        val freeItems = event.freeSaleItems()
        val freeCents = if (freeItems.isNotEmpty()) freeItems.sumOf { it.second }
            else event.money("LIB")
                ?: if (items.isNotEmpty() && items.all { event.isFreeSaleCode(it.first) }) {
                    totalCents
                } else null
        if (freeCents != null) {
            record.put("freeCents", freeCents)
            record.put(
                "freeName",
                if (freeItems.isNotEmpty()) freeItems.joinToString(", ") { it.first }
                else event.field("LIBNOM")?.ifBlank { null } ?: "VENTA LIBRE"
            )
            if (freeItems.isNotEmpty()) {
                val detail = JSONArray()
                freeItems.forEach { (name, cents) ->
                    detail.put(JSONObject().put("name", name).put("cents", cents))
                }
                record.put("freeItems", detail)
            }
        }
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

    /** IE con PAG (F-29): anota el pago al proveedor en el historial de caja. */
    override fun recordProviderPayment(
        event: SyncEvent, code: String, qty: Int, amountCents: Long
    ): Boolean {
        if (SeneSyncStore.hasInLog(app, SeneSyncStore.LOG_CASH, event.id)) return true
        val record = JSONObject()
            .put("eventId", event.id)
            .put("kind", "PAG")
            .put("code", code)
            .put("qty", qty)
            .put("amountCents", amountCents)
            .put("employeeId", event.field("EMP").orEmpty())
            .put("ts", event.tsMillis)
        return SeneSyncStore.appendLog(app, SeneSyncStore.LOG_CASH, record)
    }

    /**
     * Saldo de caja (CAJ, decisión del dueño 2026-12-02 00:56 CST):
     * SeneAdmin no tiene almacén de caja ni mueve efectivo; solo
     * recuerda el último saldo que mandó VENTAS en los eventos [EC],
     * para revisar antes de autorizar un préstamo. Se guarda en
     * SeneSyncStore con su TS: solo se actualiza si el evento es más
     * nuevo que el saldo guardado, así un paquete viejo re-entregado
     * no pisa un saldo más nuevo.
     */
    override fun recordCashBalance(balanceCents: Long, tsMillis: Long): Boolean {
        return try {
            // La muestra alimenta la vista de caja por fecha (2026-12-03):
            // el último CAJ de cada día es el "Actual" de ese día. Si no se
            // pudo guardar la muestra, el último saldo sigue guardándose.
            try { SeneSyncStore.recordCashSample(app, balanceCents, tsMillis) } catch (_: Exception) { }
            SeneSyncStore.recordCashBalance(app, balanceCents, tsMillis)
        } catch (_: Exception) {
            // El saldo es solo un dato para avisar: si no se pudo
            // guardar, el evento sigue su camino y la autorización
            // pedirá el dato de nuevo (quedará como "todavía no llegó").
            true
        }
    }

    // ---- Asistencias (AttendanceStore: attendance_days) ----

    override fun recordAttendanceIn(
        event: SyncEvent, employeeId: String, date: String, hour: String, shift: String?,
        // Retardo TAR del evento AE (auditoría 2026-12-07 M5): si viene
        // (> 0) se guarda tal cual en Asistencias; si no viene, el
        // núcleo lo recalcula con el horario local. Sin valor por
        // defecto aquí: Kotlin no permite valores por defecto en una
        // función override; el valor por defecto (= 0) vive en la
        // interfaz SeneSyncBackend (SeneSyncApplier.kt).
        lateMinutes: Int
    ): Boolean {
        // La entrada se guarda en attendance_days (AttendanceStore): el
        // módulo de asistencias ya no es provisional. Si ya hay una
        // jornada abierta, AttendanceCore crea el turno aparte y marca
        // ambos como inconsistentes para que el panel pida resolverlos.
        return try {
            AttendanceStore.applySyncIn(app, event.id, employeeId, date, hour, shift.orEmpty(), lateMinutes)
        } catch (_: Exception) {
            false
        }
    }

    override fun recordAttendanceOut(
        event: SyncEvent, employeeId: String, date: String, hour: String, shift: String?, motive: String?
    ): Boolean {
        // La salida cierra el mismo registro que abrió su AE en
        // attendance_days; sin AE previo queda como salida sin entrada.
        // Nunca se inventa una entrada.
        return try {
            AttendanceStore.applySyncOut(app, event.id, employeeId, date, hour, shift.orEmpty(), motive)
        } catch (_: Exception) {
            false
        }
    }

    // ---- Nómina (OwnerPayrollStore + logs) ----

    /**
     * Tope 50% de préstamos y consumos (2026-12-01): consulta el devengado
     * hasta ahora en OwnerPayrollStore, por minutos realmente trabajados
     * (igual que VENTAS). La nómina al pagar sigue con su propio devengado.
     * Si no hay perfil, si el perfil está incompleto o si no se puede
     * calcular, no se aplica (false): VENTAS no debió mandar el
     * préstamo/consumo y el evento queda en ERROR para reintentarse cuando
     * el perfil y la asistencia ya estén en SeneAdmin.
     */
    override fun canTakeLoanOrConsumption(employeeId: String, amountCents: Long, eventDate: String): Boolean {
        return try {
            OwnerPayrollStore.canTakeLoanOrConsumptionNow(app, employeeId, amountCents, eventDate)
        } catch (_: Exception) {
            false
        }
    }

    /**
     * PR (orden del dueño 2026-12-02 00:37 CST): el préstamo NO se
     * descuenta al llegar. Se guarda como solicitud pendiente en
     * OwnerPayrollStore (id = id del evento) para que el patrón lo
     * autorice o lo rechace en "Solicitudes de trabajadores". Solo al
     * autorizar se crea el descuento (decideLocalRequest).
     *
     * No se marca el movimiento de nómina (markPayrollMove) al guardar
     * la solicitud: esa marca significa "el descuento ya existe", y la
     * usa el cruce F-18 (finishApprovedRequest y el reintento de
     * recordLoan) para no crear el descuento dos veces. Si se marcara
     * ahora, al autorizar se saltaría la creación del descuento y el
     * préstamo nunca se descontaría. La marca se pone al autorizar,
     * después de crear el descuento.
     */
    override fun recordLoan(
        event: SyncEvent, employeeId: String, doc: String?, amountCents: Long, motive: String?
    ): Boolean {
        // Corrección al rebasar a 64d3fe72: un préstamo viejo ya
        // descontado directo (id al azar, no el id del evento) también
        // deja la marca del movimiento; si el servidor lo vuelve a
        // mandar, se confirma sin crear otra solicitud pendiente.
        if (SeneSyncStore.hasPayrollMove(app, event.id)) return true
        // F-18: este préstamo ya se descontó (por la vía vieja directa o
        // por una autorización): la solicitud aprobada crea el movimiento
        // con el id del evento sync o el id del registro D de VENTAS.
        // Se marca el evento como aplicado para que no se reintente.
        if (OwnerPayrollStore.entries(app, employeeId).any { it.id == event.id || (!doc.isNullOrBlank() && it.id == doc) }) {
            return SeneSyncStore.markPayrollMove(app, event.id)
        }
        // Ya estaba guardada: si ya se decidió, no se crea nada más.
        // Un rechazo anterior no descuenta y el evento se confirma para
        // que el servidor no lo vuelva a mandar. Una autorización
        // anterior ya creó el descuento (lo cubre el chequeo de arriba);
        // si no hay descuento visible, se confirma igual sin inventar
        // ninguno: el faltante se ve en Nómina.
        val existing = OwnerPayrollStore.requests(app).firstOrNull { it.id == event.id }
        if (existing != null && existing.status != "PENDING") return true
        // A6: este mismo préstamo ya llegó por una orden SENE-ORDER|1
        // (mismo docId): no se crea una segunda solicitud para el
        // mismo préstamo, o se descontaría dos veces.
        if (!doc.isNullOrBlank() && OwnerPayrollStore.requests(app).any { it.docId == doc && it.type == "PRESTAMO" }) return true
        val date = SeneSyncProtocol.dayOf(event.tsMillis)
        // La descripción visible no lleva códigos internos (auditoría,
        // hallazgo 14): el código del evento se guarda aparte, en el id
        // de la solicitud, no en el texto que ve el dueño.
        val description = "Préstamo · " + OwnerPayrollStore.money(amountCents) +
            (if (!motive.isNullOrBlank()) " · $motive" else "")
        return try {
            OwnerPayrollStore.createLoanRequestFromSync(app, event.id, employeeId, date, amountCents, description, doc.orEmpty())
        } catch (_: Exception) {
            false
        }
    }

    /** M18: VENTAS ya entregó lo autorizado (ENT=1, D): se levanta el bloqueo. */
    override fun confirmDecisionDelivered(
        event: SyncEvent, employeeId: String, doc: String
    ): Boolean {
        return try {
            OwnerPayrollStore.confirmDecisionDelivered(app, employeeId, doc)
        } catch (_: Exception) {
            false
        }
    }

    /**
     * CO (orden del dueño 2026-12-02 11:09 CST, igual que el préstamo):
     * el consumo NO se descuenta al llegar ni se baja la existencia.
     * Se guarda como solicitud pendiente en OwnerPayrollStore (id = id
     * del evento, con el código del producto y la cantidad) para que el
     * patrón lo autorice o lo rechace en "Solicitudes de trabajadores".
     * Solo al autorizar se crea el descuento y se baja la existencia
     * (decideLocalRequest → finishLocalApproval).
     *
     * No se marca el movimiento de nómina (markPayrollMove) al guardar
     * la solicitud: esa marca significa "el descuento ya existe", y la
     * usa el cruce F-18 para no crear el descuento dos veces. La marca
     * se pone al autorizar, después de crear el descuento.
     */
    override fun recordConsumption(
        event: SyncEvent, employeeId: String, doc: String?, code: String, qty: Int, amountCents: Long
    ): Boolean {
        // Un consumo viejo ya descontado directo (id al azar, no el id
        // del evento) deja la marca del movimiento; si el servidor lo
        // vuelve a mandar, se confirma sin crear otra solicitud.
        if (SeneSyncStore.hasPayrollMove(app, event.id)) return true
        // F-18: este consumo ya se descontó (por la vía vieja directa o
        // por una autorización): la solicitud aprobada crea el
        // descuento con el id del evento sync o el id del registro D
        // de VENTAS. Se marca el evento como aplicado para que no se
        // reintente.
        if (OwnerPayrollStore.entries(app, employeeId).any { it.id == event.id || (!doc.isNullOrBlank() && it.id == doc) }) {
            return SeneSyncStore.markPayrollMove(app, event.id)
        }
        // Ya estaba guardada: si ya se decidió, no se crea nada más.
        // Un rechazo anterior no descuenta ni baja nada y el evento se
        // confirma para que el servidor no lo vuelva a mandar. Una
        // autorización anterior ya creó el descuento (lo cubre el
        // chequeo de arriba); si no hay descuento visible, se confirma
        // igual sin inventar ninguno: el faltante se ve en Nómina.
        val existing = OwnerPayrollStore.requests(app).firstOrNull { it.id == event.id }
        if (existing != null && existing.status != "PENDING") return true
        // A6: este mismo consumo ya llegó por una orden SENE-ORDER|1
        // (mismo docId): no se crea una segunda solicitud para el
        // mismo consumo, o se descontaría dos veces.
        if (!doc.isNullOrBlank() && OwnerPayrollStore.requests(app).any { it.docId == doc && it.type == "CONSUMO" }) return true
        val date = SeneSyncProtocol.dayOf(event.tsMillis)
        // La descripción visible no lleva códigos internos (auditoría,
        // hallazgo 14): el código del evento se guarda aparte, en el
        // código del producto de la solicitud, no solo en el texto.
        // M24: si el producto todavía no se conoce en este teléfono,
        // la solicitud se guarda igual y se marca, para que el patrón
        // la pueda decidir en vez de que el consumo quede atascado
        // sin aviso.
        val knownProduct = try { productExists(code) } catch (_: Exception) { false }
        val description = "Consumo · $code x$qty · " + OwnerPayrollStore.money(amountCents) +
            (if (!knownProduct) " · Producto no encontrado en este teléfono" else "")
        return try {
            OwnerPayrollStore.createConsumptionRequestFromSync(
                app, event.id, employeeId, date, amountCents, description, doc.orEmpty(), code, qty
            )
        } catch (_: Exception) {
            false
        }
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
        // El pago queda anotado en el log. La nómina local para ese
        // trabajador y periodo se CREA si no existe (la de ese periodo,
        // aunque sea una semana cerrada) y se marca PAGADA con el neto
        // recibido. Los préstamos y consumos del periodo quedan
        // liquidados con este pago: no se vuelven a descontar.
        // Si el perfil todavía no llegó (el TR viene después), el pago ya
        // quedó anotado y la nómina se crea al abrir Nómina.
        // B11: markPaid ya no tiene restricción de día de pago
        // (decisión del dueño 2026-12-06): una nómina pendiente se
        // puede pagar cualquier día.
        try {
            val existing = OwnerPayrollStore.payrolls(app, employeeId)
                .firstOrNull { it.period == period }
            if (existing?.status == "PAGADA") return true
            val created = if (existing == null) {
                try {
                    OwnerPayrollStore.createOrGetPayrollForPeriod(app, employeeId, period)
                } catch (_: Exception) {
                    null
                }
            } else null
            val target = existing ?: created?.takeIf { it.period == period }
            if (target != null) {
                try {
                    OwnerPayrollStore.markPaid(app, target.id, netCents, fromSync = true)
                } catch (_: Exception) {
                }
            }
        } catch (_: Exception) {
        }
        return true
    }

    override fun recordWorkerProfile(
        event: SyncEvent, employeeId: String, name: String, phone: String?,
        salaryCents: Long, payDay: String, workDays: String, hours: Int,
        createdAt: String, position: String?, active: Boolean?
    ): Boolean {
        // Un perfil dado de baja por el dueño nunca resucita por sync
        // (igual que importProfile con los reportes).
        if (OwnerPayrollStore.isDeletedProfile(app, employeeId)) return true
        val old = try {
            OwnerPayrollStore.profile(app, employeeId)
        } catch (_: Exception) {
            null
        }
        // Los campos que el evento no trae (vacíos) conservan lo que ya
        // había; el TR es una actualización, no un borrado.
        val profile = OwnerPayrollStore.Profile(
            employeeId,
            name.ifBlank { old?.name ?: employeeId },
            phone ?: old?.phone.orEmpty(),
            salaryCents,
            payDay.ifBlank { old?.payDay.orEmpty() },
            workDays.ifBlank { old?.workDays.orEmpty() },
            hours,
            createdAt.ifBlank { old?.createdAt.orEmpty() },
            old?.firstShiftAt.orEmpty(),
            position ?: old?.puesto.orEmpty(),
            // ACT (decisión del dueño 2026-12-02): si el TR no lo trae,
            // se conserva lo que había; los perfiles viejos son activos.
            active ?: old?.active ?: true
        )
        return try {
            OwnerPayrollStore.upsertProfile(app, profile)
        } catch (_: Exception) {
            false
        }
    }
}
