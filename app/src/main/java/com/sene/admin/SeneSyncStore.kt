package com.sene.admin

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

/**
 * Receptor [SYNC] — almacén local persistente.
 *
 * Guarda, solo en este teléfono (SharedPreferences):
 * - Los IDs de evento ya aplicados cuyo ACK aún no confirma el servidor
 *   (idempotencia; F-19). El servidor solo vuelve a entregar eventos
 *   pendientes, así que al confirmar el ACK el id se olvida
 *   (forgetAckedEvents); el tope de 1000 queda solo como resguardo.
 * - Las marcas de efectos ya aplicados por evento (stock y movimientos de
 *   nómina), para que un reintento tras un fallo a mitad de evento no
 *   duplique nada. Las de stock se olvidan con el ACK como los ids; las
 *   de nómina NO (la F-18 las usa de cruce exacto y una solicitud del
 *   servidor puede seguir pendiente semanas).
 * - Los registros [EC] que aún no tienen pantalla propia en SeneAdmin:
 *   ventas, dañados, caja y pagos de nómina.
 *   Las asistencias ya no son provisionales: viven en attendance_days
 *   (AttendanceStore, el almacén real del módulo de asistencias); el log
 *   de asistencias solo conserva el rastro crudo para la migración única.
 *   Préstamos (PR) y consumos (CO) van además a OwnerPayrollStore, que es
 *   el almacén real de nómina.
 * - El resultado del último sync (batch, OK, ERROR) para depuración.
 * - El último saldo de caja que mandó SENE VENTAS (campo CAJ de los
 *   eventos [EC], decisión del dueño 2026-12-02 00:56 CST): SeneAdmin
 *   NO tiene almacén de caja ni mueve efectivo; solo recuerda el último
 *   saldo que le llegó, para revisar antes de autorizar un préstamo
 *   (si la caja no alcanza, no se autoriza). Solo se guarda si el TS
 *   del evento es más nuevo que el guardado: un paquete viejo
 *   re-entregado no pisa un saldo más nuevo.
 *
 * La fecha/hora de la última sincronización con éxito NO vive aquí: se
 * guarda en `sene_admin_payroll_sync` / `last_success`, que es la MISMA
 * fuente que lee la línea "Última sincronización" del tablero
 * (MainActivity). No hay una segunda fuente.
 */
object SeneSyncStore {

    /** Misma fuente que lee el tablero para "Última sincronización". */
    const val PAYROLL_SYNC_PREFS = "sene_admin_payroll_sync"
    const val KEY_LAST_SUCCESS = "last_success"

    private const val PREFS = "sene_admin_sync_v1"
    private const val KEY_APPLIED_IDS = "applied_event_ids"
    private const val KEY_STOCK_EFFECTS = "stock_effects"
    private const val KEY_PAYROLL_MOVES = "payroll_entry_events"
    private const val KEY_LAST_BATCH = "last_batch"
    private const val KEY_LAST_OK = "last_ok_count"
    private const val KEY_LAST_ERROR = "last_error_count"
    private const val KEY_LAST_ERROR_DETAIL = "last_error_detail"

    const val LOG_SALES = "log_sales"
    const val LOG_DAMAGED = "log_damaged"
    const val LOG_CASH = "log_cash"
    /** Muestras de saldo de caja (CAJ) por fecha, para la vista de caja por fecha. */
    const val LOG_CASH_BALANCE = "log_cash_balance"
    const val LOG_ATTENDANCE = "log_attendance"
    const val LOG_PAYROLL_PAYMENTS = "log_payroll_payments"
    /** Hechos de catálogo (SI/MC): nombre, precio y categoría por producto. */
    const val LOG_CATALOG = "log_catalog"

