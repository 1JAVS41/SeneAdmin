package com.sene.admin

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

/**
 * Receptor [SYNC] — almacén local persistente.
 *
 * Guarda, solo en este teléfono (SharedPreferences):
 * - Los IDs de evento ya aplicados (idempotencia; los 1000 más recientes).
 * - Las marcas de efectos ya aplicados por evento (stock y movimientos de
 *   nómina), para que un reintento tras un fallo a mitad de evento no
 *   duplique nada.
 * - Los registros [EC] que aún no tienen pantalla propia en SeneAdmin:
 *   ventas, dañados, caja, abonos de préstamo y pagos de nómina.
 *   Las asistencias ya no son provisionales: viven en attendance_days
 *   (AttendanceStore, el almacén real del módulo de asistencias); el log
 *   de asistencias solo conserva el rastro crudo para la migración única.
 *   Préstamos (PR) y consumos (CO) van además a OwnerPayrollStore, que es
 *   el almacén real de nómina.
 * - El resultado del último sync (batch, OK, ERROR) para depuración.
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
    const val LOG_ATTENDANCE = "log_attendance"
    const val LOG_LOAN_PAYMENTS = "log_loan_payments"
    const val LOG_PAYROLL_PAYMENTS = "log_payroll_payments"
    /** Hechos de catálogo (SI/MC): nombre, precio y categoría por producto. */
    const val LOG_CATALOG = "log_catalog"

    private const val KEEP_IDS = 1000
    private const val KEEP_LOG = 500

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
        return writeList(c, KEY_PAYROLL_MOVES, moves.takeLast(KEEP_IDS))
    }

    /** Añade un registro a un log ([EC] sin almacén propio todavía). */
    @Synchronized fun appendLog(c: Context, logKey: String, record: JSONObject): Boolean {
        return try {
            val arr = readLog(c, logKey)
            arr.put(record)
            val kept = JSONArray()
            val start = maxOf(0, arr.length() - KEEP_LOG)
            for (i in start until arr.length()) kept.put(arr.get(i))
            prefs(c).edit().putString(logKey, kept.toString()).commit()
        } catch (_: Exception) {
            false
        }
    }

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
}
