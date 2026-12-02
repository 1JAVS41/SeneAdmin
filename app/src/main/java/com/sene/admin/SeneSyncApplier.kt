package com.sene.admin

import com.sene.admin.SeneSyncProtocol.SyncEvent
import com.sene.admin.SeneSyncProtocol.SyncPackage

/**
 * Receptor [SYNC] — aplicador idempotente de eventos [EC].
 *
 * Reglas (protocolo §7–§8, diccionario §8):
 * - Cada evento se procesa una sola vez por su ID. Si ya se aplicó, se
 *   salta SIN duplicar y cuenta como OK.
 * - Si un evento falla (inválido o no se pudo guardar), va a ERROR y el
 *   cursor no avanza: el servidor lo vuelve a entregar y se reintenta.
 * - Solo los eventos realmente guardados van en OK del ACK.
 * - Préstamo (PR) y consumo (CO): solo se aplican si caben en la mitad
 *   de lo que el trabajador lleva ganado hasta ahora (tope 50% del
 *   devengado, 2026-12-01). Si no caben, quedan en ERROR, no se guarda
 *   nada (el consumo tampoco baja existencias) y no se confirman.
 *
 * Para que esto se pueda probar sin teléfono, los efectos sobre los
 * almacenes viven detrás de [SeneSyncBackend] y los IDs ya aplicados detrás
 * de [SeneSyncAppliedIds]. Cada método del backend recibe el ID del evento
 * y debe ser idempotente para ese ID: si el efecto ya quedó guardado, no lo
 * duplica y devuelve true. Así un reintento tras un fallo a mitad de evento
 * no duplica ventas, préstamos ni asistencias.
 */
interface SeneSyncBackend {

    /** True si el producto existe en el inventario local. */
    fun productExists(code: String): Boolean

    /**
     * Suma (delta > 0) o resta (delta < 0) existencias. Nunca deja el stock
     * en negativo: si el descuento supera la existencia, queda en 0.
     * False si el producto no existe (el evento queda en ERROR).
     */
    fun adjustStock(code: String, delta: Int, eventId: String): Boolean

    /** SI: fija la existencia y crea el producto si no existe. */
    fun setStock(code: String, name: String, priceCents: Long, category: String, stock: Int, eventId: String): Boolean

    /** MC: actualiza precio y/o categoría; crea el producto si no existe. */
    fun updateCatalog(code: String, priceCents: Long?, category: String?, eventId: String): Boolean

    /**
     * PE: quita el producto del inventario local. Si el producto no
     * existe, no hace nada y devuelve true (el evento no va a ERROR ni
     * bloquea el paquete). Implementación por defecto: sin efecto (los
     * backends de pruebas no guardan inventario real); el backend real
     * de Android lo sobrescribe.
     */
    fun deleteProduct(code: String, eventId: String): Boolean = true

    /** V: registra la venta (documento D, productos, total, vendedor, turno). */
    fun recordSale(event: SyncEvent, items: List<Pair<String, Int>>, totalCents: Long): Boolean

    /** PD: anota el producto dañado en el historial (el stock ya se bajó). */
    fun recordDamaged(event: SyncEvent, code: String, qty: Int, motive: String?, doc: String?): Boolean

    /** CA: guarda la apertura de caja del turno. */
    fun recordCashOpen(event: SyncEvent, shift: String, initialCents: Long): Boolean

    /** CC: guarda el cierre de caja del turno (CON puede ser null). */
    fun recordCashClose(event: SyncEvent, shift: String, expectedCents: Long, countedCents: Long?): Boolean

    /**
     * IE con PAG (F-29): anota el pago al proveedor en el historial de
     * caja. Implementación por defecto: sin efecto (los backends de
     * pruebas no lo guardan); el backend real de Android lo sobrescribe.
     * Es idempotente por ID de evento, como los demás registros.
     */
    fun recordProviderPayment(event: SyncEvent, code: String, qty: Int, amountCents: Long): Boolean = true

    /** AE: abre un registro de asistencia (estado EN CURSO). */
    fun recordAttendanceIn(event: SyncEvent, employeeId: String, date: String, hour: String, shift: String?): Boolean