    private const val KEEP_IDS = 1000
    /**
     * M9 (auditoría 2026-12-27): tope de historiales ampliado de 500 a
     * 5000 (un día con más de 500 ventas dejaba el tablero incompleto).
     * Sigue acotado para no crecer sin límite en el teléfono; si se
     * alcanza, appendLog anota el truncado y la pantalla avisa.
     */
    const val KEEP_LOG = 5000
    /** Tope de las muestras de saldo de caja (una por evento con CAJ). */
    const val KEEP_CASH_SAMPLES = 5000
    /** Tope de la bandeja de salida del camino inverso (paquetes a SENE VENTAS). */
    private const val KEEP_OUTBOX = 50
    private const val KEY_ADMIN_OUTBOX = "admin_outbox_packages"
    private const val KEY_ADMIN_EVENT_SEQ = "admin_event_seq"
    private const val KEY_ADMIN_BATCH = "admin_batch"
    private const val KEY_ADMIN_LAST_ATTEMPT = "admin_last_upload_attempt"
    /**
     * Último saldo de caja conocido (campo CAJ, decisión del dueño
     * 2026-12-02 00:56 CST): saldo en centavos + TS del evento que lo
     * trajo. VENTAS solo manda CAJ cuando hay turno abierto; sin turno
     * abierto no viene el campo y no se toca lo guardado.
     */
    private const val KEY_LAST_CASH_CENTS = "last_cash_balance_cents"
    private const val KEY_LAST_CASH_TS = "last_cash_balance_ts"
    /**
     * Tope propio de las marcas de movimientos de nómina (F-19): no se
     * olvidan con el ACK como los ids (la F-18 las usa de cruce exacto y
     * una solicitud del servidor puede seguir PENDIENTE semanas hasta que
     * el dueño la autorice o rechace). Los eventos PR/CO son pocos, así
     * que 5000 cubre años y la lista sigue acotada.
     */
    private const val KEEP_PAYROLL_MOVES = 5000

    private fun prefs(c: Context) =
        c.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    private fun readList(c: Context, key: String): MutableList<String> {
        val raw = prefs(c).getString(key, "[]").orEmpty()
        return try {
            val arr = JSONArray(raw)
            (0 until arr.length()).mapNotNull { arr.optString(it).takeIf { it.isNotBlank() } }.toMutableList()
        } catch (_: Exception) {
            mutableListOf()
        }
    }

    private fun writeList(c: Context, key: String, values: List<String>): Boolean {
        val arr = JSONArray()
        values.forEach { arr.put(it) }
        return prefs(c).edit().putString(key, arr.toString()).commit()
    }

    /** Idempotencia: ¿ya se aplicó este ID de evento? */
    @Synchronized fun hasApplied(c: Context, eventId: String): Boolean =
        eventId in readList(c, KEY_APPLIED_IDS)

    /** Marca un evento como aplicado (después de guardarlo). */
    @Synchronized fun markApplied(c: Context, eventId: String): Boolean {
        val ids = readList(c, KEY_APPLIED_IDS)
        if (eventId in ids) return true
        ids.add(eventId)
        return writeList(c, KEY_APPLIED_IDS, ids.takeLast(KEEP_IDS))
    }

    /** ¿Ya se aplicó el efecto de stock de este evento sobre este producto? */
    @Synchronized fun hasStockEffect(c: Context, eventId: String, code: String): Boolean =
        "$eventId|$code" in readList(c, KEY_STOCK_EFFECTS)

    @Synchronized fun markStockEffect(c: Context, eventId: String, code: String): Boolean {
        val marks = readList(c, KEY_STOCK_EFFECTS)
        val key = "$eventId|$code"
        if (key in marks) return true
        marks.add(key)
        return writeList(c, KEY_STOCK_EFFECTS, marks.takeLast(KEEP_IDS))
    }

    /** ¿Ya se guardó el movimiento de nómina (PR/CO) de este evento? */
    @Synchronized fun hasPayrollMove(c: Context, eventId: String): Boolean =
        eventId in readList(c, KEY_PAYROLL_MOVES)

