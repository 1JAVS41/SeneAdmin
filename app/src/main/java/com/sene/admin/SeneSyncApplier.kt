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
 * - Préstamo (PR, orden del dueño 2026-12-02 00:37 CST): ya NO se
 *   descuenta directo. El aplicador solo lo guarda como solicitud
 *   pendiente (el backend decide dónde); el descuento llega solo
 *   cuando el patrón lo autoriza en SeneAdmin. El tope del 50% del
 *   devengado se revisa al autorizar, no al llegar el evento.
 * - Consumo (CO, orden del dueño 2026-12-02 11:09 CST): igual que el
 *   préstamo: ya NO se descuenta directo en nómina ni se baja del
 *   inventario al llegar. El aplicador solo lo guarda como solicitud
 *   pendiente (el backend decide dónde); el descuento y la baja de
 *   existencia llegan solo cuando el patrón lo autoriza en SeneAdmin.
 *   El tope del 50% del devengado se revisa al autorizar, no al llegar.
 *   Si el producto no existe en el inventario local, queda en ERROR
 *   y no se guarda nada.
 * - Producto eliminado (PE): quita el producto del inventario local.
 *   Si no existe, no hace nada y el evento se confirma igual.
 * - Saldo de caja (CAJ, decisión del dueño 2026-12-02 00:56 CST):
 *   cada evento [EC] que trae CAJ deja anotado el último saldo de
 *   caja conocido (ver recordCashBalance): no es un efecto del
 *   evento, solo un dato para revisar antes de autorizar préstamos.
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

    /** AE: abre un registro de asistencia (estado EN CURSO).
     * lateMinutes es el retardo TAR del evento AE (auditoría
     * 2026-12-07 M5): si viene (> 0) se guarda tal cual en
     * Asistencias; si no viene (0), el núcleo lo recalcula con el
     * horario local como respaldo. */
    fun recordAttendanceIn(event: SyncEvent, employeeId: String, date: String, hour: String, shift: String?, lateMinutes: Int = 0): Boolean

    /**
     * AS: cierra el mismo registro que abrió su AE. Si no hay AE previo, se
     * guarda la salida como registro a resolver (SALIDA_SIN_ENTRADA): nunca
     * se inventa una entrada.
     */
    fun recordAttendanceOut(event: SyncEvent, employeeId: String, date: String, hour: String, shift: String?, motive: String?): Boolean

    /**
     * PR: guarda el préstamo como solicitud pendiente de autorizar
     * (orden del dueño 2026-12-02 00:37 CST). NO crea ningún descuento
     * en nómina: el descuento llega solo al autorizar. True si la
     * solicitud quedó guardada (o ya estaba guardada o decidida).
     */
    fun recordLoan(event: SyncEvent, employeeId: String, doc: String?, amountCents: Long, motive: String?): Boolean

    /** AB: guarda el abono al préstamo D del trabajador. */
    fun recordLoanPayment(event: SyncEvent, employeeId: String, doc: String?, amountCents: Long): Boolean

    /**
     * CO: guarda el consumo como solicitud pendiente de autorizar
     * (orden del dueño 2026-12-02 11:09 CST, igual que el préstamo).
     * NO crea ningún descuento en nómina ni baja la existencia: el
     * descuento y la baja llegan solo al autorizar. True si la
     * solicitud quedó guardada (o ya estaba guardada o decidida).
     */
    fun recordConsumption(event: SyncEvent, employeeId: String, doc: String?, code: String, qty: Int, amountCents: Long): Boolean

    /**
     * Saldo de caja (campo CAJ, decisión del dueño 2026-12-02 00:56
     * CST): VENTAS manda el saldo de caja en cada evento [EC] cuando
     * hay turno abierto. El aplicador lo pasa aquí en cada evento que
     * lo trae, para que el backend recuerde el último saldo conocido
     * y la pantalla de autorización pueda revisar si la caja alcanza
     * antes de autorizar un préstamo. Por defecto no hace nada: los
     * backends que no conocen la caja no bloquean nada; el backend
     * real de Android lo guarda en SeneSyncStore (solo si el TS del
     * evento es más nuevo que el guardado). Nunca debe fallar el
     * evento: el saldo es un dato para avisar, no parte del evento.
     */
    fun recordCashBalance(balanceCents: Long, tsMillis: Long): Boolean = true

    /**
     * Tope 50% (2026-12-01): true si el trabajador puede tomar
     * `amountCents` a la fecha dada (día "yyyy-MM-dd"): cabe en la mitad
     * de lo que lleva ganado hasta ahora menos lo ya tomado en el
     * periodo. Se usa al autorizar un préstamo (PR) o un consumo (CO):
     * una solicitud pendiente no quita tope hasta que se autoriza.
     * El aplicador ya no lo consulta al llegar el evento. Por defecto
     * true: los backends que no conocen la nómina no bloquean nada; el
     * backend real de Android lo cumple consultando OwnerPayrollStore.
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

    /**
     * Aplica un paquete completo, en orden, y devuelve qué se guardó.
     * [onNewEvent] se llama una sola vez por cada evento que se guardó
     * POR PRIMERA VEZ (después de marcarlo como aplicado): nunca por
     * un evento que ya estaba guardado ni por uno que falló. SeneAdmin
     * lo usa para avisar al dueño de lo más importante (préstamos,
     * consumos, cierres e inicios de turno, ver SeneNotifier). Si el
     * aviso falla, el sync sigue igual: el error se traga aquí.
     */
    fun apply(
        pkg: SyncPackage, backend: SeneSyncBackend, applied: SeneSyncAppliedIds,
        onNewEvent: ((SyncEvent) -> Unit)? = null
    ): ApplyOutcome {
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
                    // Evento nuevo de verdad: avisar al dueño (solo lo más
                    // importante, ver SeneNotifier). Un aviso que falla no
                    // rompe el sync ni el ACK: se traga aquí.
                    try { onNewEvent?.invoke(event) } catch (_: Exception) { }
                } else {
                    errors.add(event.id)
                }
            } else {
                errors.add(event.id)
                if (firstError == null) {
                    val problem = SeneSyncProtocol.validate(event)
                    firstError = if (problem != null) "${plainTypeName(event.type)}: $problem"
                        else "${plainTypeName(event.type)}: no se pudo guardar."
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

    /** Valida y aplica un solo evento. False si no se pudo guardar. */
    fun applyOne(event: SyncEvent, backend: SeneSyncBackend): Boolean {
        val problem = SeneSyncProtocol.validate(event)
        if (problem != null) return false
        // Saldo de caja (CAJ, decisión del dueño 2026-12-02 00:56 CST):
        // VENTAS lo manda en cada evento [EC] solo cuando hay turno
        // abierto; sin turno abierto no viene el campo y no se toca lo
        // guardado. Se anota antes de aplicar el evento y aunque el
        // evento luego falle: el saldo es el último dato de caja que
        // mandó VENTAS, y un reintento no lo pisa (el backend solo
        // guarda si el TS es más nuevo). Si el saldo no se pudo
        // guardar, el evento sigue su camino: el saldo es un aviso,
        // no parte del evento, y nunca debe dejarlo en ERROR.
        event.money("CAJ")?.let { balance ->
            try {
                backend.recordCashBalance(balance, event.tsMillis)
            } catch (_: Exception) {
            }
        }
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
                    event.field("H")!!, event.field("TUR"), event.intField("TAR") ?: 0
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
     *
     * COR=1 (M20/M30, auditoría 2026-12-07): es una corrección de venta
     * (mismo D del ticket, cantidades y total negativos), no una venta
     * nueva. El total negativo se guarda en el log y FIN DE SEMANA suma
     * totalCents, así que la corrección netea el ticket original en
     * dinero y no cuenta como venta. Si el producto ya no existe en el
     * inventario local (se borró después de la venta), la corrección
     * NO va a ERROR: se salta su ajuste de stock y el total negativo
     * se guarda igual, para que el dinero netee en vez de perderse el
     * evento tras 10 intentos en error terminal (caso del M16).
     */
    private fun applySale(event: SyncEvent, backend: SeneSyncBackend): Boolean {
        val items = event.products() ?: return false
        val total = event.money("TOT") ?: return false
        val isCorrection = event.field("COR")?.trim() == "1"
        if (!isCorrection && items.any { !backend.productExists(it.first) }) return false
        for ((code, qty) in items) {
            // En una corrección, un producto borrado ya no tiene
            // existencia que devolver: se salta solo ese renglón.
            if (isCorrection && !backend.productExists(code)) continue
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
     * PR (orden del dueño 2026-12-02 00:37 CST): el préstamo NO se
     * descuenta al llegar. Solo se guarda como solicitud pendiente para
     * que el patrón lo autorice o lo rechace; el backend (recordLoan)
     * decide dónde guardarla y no crea ningún descuento. Sin revisión
     * del tope aquí: el tope del 50% se revisa al autorizar, con lo
     * ganado hasta ese momento. El evento se confirma (OK) cuando la
     * solicitud quedó guardada: el servidor no lo vuelve a mandar.
     * Si no se pudo guardar la solicitud, queda en ERROR y se reintenta.
     * El dinero no sale de caja al pedirlo: lo entrega VENTAS solo
     * cuando recibe la autorización (corrección del dueño 2026-12-02
     * 00:48 CST); si se rechaza, no sale nada. SeneAdmin no toca la caja.
     */
    private fun applyLoan(event: SyncEvent, backend: SeneSyncBackend): Boolean {
        val amount = event.money("IMP") ?: return false
        val employeeId = event.field("EMP") ?: return false
        return backend.recordLoan(event, employeeId, event.field("D"), amount, event.field("M"))
    }

    /**
     * CO (orden del dueño 2026-12-02 11:09 CST, igual que el préstamo):
     * el consumo NO se descuenta al llegar ni se baja la existencia.
     * Solo se guarda como solicitud pendiente para que el patrón lo
     * autorice o lo rechace; el backend (recordConsumption) decide
     * dónde guardarla. Sin revisión del tope aquí: el tope del 50% se
     * revisa al autorizar, con lo ganado hasta ese momento. Al
     * autorizar se crea el descuento y se baja la existencia del
     * producto; al rechazar no se descuenta nada ni se baja nada. El
     * evento se confirma (OK) cuando la solicitud quedó guardada: el
     * servidor no lo vuelve a mandar. Si no se pudo guardar la
     * solicitud, queda en ERROR y se reintenta.
     * M24 (auditoría 2026-12-06): si el producto todavía no se
     * conoce en este teléfono, la solicitud se guarda igual (marcada
     * "producto no encontrado") en vez de dejar el evento en ERROR
     * sin solicitud que el patrón pueda decidir.
     */
    private fun applyConsumption(event: SyncEvent, backend: SeneSyncBackend): Boolean {
        val code = event.field("P") ?: return false
        val qty = event.intField("Q") ?: return false
        val amount = event.money("IMP") ?: return false
        val employeeId = event.field("EMP") ?: return false
        return backend.recordConsumption(
            event, event.field("EMP")!!, event.field("D"), code, qty, amount
        )
    }
}