    /**
     * AS: cierra el mismo registro que abrió su AE. Si no hay AE previo, se
     * guarda la salida como registro a resolver (SALIDA_SIN_ENTRADA): nunca
     * se inventa una entrada.
     */
    fun recordAttendanceOut(event: SyncEvent, employeeId: String, date: String, hour: String, shift: String?, motive: String?): Boolean

    /** PR: guarda el préstamo ligado al trabajador y al documento D. */
    fun recordLoan(event: SyncEvent, employeeId: String, doc: String?, amountCents: Long, motive: String?): Boolean

    /** AB: guarda el abono al préstamo D del trabajador. */
    fun recordLoanPayment(event: SyncEvent, employeeId: String, doc: String?, amountCents: Long): Boolean

    /** CO: guarda el consumo ligado al trabajador y al documento D. */
    fun recordConsumption(event: SyncEvent, employeeId: String, doc: String?, code: String, qty: Int, amountCents: Long): Boolean

    /**
     * Tope 50% de préstamos y consumos (2026-12-01): true si el trabajador
     * puede tomar `amountCents` en préstamo o consumo a la fecha del
     * evento (día "yyyy-MM-dd"): cabe en la mitad de lo que lleva ganado
     * hasta ahora menos lo ya tomado en el periodo. Por defecto true: los
     * backends que no conocen la nómina no bloquean nada; el backend real
     * de Android lo cumple consultando OwnerPayrollStore.
     */
    fun canTakeLoanOrConsumption(employeeId: String, amountCents: Long, eventDate: String): Boolean = true

    /**
     * NP: registra el pago del periodo. Los préstamos y consumos del periodo
     * quedan liquidados con este pago: no se vuelven a descontar.
     */
    fun recordPayrollPayment(event: SyncEvent, employeeId: String, period: String, netCents: Long): Boolean

    /**
     * TR: crea o actualiza el perfil del trabajador en OwnerPayrollStore.
     * El teléfono y el puesto pueden venir vacíos (son opcionales en el
     * formulario de VENTAS). Es idempotente: aplicar el mismo perfil dos
     * veces deja los mismos datos.
     */
    fun recordWorkerProfile(
        event: SyncEvent, employeeId: String, name: String, phone: String?,
        salaryCents: Long, payDay: String, workDays: String, hours: Int,
        createdAt: String, position: String?, active: Boolean? = null
    ): Boolean
}

/** IDs de evento ya aplicados, guardados de forma persistente. */
interface SeneSyncAppliedIds {
    fun hasApplied(eventId: String): Boolean
    fun markApplied(eventId: String): Boolean
}

data class ApplyOutcome(
    val ok: List<String>,
    val errors: List<String>,
    /** Eventos que ya estaban aplicados y se saltaron sin duplicar. */
    val skipped: List<String>,
    /** Motivo sencillo del primer evento que falló, o null si ninguno falló. */
    val firstError: String? = null
)

object SeneSyncApplier {

    /** Aplica un paquete completo, en orden, y devuelve qué se guardó. */
    fun apply(pkg: SyncPackage, backend: SeneSyncBackend, applied: SeneSyncAppliedIds): ApplyOutcome {
        val ok = mutableListOf<String>()
        val errors = mutableListOf<String>()
        val skipped = mutableListOf<String>()
        var firstError: String? = null
        for (event in pkg.events) {
            if (applied.hasApplied(event.id)) {
                skipped.add(event.id)
                ok.add(event.id)
                continue
            }
            val saved = try {
                applyOne(event, backend)
            } catch (_: Exception) {
                false
            }
            if (saved) {
                // La marca se escribe DESPUÉS de guardar: si el teléfono se
                // apaga a mitad del evento, el reintento lo vuelve a aplicar
                // y cada efecto del backend es idempotente por ID de evento.
                if (applied.markApplied(event.id)) {
                    ok.add(event.id)
                } else {
                    errors.add(event.id)
                }
            } else {
                errors.add(event.id)
                if (firstError == null) {
                    val problem = SeneSyncProtocol.validate(event)
                    firstError = if (problem != null) "${plainTypeName(event.type)}: $problem"
                        else capProblem(event, backend) ?: "${plainTypeName(event.type)}: no se pudo guardar."
                }
            }
        }
        return ApplyOutcome(ok, errors, skipped, firstError)
    }