    @Synchronized fun markPayrollMove(c: Context, eventId: String): Boolean {
        val moves = readList(c, KEY_PAYROLL_MOVES)
        if (eventId in moves) return true
        moves.add(eventId)
        return writeList(c, KEY_PAYROLL_MOVES, moves.takeLast(KEEP_PAYROLL_MOVES))
    }

    /** Quita la marca de movimiento de nómina (A7: al deshacer una
     * decisión local que no se pudo avisar a VENTAS, el descuento ya
     * no existe y la marca no debe decir que existe). */
    @Synchronized fun unmarkPayrollMove(c: Context, eventId: String): Boolean {
        val moves = readList(c, KEY_PAYROLL_MOVES)
        if (eventId !in moves) return true
        return writeList(c, KEY_PAYROLL_MOVES, moves - eventId)
    }

    // ---- Entrega de decisiones a VENTAS (A7/M18) ----
    //
    // M18: una autorización no está entregada cuando se encola ni
    // cuando su paquete sube al servidor: solo cuando VENTAS
    // confirma la entrega (PR/CO con ENT=1). Hasta entonces la marca
    // de abajo bloquea pagar esa nómina y reserva la caja (M21). La
    // clave guardada conserva su nombre histórico. Una decisión sin
    // paquete en la bandeja y sin subir se puede re-encolar (A7).
    private const val KEY_DECISIONS_AWAITING_UPLOAD = "decision_ids_awaiting_upload"
    private const val KEY_DECISION_PACKAGE_REQUESTS = "decision_package_requests"

    /** Solicitudes autorizadas/rechazadas sin entrega confirmada por VENTAS. */
    @Synchronized fun decisionsAwaitingUpload(c: Context): Set<String> =
        readList(c, KEY_DECISIONS_AWAITING_UPLOAD).toSet()

    @Synchronized fun markDecisionsAwaitingUpload(c: Context, requestIds: Collection<String>): Boolean {
        if (requestIds.isEmpty()) return true
        val current = readList(c, KEY_DECISIONS_AWAITING_UPLOAD)
        var changed = false
        for (id in requestIds) if (id.isNotBlank() && id !in current) { current.add(id); changed = true }
        return !changed || writeList(c, KEY_DECISIONS_AWAITING_UPLOAD, current.takeLast(KEEP_PAYROLL_MOVES))
    }

    @Synchronized fun clearDecisionsAwaitingUpload(c: Context, requestIds: Collection<String>): Boolean {
        if (requestIds.isEmpty()) return true
        val current = readList(c, KEY_DECISIONS_AWAITING_UPLOAD)
        val remaining = current.filterNot { it in requestIds }
        return remaining.size == current.size || writeList(c, KEY_DECISIONS_AWAITING_UPLOAD, remaining)
    }

    /**
     * Decisiones cuyo paquete ya subió al servidor (entregadas, no
     * necesariamente aplicadas por VENTAS todavía: si la caja no
     * alcanza, VENTAS la difiere y la vuelve a bajar sola). Sin esta
     * marca, el reintento de A7 volvería a encolar cada decisión
     * entregada en cada ciclo.
     */
    private const val KEY_DECISIONS_DELIVERED = "decision_ids_delivered"
    @Synchronized fun decisionsDelivered(c: Context): Set<String> =
        readList(c, KEY_DECISIONS_DELIVERED).toSet()

    @Synchronized fun markDecisionsDelivered(c: Context, requestIds: Collection<String>): Boolean {
        if (requestIds.isEmpty()) return true
        val current = readList(c, KEY_DECISIONS_DELIVERED)
        var changed = false
        for (id in requestIds) if (id.isNotBlank() && id !in current) { current.add(id); changed = true }
        return !changed || writeList(c, KEY_DECISIONS_DELIVERED, current.takeLast(KEEP_PAYROLL_MOVES))
    }

    /**
     * Anota qué solicitudes lleva cada paquete inverso, para saber
     * cuáles se entregaron cuando el paquete sube. El paquete se
     * guarda tal cual (es la clave exacta que quita la bandeja).
     */
    @Synchronized fun noteAdminPackageRequests(c: Context, packageText: String, requestIds: List<String>): Boolean {
        if (packageText.isBlank() || requestIds.isEmpty()) return true
        return try {
            val raw = prefs(c).getString(KEY_DECISION_PACKAGE_REQUESTS, "[]").orEmpty()
            val arr = JSONArray(raw)
            val kept = JSONArray()
            for (i in 0 until arr.length()) {
                val item = arr.optJSONObject(i) ?: continue
                if (item.optString("pkg") != packageText) kept.put(item)
            }
            val ids = JSONArray()
            requestIds.forEach { ids.put(it) }
            kept.put(JSONObject().put("pkg", packageText).put("reqs", ids))
            // Solo importan los paquetes que siguen en la bandeja.
            val trimmed = JSONArray()
            val start = maxOf(0, kept.length() - KEEP_OUTBOX)
            for (i in start until kept.length()) trimmed.put(kept.get(i))
            prefs(c).edit().putString(KEY_DECISION_PACKAGE_REQUESTS, trimmed.toString()).commit()
        } catch (_: Exception) {
            false
        }
    }

    /** Solicitudes que llevaba un paquete, y se olvida el apunte. */
    @Synchronized fun takeAdminPackageRequests(c: Context, packageText: String): List<String> {
        return try {
            val raw = prefs(c).getString(KEY_DECISION_PACKAGE_REQUESTS, "[]").orEmpty()
            val arr = JSONArray(raw)
            val kept = JSONArray()
            var found = emptyList<String>()
            for (i in 0 until arr.length()) {
                val item = arr.optJSONObject(i) ?: continue
                if (item.optString("pkg") == packageText) {
                    val ids = item.optJSONArray("reqs") ?: JSONArray()
                    found = (0 until ids.length()).mapNotNull { ids.optString(it).takeIf { it.isNotBlank() } }
                } else kept.put(item)
            }
            prefs(c).edit().putString(KEY_DECISION_PACKAGE_REQUESTS, kept.toString()).commit()
            found
        } catch (_: Exception) {
            emptyList()
        }
    }

    /**
     * Olvida los eventos que el servidor ya confirmó con el ACK (F-19).
     *
     * El servidor solo vuelve a entregar eventos con status 'pending'
     * (POST /sync/pending); los que el ACK confirmó quedan 'acked' y
     * nunca se reenvían. Por eso basta con recordar un evento aplicado
     * hasta que su ACK llega al servidor: al confirmarse, su id y sus
     * marcas de efecto de stock se pueden borrar sin riesgo de que el
     * evento se aplique dos veces. Si el ACK no llegó (ack.ok == false),
     * NO se olvida nada: el servidor puede reenviar el evento y la marca
     * sigue protegiendo.
     *
     * NO se borran las marcas de movimientos de nómina
     * (payroll_entry_events): la F-18 las usa como cruce exacto (el id
     * de la solicitud del servidor es el id del evento sync) y una
     * solicitud puede seguir PENDIENTE semanas hasta que el dueño la
     * autorice o rechace. Esas marcas se quedan con su propio tope
     * (KEEP_PAYROLL_MOVES).
     */
    @Synchronized fun forgetAckedEvents(c: Context, eventIds: Collection<String>): Boolean {
        if (eventIds.isEmpty()) return true
        val ids = eventIds.toSet()
        val applied = readList(c, KEY_APPLIED_IDS).filterNot { it in ids }
        val effects = readList(c, KEY_STOCK_EFFECTS).filterNot { key ->
            ids.any { id -> key.startsWith("$id|") }
        }
        val okApplied = writeList(c, KEY_APPLIED_IDS, applied)
        val okEffects = writeList(c, KEY_STOCK_EFFECTS, effects)
        return okApplied && okEffects
    }