    /** Nombre sencillo del tipo de evento, para avisar en el tablero sin códigos. */
    private fun plainTypeName(type: String): String = when (type) {
        "V" -> "Venta"
        "IE" -> "Entrada de inventario"
        "IS" -> "Salida de inventario"
        "SI" -> "Alta de producto"
        "MC" -> "Cambio de producto"
        "PD" -> "Producto dañado"
        "PE" -> "Producto eliminado"
        "CA" -> "Apertura de caja"
        "CC" -> "Cierre de caja"
        "AE" -> "Entrada de trabajador"
        "AS" -> "Salida de trabajador"
        "PR" -> "Préstamo"
        "AB" -> "Abono de préstamo"
        "CO" -> "Consumo"
        "NP" -> "Pago de nómina"
        "TR" -> "Perfil de trabajador"
        else -> "Evento"
    }

    /**
     * Motivo sencillo cuando un PR/CO se rechaza por el tope del 50% de lo
     * ganado. Null si el rechazo fue por otra cosa (entonces el mensaje es
     * el genérico "no se pudo guardar").
     */
    private fun capProblem(event: SyncEvent, backend: SeneSyncBackend): String? {
        if (event.type != "PR" && event.type != "CO") return null
        val amount = event.money("IMP") ?: return null
        val employeeId = event.field("EMP") ?: return null
        return try {
            if (backend.canTakeLoanOrConsumption(employeeId, amount, SeneSyncProtocol.dayOf(event.tsMillis))) null
            else "${plainTypeName(event.type)}: supera la mitad de lo que lleva ganado hasta ahora."
        } catch (_: Exception) {
            null
        }
    }

    /** Valida y aplica un solo evento. False si no se pudo guardar. */
    fun applyOne(event: SyncEvent, backend: SeneSyncBackend): Boolean {
        val problem = SeneSyncProtocol.validate(event)
        if (problem != null) return false
        return try {
            when (event.type) {
                "V" -> applySale(event, backend)
                "IE" -> applyInventoryIn(event, backend)
                "IS" -> applyStockMove(event, backend, -1)
                "SI" -> backend.setStock(
                    code = event.field("P")!!,
                    name = event.field("NOM")?.ifBlank { null } ?: event.field("P")!!,
                    priceCents = event.money("PRC") ?: 0L,
                    category = event.field("CAT").orEmpty(),
                    stock = event.intField("STOCK") ?: 0,
                    eventId = event.id
                )
                "MC" -> backend.updateCatalog(
                    code = event.field("P")!!,
                    priceCents = event.money("PRC"),
                    category = event.field("CAT"),
                    eventId = event.id
                )
                "PD" -> applyDamaged(event, backend)
                // PE: quita el producto del inventario local. Si no
                // existe, el backend devuelve true y el evento se
                // confirma (no va a ERROR ni bloquea el paquete).
                "PE" -> backend.deleteProduct(code = event.field("P")!!, eventId = event.id)
                "CA" -> backend.recordCashOpen(event, event.field("TUR")!!, event.money("INI") ?: 0L)
                "CC" -> backend.recordCashClose(
                    event, event.field("TUR")!!, event.money("ESP") ?: 0L, event.money("CON")
                )
                "AE" -> backend.recordAttendanceIn(
                    event, event.field("EMP")!!, SeneSyncProtocol.dayOf(event.tsMillis),
                    event.field("H")!!, event.field("TUR")
                )
                "AS" -> backend.recordAttendanceOut(
                    event, event.field("EMP")!!, SeneSyncProtocol.dayOf(event.tsMillis),
                    event.field("H")!!, event.field("TUR"), event.field("MOT")
                )
                "PR" -> applyLoan(event, backend)
                "AB" -> backend.recordLoanPayment(
                    event, event.field("EMP")!!, event.field("D"), event.money("IMP") ?: 0L
                )
                "CO" -> applyConsumption(event, backend)
                "NP" -> backend.recordPayrollPayment(
                    event, event.field("EMP")!!, event.field("PER")!!, event.money("NET") ?: 0L
                )
                "TR" -> backend.recordWorkerProfile(
                    event, event.field("EMP")!!, event.field("NOM")!!,
                    event.field("TEL"), event.money("SUE") ?: 0L,
                    event.field("DIA")!!, event.field("DLAB")!!,
                    event.intField("HOR") ?: 0, event.field("FCH")!!,
                    event.field("PUE"),
                    // ACT (decisión del dueño 2026-12-02): "1" activo,
                    // "0" desactivado; si no viene, se conserva lo que había.
                    when (event.field("ACT")?.trim()) {
                        "1" -> true
                        "0" -> false
                        else -> null
                    }
                )
                else -> false
            }
        } catch (_: Exception) {
            false
        }
    }