    /** Añade un registro a un log ([EC] sin almacén propio todavía). */
    @Synchronized fun appendLog(c: Context, logKey: String, record: JSONObject): Boolean {
        return try {
            val arr = readLog(c, logKey)
            arr.put(record)
            val kept = JSONArray()
            val start = maxOf(0, arr.length() - KEEP_LOG)
            for (i in start until arr.length()) kept.put(arr.get(i))
            val editor = prefs(c).edit().putString(logKey, kept.toString())
            // M9: si el tope recortó registros viejos, queda anotado
            // (cuántos) para avisar en pantalla en vez de perderlos
            // en silencio.
            if (start > 0) {
                editor.putInt(logKey + "_dropped", logDroppedCount(c, logKey) + start)
            }
            editor.commit()
        } catch (_: Exception) {
            false
        }
    }

    /** M9: registros viejos recortados por el tope en este log (0 = ninguno). */
    fun logDroppedCount(c: Context, logKey: String): Int =
        prefs(c).getInt(logKey + "_dropped", 0)

    /** M9: ¿este historial ya perdió registros viejos por el tope? */
    fun logTruncated(c: Context, logKey: String): Boolean =
        logDroppedCount(c, logKey) > 0

    @Synchronized fun readLog(c: Context, logKey: String): JSONArray {
        return try {
            JSONArray(prefs(c).getString(logKey, "[]") ?: "[]")
        } catch (_: Exception) {
            JSONArray()
        }
    }

    /** ¿Ya hay un registro con este ID de evento en el log? */
    @Synchronized fun hasInLog(c: Context, logKey: String, eventId: String): Boolean {
        val arr = readLog(c, logKey)
        for (i in 0 until arr.length()) {
            if (arr.optJSONObject(i)?.optString("eventId") == eventId) return true
        }
        return false
    }

    /**
     * Actualiza un registro del log que cumpla [match] con [update].
     * Devuelve true si encontró y actualizó alguno.
     */
    @Synchronized fun updateLog(
        c: Context,
        logKey: String,
        match: (JSONObject) -> Boolean,
        update: (JSONObject) -> Unit
    ): Boolean {
        return try {
            val arr = readLog(c, logKey)
            var found = false
            for (i in 0 until arr.length()) {
                val row = arr.optJSONObject(i) ?: continue
                if (match(row)) {
                    update(row)
                    arr.put(i, row)
                    found = true
                    break
                }
            }
            if (!found) return false
            prefs(c).edit().putString(logKey, arr.toString()).commit()
        } catch (_: Exception) {
            false
        }
    }

    /** Última sincronización con éxito (misma fuente que el tablero). */
    fun lastSuccess(c: Context): Long =
        c.applicationContext.getSharedPreferences(PAYROLL_SYNC_PREFS, Context.MODE_PRIVATE)
            .getLong(KEY_LAST_SUCCESS, 0L)

    /**
     * Guarda la fecha/hora del último sync con éxito en la misma fuente que
     * lee el tablero, y el resultado del paquete para depuración.
     */
    fun recordSuccess(c: Context, atMillis: Long, batch: String, okCount: Int, errorCount: Int, errorDetail: String? = null) {
        c.applicationContext.getSharedPreferences(PAYROLL_SYNC_PREFS, Context.MODE_PRIVATE)
            .edit().putLong(KEY_LAST_SUCCESS, atMillis).commit()
        recordLastResult(c, batch, okCount, errorCount, errorDetail)
    }