    /**
     * V: registra la venta y baja existencias según P. No se emite además
     * un IS por la venta (sería doble). Si algún producto no existe en el
     * inventario local, el evento entero queda en ERROR: no se guarda la
     * venta a medias.
     */
    private fun applySale(event: SyncEvent, backend: SeneSyncBackend): Boolean {
        val items = event.products() ?: return false
        val total = event.money("TOT") ?: return false
        if (items.any { !backend.productExists(it.first) }) return false
        for ((code, qty) in items) {
            if (!backend.adjustStock(code, -qty, event.id)) return false
        }
        return backend.recordSale(event, items, total)
    }

    private fun applyStockMove(event: SyncEvent, backend: SeneSyncBackend, sign: Int): Boolean {
        val code = event.field("P") ?: return false
        val qty = event.intField("Q") ?: return false
        return backend.adjustStock(code, sign * qty, event.id)
    }

    /**
     * IE: suma la existencia y, si trae PAG (pago al proveedor, F-29),
     * anota el pago en el historial de caja. Sin PAG no se inventa
     * ningún pago. Si el pago no se pudo anotar, el evento queda en
     * ERROR y se reintenta (el ajuste de stock es idempotente por ID).
     */
    private fun applyInventoryIn(event: SyncEvent, backend: SeneSyncBackend): Boolean {
        if (!applyStockMove(event, backend, +1)) return false
        val paid = event.money("PAG") ?: return true
        if (paid <= 0L) return true
        val code = event.field("P") ?: return false
        val qty = event.intField("Q") ?: return false
        return backend.recordProviderPayment(event, code, qty, paid)
    }

    /** PD: baja la existencia y lo anota en el historial de dañados. */
    private fun applyDamaged(event: SyncEvent, backend: SeneSyncBackend): Boolean {
        val code = event.field("P") ?: return false
        val qty = event.intField("Q") ?: return false
        if (!backend.adjustStock(code, -qty, event.id)) return false
        return backend.recordDamaged(event, code, qty, event.field("M"), event.field("D"))
    }

    /**
     * PR: guarda el préstamo solo si cabe en la mitad de lo que el
     * trabajador lleva ganado hasta ahora. Si no cabe, queda en ERROR y
     * no se guarda nada (igual que un consumo de producto desconocido).
     */
    private fun applyLoan(event: SyncEvent, backend: SeneSyncBackend): Boolean {
        val amount = event.money("IMP") ?: return false
        val employeeId = event.field("EMP") ?: return false
        if (!backend.canTakeLoanOrConsumption(employeeId, amount, SeneSyncProtocol.dayOf(event.tsMillis))) return false
        return backend.recordLoan(event, employeeId, event.field("D"), amount, event.field("M"))
    }

    /**
     * CO: baja la existencia del producto consumido y guarda el consumo
     * ligado al trabajador. Si el producto no existe, el evento queda en
     * ERROR (no se registra un consumo sin producto). Si el consumo no
     * cabe en la mitad de lo que lleva ganado, también queda en ERROR y
     * la existencia NO se baja: la revisión del tope va antes de tocar
     * el inventario.
     */
    private fun applyConsumption(event: SyncEvent, backend: SeneSyncBackend): Boolean {
        val code = event.field("P") ?: return false
        val qty = event.intField("Q") ?: return false
        val amount = event.money("IMP") ?: return false
        if (!backend.productExists(code)) return false
        val employeeId = event.field("EMP") ?: return false
        if (!backend.canTakeLoanOrConsumption(employeeId, amount, SeneSyncProtocol.dayOf(event.tsMillis))) return false
        if (!backend.adjustStock(code, -qty, event.id)) return false
        return backend.recordConsumption(
            event, event.field("EMP")!!, event.field("D"), code, qty, amount
        )
    }
}