    /**
     * Guarda solo el resultado del último paquete (batch, OK, ERROR), sin
     * mover la hora de "Última sincronización": nada nuevo se guardó, pero
     * el tablero debe avisar si algo de lo que llegó no se pudo guardar
     * (auditoría, hallazgo 6).
     */
    fun recordLastResult(c: Context, batch: String, okCount: Int, errorCount: Int, errorDetail: String? = null) {
        prefs(c).edit()
            .putString(KEY_LAST_BATCH, batch)
            .putInt(KEY_LAST_OK, okCount)
            .putInt(KEY_LAST_ERROR, errorCount)
            .putString(KEY_LAST_ERROR_DETAIL, errorDetail.orEmpty())
            .commit()
    }

    /** Resultado del último paquete procesado (para depuración). */
    fun lastResult(c: Context): Triple<String, Int, Int> {
        val p = prefs(c)
        return Triple(
            p.getString(KEY_LAST_BATCH, "").orEmpty(),
            p.getInt(KEY_LAST_OK, 0),
            p.getInt(KEY_LAST_ERROR, 0)
        )
    }

    /** Motivo sencillo del primer evento que falló en el último paquete (F-05). */
    fun lastErrorDetail(c: Context): String =
        prefs(c).getString(KEY_LAST_ERROR_DETAIL, "").orEmpty()

    /** Adaptador [SeneSyncAppliedIds] sobre este almacén. */
    fun appliedIds(c: Context): SeneSyncAppliedIds = object : SeneSyncAppliedIds {
        override fun hasApplied(eventId: String): Boolean = this@SeneSyncStore.hasApplied(c, eventId)
        override fun markApplied(eventId: String): Boolean = this@SeneSyncStore.markApplied(c, eventId)
    }

    // ---- Camino inverso SeneAdmin -> SENE VENTAS (cambio 6, 2026-12-01) ----
    //
    // Bandeja de salida: paquetes [SYNC] con el perfil actualizado, listos
    // para mandarse al servidor. Quedan guardados y se reintentan con freno
    // (el servidor ya acepta el camino inverso desde el 2026-12-02).

    /** Guarda un paquete inverso en la bandeja de salida (sin duplicar). */
    @Synchronized fun enqueueAdminPackage(c: Context, packageText: String): Boolean {
        if (packageText.isBlank()) return false
        val list = readList(c, KEY_ADMIN_OUTBOX)
        if (packageText in list) return true
        list.add(packageText)
        return writeList(c, KEY_ADMIN_OUTBOX, list.takeLast(KEEP_OUTBOX))
    }

    /** Paquetes inversos pendientes de envío, en orden. */
    @Synchronized fun readAdminOutbox(c: Context): List<String> = readList(c, KEY_ADMIN_OUTBOX)

    /** Quita un paquete de la bandeja (ya se mandó). */
    @Synchronized fun removeAdminPackage(c: Context, packageText: String): Boolean {
        val list = readList(c, KEY_ADMIN_OUTBOX)
        if (packageText !in list) return true
        return writeList(c, KEY_ADMIN_OUTBOX, list - packageText)
    }

    /** Siguiente secuencia de evento inverso (persistente). */
    @Synchronized fun nextAdminEventSeq(c: Context): Long {
        val n = prefs(c).getLong(KEY_ADMIN_EVENT_SEQ, 0L) + 1
        prefs(c).edit().putLong(KEY_ADMIN_EVENT_SEQ, n).apply()
        return n
    }

    /** Siguiente número de paquete inverso (persistente, 1, 2, 3...). */
    @Synchronized fun nextAdminBatch(c: Context): Long {
        val n = prefs(c).getLong(KEY_ADMIN_BATCH, 0L) + 1
        prefs(c).edit().putLong(KEY_ADMIN_BATCH, n).apply()
        return n
    }

    /** Último intento de envío del camino inverso (freno: como mucho una vez cada 2 h). */
    fun lastAdminUploadAttempt(c: Context): Long =
        prefs(c).getLong(KEY_ADMIN_LAST_ATTEMPT, 0L)

    fun recordAdminUploadAttempt(c: Context, atMillis: Long) {
        prefs(c).edit().putLong(KEY_ADMIN_LAST_ATTEMPT, atMillis).apply()
    }

    // ---- Último saldo de caja conocido (campo CAJ) ----
    //
    // Decisión del dueño 2026-12-02 00:56 CST: si al autorizar un
    // préstamo la caja no alcanza, SeneAdmin no autoriza. SeneAdmin no
    // tiene almacén de caja: el saldo llega dentro de cada evento [EC]
    // que manda VENTAS (campo CAJ, solo con turno abierto) y aquí solo
    // se recuerda el último. La revisión al autorizar vive en
    // OwnerPayrollStore.decideLocalRequest.

    /** Saldo de caja en centavos + TS del evento que lo trajo. */
    data class CashBalance(val cents: Long, val tsMillis: Long)

    /**
     * Guarda el saldo de caja de un evento [EC]. Solo se actualiza si
     * el TS es más nuevo que el guardado: un paquete viejo re-entregado
     * no pisa un saldo más nuevo. Un TS inválido o un evento más viejo
     * no son fallo: se ignoran y se devuelve true.
     */
    @Synchronized fun recordCashBalance(c: Context, cents: Long, tsMillis: Long): Boolean {
        if (tsMillis <= 0L) return true
        val p = prefs(c)
        if (tsMillis <= p.getLong(KEY_LAST_CASH_TS, 0L)) return true
        return p.edit()
            .putLong(KEY_LAST_CASH_CENTS, cents)
            .putLong(KEY_LAST_CASH_TS, tsMillis)
            .commit()
    }

    /** Último saldo de caja conocido, o null si nunca llegó ninguno. */
    fun lastCashBalance(c: Context): CashBalance? {
        val p = prefs(c)
        val ts = p.getLong(KEY_LAST_CASH_TS, 0L)
        if (ts <= 0L) return null
        return CashBalance(p.getLong(KEY_LAST_CASH_CENTS, 0L), ts)
    }

    /**
     * Muestras de saldo de caja (CAJ por fecha, 2026-12-03): una muestra
     * por cada evento [EC] que trajo CAJ. La vista de caja por fecha lee
     * el último CAJ de cada día como el "Actual" de ese día; el último
     * saldo global (KEY_LAST_CASH_*) sigue aparte, para la revisión al
     * autorizar préstamos. Se guarda como texto "ts:cents" (compacto);
     * un (ts, cents) repetido no se duplica: un reintento del mismo
     * evento no añade nada. Un TS inválido no es fallo: se ignora.
     */
    @Synchronized fun recordCashSample(c: Context, cents: Long, tsMillis: Long): Boolean {
        if (tsMillis <= 0L) return true
        val key = "$tsMillis:$cents"
        val list = readList(c, LOG_CASH_BALANCE)
        if (key in list) return true
        list.add(key)
        val dropped = (list.size - KEEP_CASH_SAMPLES).coerceAtLeast(0)
        if (dropped > 0) {
            prefs(c).edit()
                .putInt(LOG_CASH_BALANCE + "_dropped", logDroppedCount(c, LOG_CASH_BALANCE) + dropped)
                .commit()
        }
        return writeList(c, LOG_CASH_BALANCE, list.takeLast(KEEP_CASH_SAMPLES))
    }

    /** Muestras de saldo de caja guardadas, en orden de llegada. */
    @Synchronized fun readCashSamples(c: Context): List<Pair<Long, Long>> {
        return readList(c, LOG_CASH_BALANCE).mapNotNull { raw ->
            val parts = raw.split(":")
            if (parts.size != 2) return@mapNotNull null
            val ts = parts[0].toLongOrNull() ?: return@mapNotNull null
            val cents = parts[1].toLongOrNull() ?: return@mapNotNull null
            ts to cents
        }
    }

    // ---- Versión de perfil TR y pendientes inversos (2026-12-27) ----
    private const val KEY_PROFILE_VERSIONS = "profile_tr_versions"
    private const val KEY_PENDING_CORRECTIONS = "pending_shift_corrections"
    private const val KEY_PENDING_TIMEOFF = "pending_timeoff_updates"
    private const val KEY_NP_QUEUED = "payroll_np_queued"

    /** Última versión TR conocida de un trabajador (0 si ninguna). */
    @Synchronized fun profileVersion(c: Context, employeeId: String): Long {
        return try {
            JSONObject(prefs(c).getString(KEY_PROFILE_VERSIONS, "{}") ?: "{}")
                .optLong(employeeId, 0L)
        } catch (_: Exception) { 0L }
    }

    /** Guarda la versión TR si es mayor que la conocida. */
    @Synchronized fun recordProfileVersion(c: Context, employeeId: String, version: Long): Boolean {
        if (employeeId.isBlank() || version <= 0L) return true
        if (version <= profileVersion(c, employeeId)) return true
        return try {
            val obj = JSONObject(prefs(c).getString(KEY_PROFILE_VERSIONS, "{}") ?: "{}")
            obj.put(employeeId, version)
            prefs(c).edit().putString(KEY_PROFILE_VERSIONS, obj.toString()).commit()
        } catch (_: Exception) { false }
    }

    /** Siguiente versión TR al emitir: ahora, siempre mayor que la anterior. */
    @Synchronized fun nextProfileVersion(c: Context, employeeId: String): Long {
        val version = maxOf(System.currentTimeMillis(), profileVersion(c, employeeId) + 1L)
        recordProfileVersion(c, employeeId, version)
        return version
    }

    /** Correcciones de turno que no se pudieron encolar: quedan
     * pendientes visibles y se reintentan en cada sync. */
    @Synchronized fun addPendingShiftCorrection(c: Context, json: String): Boolean {
        if (json.isBlank()) return false
        val list = readList(c, KEY_PENDING_CORRECTIONS)
        if (json in list) return true
        list.add(json)
        return writeList(c, KEY_PENDING_CORRECTIONS, list.takeLast(KEEP_OUTBOX))
    }

    @Synchronized fun pendingShiftCorrections(c: Context): List<String> =
        readList(c, KEY_PENDING_CORRECTIONS)

    @Synchronized fun removePendingShiftCorrection(c: Context, json: String): Boolean {
        val list = readList(c, KEY_PENDING_CORRECTIONS)
        if (json !in list) return true
        return writeList(c, KEY_PENDING_CORRECTIONS, list - json)
    }

    /** Avisos de permiso/vacación que no se pudieron encolar. */
    @Synchronized fun addPendingTimeOffUpdate(c: Context, json: String): Boolean {
        if (json.isBlank()) return false
        val list = readList(c, KEY_PENDING_TIMEOFF)
        if (json in list) return true
        list.add(json)
        return writeList(c, KEY_PENDING_TIMEOFF, list.takeLast(KEEP_OUTBOX))
    }

    @Synchronized fun pendingTimeOffUpdates(c: Context): List<String> =
        readList(c, KEY_PENDING_TIMEOFF)

    @Synchronized fun removePendingTimeOffUpdate(c: Context, json: String): Boolean {
        val list = readList(c, KEY_PENDING_TIMEOFF)
        if (json !in list) return true
        return writeList(c, KEY_PENDING_TIMEOFF, list - json)
    }

    /** NP ya encolado para trabajador|periodo (no re-encolar en cada sync). */
    @Synchronized fun markPayrollNpQueued(c: Context, employeeId: String, period: String): Boolean {
        val key = "$employeeId|$period"
        val list = readList(c, KEY_NP_QUEUED)
        if (key in list) return true
        list.add(key)
        return writeList(c, KEY_NP_QUEUED, list.takeLast(KEEP_PAYROLL_MOVES))
    }

    @Synchronized fun payrollNpQueued(c: Context, employeeId: String, period: String): Boolean =
        "$employeeId|$period" in readList(c, KEY_NP_QUEUED)
}
