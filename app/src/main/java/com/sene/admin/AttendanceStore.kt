package com.sene.admin

import android.content.Context
import android.util.Base64
import com.sene.admin.AttendanceCore.Correction
import com.sene.admin.AttendanceCore.CorrectionResult
import com.sene.admin.AttendanceCore.DayRecord
import com.sene.admin.AttendanceCore.InResult
import com.sene.admin.AttendanceCore.OutResult
import com.sene.admin.AttendanceCore.PanelTotals
import com.sene.admin.AttendanceCore.PeriodSummary
import com.sene.admin.AttendanceCore.Schedule
import org.json.JSONArray
import org.json.JSONObject
import java.security.MessageDigest
import java.security.SecureRandom
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale

/**
 * Tienda de asistencias — persistencia del módulo de asistencias.
 *
 * Fuente única de los días: "attendance_days" en "sene_admin_payroll_v1"
 * (el mismo almacén que lee la nómina de OwnerPayrollStore). Toda la
 * lógica de turnos, estados, retardos, faltas y correcciones vive en
 * [AttendanceCore]; aquí solo se guarda y se lee.
 *
 * Prefs propios ("sene_admin_attendance_v1"): horarios por trabajador,
 * PIN por trabajador, historial de correcciones y la bandera de la
 * migración única del log provisional de SeneSyncStore.
 *
 * El PIN de trabajador nunca se guarda en claro ni se registra en logs:
 * sal aleatoria + SHA-256, como AccessPinStore.
 */
object AttendanceStore {

    private const val PAYROLL_PREFS = "sene_admin_payroll_v1"
    private const val ATTENDANCE_DAYS_KEY = "attendance_days"
    private const val PREFS = "sene_admin_attendance_v1"
    private const val KEY_SCHEDULES = "schedules"
    private const val KEY_WORKER_PINS = "worker_pins"
    private const val KEY_CORRECTIONS = "corrections"
    private const val KEY_MIGRATED = "migrated_v1"
    private const val KEY_REPAIRED_CROSS_MIDNIGHT = "repaired_cross_midnight_v1"

    private fun payrollPrefs(c: Context) =
        c.applicationContext.getSharedPreferences(PAYROLL_PREFS, Context.MODE_PRIVATE)

    private fun prefs(c: Context) =
        c.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    // ---- Conversores Map <-> JSONObject (recursivos) ----

    private fun mapToJson(map: Map<String, Any?>): JSONObject {
        val obj = JSONObject()
        for ((key, value) in map) {
            when (value) {
                null -> obj.put(key, JSONObject.NULL)
                is Map<*, *> -> {
                    @Suppress("UNCHECKED_CAST")
                    obj.put(key, mapToJson(value as Map<String, Any?>))
                }
                is Collection<*> -> obj.put(key, listToJson(value.toList()))
                is Number, is Boolean, is String -> obj.put(key, value)
                else -> obj.put(key, value.toString())
            }
        }
        return obj
    }

    private fun listToJson(list: List<*>): JSONArray {
        val arr = JSONArray()
        for (value in list) {
            when (value) {
                null -> arr.put(JSONObject.NULL)
                is Map<*, *> -> {
                    @Suppress("UNCHECKED_CAST")
                    arr.put(mapToJson(value as Map<String, Any?>))
                }
                is Collection<*> -> arr.put(listToJson(value.toList()))
                is Number, is Boolean, is String -> arr.put(value)
                else -> arr.put(value.toString())
            }
        }
        return arr
    }

    private fun jsonToMap(obj: JSONObject): Map<String, Any?> {
        val map = linkedMapOf<String, Any?>()
        val keys = obj.keys()
        while (keys.hasNext()) {
            val key = keys.next()
            map[key] = jsonValue(obj.opt(key))
        }
        return map
    }

    private fun jsonValue(value: Any?): Any? = when (value) {
        null, JSONObject.NULL -> null
        is JSONObject -> jsonToMap(value)
        is JSONArray -> (0 until value.length()).map { jsonValue(value.opt(it)) }
        else -> value
    }

    // ---- Días (fuente única: attendance_days) ----

    private fun readAttendanceDays(c: Context): JSONObject {
        return try {
            JSONObject(payrollPrefs(c).getString(ATTENDANCE_DAYS_KEY, "{}") ?: "{}")
        } catch (_: Exception) {
            JSONObject()
        }
    }

    private fun writeAttendanceDays(c: Context, all: JSONObject): Boolean {
        return try {
            payrollPrefs(c).edit().putString(ATTENDANCE_DAYS_KEY, all.toString()).commit()
        } catch (_: Exception) {
            false
        }
    }

    /** Lee un día. Null si el trabajador o la fecha no tienen registro. */
    fun loadDay(c: Context, employeeId: String, date: String): DayRecord? {
        if (employeeId.isBlank() || date.length != 10) return null
        return try {
            val worker = readAttendanceDays(c).optJSONObject(employeeId) ?: return null
            val dayJson = worker.optJSONObject(date) ?: return null
            AttendanceCore.dayFromMap(employeeId, date, jsonToMap(dayJson))
        } catch (_: Exception) {
            null
        }
    }

    /** Todos los días guardados de un trabajador, por fecha. */
    fun loadDays(c: Context, employeeId: String): Map<String, DayRecord> {
        if (employeeId.isBlank()) return emptyMap()
        return try {
            val worker = readAttendanceDays(c).optJSONObject(employeeId) ?: return emptyMap()
            val out = linkedMapOf<String, DayRecord>()
            val keys = worker.keys()
            while (keys.hasNext()) {
                val date = keys.next()
                val dayJson = worker.optJSONObject(date) ?: continue
                out[date] = AttendanceCore.dayFromMap(employeeId, date, jsonToMap(dayJson))
            }
            out
        } catch (_: Exception) {
            emptyMap()
        }
    }

    /** Trabajadores con al menos un día guardado (incluye los sin perfil). */
    private fun attendanceWorkerIds(c: Context): Set<String> {
        return try {
            val all = readAttendanceDays(c)
            val ids = mutableSetOf<String>()
            val keys = all.keys()
            while (keys.hasNext()) ids.add(keys.next())
            ids
        } catch (_: Exception) {
            emptySet()
        }
    }

    /**
     * Guarda un día. Solo actualiza las claves que gestiona el módulo
     * (las de [AttendanceCore.dayToMap]); cualquier otra clave del día
     * ("stamp", "wireStamp", "wireEventId", ...) se conserva tal cual.
     * A nivel de turno también se conservan las claves que el núcleo no
     * conoce (por ejemplo "number", que escribe OwnerPayrollStore).
     */
    fun saveDay(c: Context, day: DayRecord): Boolean {
        if (day.employeeId.isBlank() || day.date.length != 10) return false
        return try {
            val all = readAttendanceDays(c)
            val worker = all.optJSONObject(day.employeeId) ?: JSONObject()
            val existing = worker.optJSONObject(day.date) ?: JSONObject()
            val fresh = mapToJson(AttendanceCore.dayToMap(day))
            // Conservar claves extra de cada turno (se empareja por
            // startedAt y, para salidas sin entrada, también por closedAt).
            val freshShifts = fresh.optJSONArray("shifts") ?: JSONArray()
            val oldShifts = existing.optJSONArray("shifts") ?: JSONArray()
            for (i in 0 until freshShifts.length()) {
                val shiftJson = freshShifts.optJSONObject(i) ?: continue
                val startedAt = shiftJson.optLong("startedAt", 0L)
                val closedAt = shiftJson.optLong("closedAt", 0L)
                for (j in 0 until oldShifts.length()) {
                    val old = oldShifts.optJSONObject(j) ?: continue
                    val same = old.optLong("startedAt", 0L) == startedAt &&
                        (startedAt != 0L || old.optLong("closedAt", 0L) == closedAt)
                    if (!same) continue
                    val oldKeys = old.keys()
                    while (oldKeys.hasNext()) {
                        val key = oldKeys.next()
                        if (!shiftJson.has(key)) shiftJson.put(key, old.opt(key))
                    }
                    break
                }
            }
            val keys = fresh.keys()
            while (keys.hasNext()) {
                val key = keys.next()
                existing.put(key, fresh.opt(key))
            }
            worker.put(day.date, existing)
            all.put(day.employeeId, worker)
            writeAttendanceDays(c, all)
        } catch (_: Exception) {
            false
        }
    }

    // ---- Horarios ----

    /**
     * Horario del trabajador, o null si el patrón aún no configuró uno.
     * Sin horario no se inventa ninguno (antes se inventaba 08:00–17:00 y
     * marcaba retardos falsos; auditoría, hallazgo 8): con null no se
     * calcula retardo y la pantalla muestra "Sin horario configurado".
     */
    fun schedule(c: Context, employeeId: String): Schedule? {
        return try {
            val all = JSONObject(prefs(c).getString(KEY_SCHEDULES, "{}") ?: "{}")
            val raw = all.optJSONObject(employeeId) ?: JSONObject()
            AttendanceCore.scheduleFromMap(jsonToMap(raw))
        } catch (_: Exception) {
            null
        }
    }

    fun saveSchedule(c: Context, schedule: Schedule): Boolean {
        if (schedule.employeeId.isBlank()) return false
        return try {
            val all = JSONObject(prefs(c).getString(KEY_SCHEDULES, "{}") ?: "{}")
            all.put(schedule.employeeId, mapToJson(AttendanceCore.scheduleToMap(schedule)))
            prefs(c).edit().putString(KEY_SCHEDULES, all.toString()).commit()
        } catch (_: Exception) {
            false
        }
    }

    // ---- PIN por trabajador (sal + SHA-256, nunca en claro) ----

    fun setWorkerPin(c: Context, employeeId: String, pin: String): Boolean {
        if (employeeId.isBlank()) return false
        if (pin.length !in 4..8 || pin.any { !it.isDigit() }) return false
        return try {
            val salt = ByteArray(16).also { SecureRandom().nextBytes(it) }
            val digest = MessageDigest.getInstance("SHA-256")
                .digest(salt + pin.toByteArray(Charsets.UTF_8))
            val entry = JSONObject()
                .put("salt", Base64.encodeToString(salt, Base64.NO_WRAP))
                .put("hash", Base64.encodeToString(digest, Base64.NO_WRAP))
            val all = JSONObject(prefs(c).getString(KEY_WORKER_PINS, "{}") ?: "{}")
            all.put(employeeId, entry)
            prefs(c).edit().putString(KEY_WORKER_PINS, all.toString()).commit()
        } catch (_: Exception) {
            false
        }
    }

    fun hasWorkerPin(c: Context, employeeId: String): Boolean {
        if (employeeId.isBlank()) return false
        return try {
            val all = JSONObject(prefs(c).getString(KEY_WORKER_PINS, "{}") ?: "{}")
            all.optJSONObject(employeeId)?.optString("hash").isNullOrBlank() == false
        } catch (_: Exception) {
            false
        }
    }

    /** Devuelve el employeeId cuyo PIN coincide, o null. Nunca guarda ni imprime el PIN. */
    fun verifyWorkerPin(c: Context, pin: String): String? {
        if (pin.length !in 4..8 || pin.any { !it.isDigit() }) return null
        return try {
            val all = JSONObject(prefs(c).getString(KEY_WORKER_PINS, "{}") ?: "{}")
            val keys = all.keys()
            while (keys.hasNext()) {
                val employeeId = keys.next()
                val entry = all.optJSONObject(employeeId) ?: continue
                val salt = try {
                    Base64.decode(entry.optString("salt"), Base64.NO_WRAP)
                } catch (_: Exception) {
                    continue
                }
                val expected = try {
                    Base64.decode(entry.optString("hash"), Base64.NO_WRAP)
                } catch (_: Exception) {
                    continue
                }
                if (salt.isEmpty() || expected.isEmpty()) continue
                val actual = MessageDigest.getInstance("SHA-256")
                    .digest(salt + pin.toByteArray(Charsets.UTF_8))
                if (MessageDigest.isEqual(expected, actual)) return employeeId
            }
            null
        } catch (_: Exception) {
            null
        }
    }

    // ---- Entrada / salida local (PIN) ----

    /** Entrada local. Si hay un turno abierto, devuelve AlreadyOpen y NO crea nada. */
    @Synchronized
    fun clockIn(
        c: Context,
        employeeId: String,
        nowTs: Long,
        shiftLabel: String = ""
    ): InResult {
        migrateProvisionalAttendance(c)
        val date = AttendanceCore.dayOf(nowTs)
        val day = loadDay(c, employeeId, date)
        val result = AttendanceCore.registerIn(
            day, employeeId, date, nowTs, shiftLabel,
            AttendanceCore.SOURCE_PIN_LOCAL, "", schedule(c, employeeId)
        )
        if (result is InResult.Created) saveDay(c, result.day)
        return result
    }

    /**
     * Salida local: cierra el mismo registro que abrió su entrada y
     * finaliza el día. Si la salida cruza la medianoche, el turno
     * abierto es el de ayer: se busca igual que en sincronización
     * ([resolveOutTarget], auditoría 2026-12-07 M9) y se cierra ese
     * día, en vez de dejarlo EN CURSO y guardar una salida huérfana hoy.
     */
    @Synchronized
    fun clockOut(
        c: Context,
        employeeId: String,
        nowTs: Long,
        shiftLabel: String = "",
        motive: String? = null
    ): OutResult {
        migrateProvisionalAttendance(c)
        val date = AttendanceCore.dayOf(nowTs)
        val day = loadDay(c, employeeId, date)
        val sched = schedule(c, employeeId)
        // Sin turno abierto hoy (o abierto después de la hora de
        // salida), la salida puede ser del turno de ayer.
        val target = resolveOutTarget(c, employeeId, date, "", day, nowTs)
        val (targetDay, targetDate) = target ?: (day to date)
        val result = AttendanceCore.registerOut(
            targetDay, employeeId, targetDate, nowTs, shiftLabel,
            AttendanceCore.SOURCE_PIN_LOCAL, "", motive, sched
        )
        val closedDay = when (result) {
            is OutResult.Closed -> AttendanceCore.finalizeDay(result.day, sched) ?: result.day
            is OutResult.Orphan -> AttendanceCore.finalizeDay(result.day, sched) ?: result.day
        }
        saveDay(c, closedDay)
        return when (result) {
            is OutResult.Closed -> {
                val shift = closedDay.shifts.firstOrNull { it.id == result.shift.id }
                    ?: result.shift
                OutResult.Closed(closedDay, shift)
            }
            is OutResult.Orphan -> {
                val shift = closedDay.shifts.firstOrNull { it.id == result.shift.id }
                    ?: result.shift
                OutResult.Orphan(closedDay, shift)
            }
        }
    }

    /**
     * Cierra un turno abierto con la hora que da el patrón (resolución de
     * una inconsistencia o de un turno sin cerrar). Queda como
     * CERRADA_POR_PATRON. False si no había turno abierto ese día.
     */
    @Synchronized
    fun resolveOpenShift(
        c: Context,
        employeeId: String,
        date: String,
        outTs: Long,
        motive: String = ""
    ): Boolean {
        migrateProvisionalAttendance(c)
        val day = loadDay(c, employeeId, date) ?: return false
        val open = day.shifts.firstOrNull { it.status == AttendanceCore.SHIFT_EN_CURSO }
            ?: return false
        val closed = AttendanceCore.closeOpenShift(day, open.id, outTs, motive) ?: return false
        val finalized = AttendanceCore.finalizeDay(closed, schedule(c, employeeId)) ?: closed
        return saveDay(c, finalized)
    }

    // ---- Sincronización (lo que llama SeneSyncAndroidBackend) ----

    /**
     * Aplica un evento AE. Nunca rechaza por perfil desconocido: el día se
     * guarda igual y el perfil puede llegar después por importación de
     * reportes. True si quedó guardado (también si el evento ya estaba
     * aplicado: la idempotencia es por eventId en el núcleo).
     */
    @Synchronized
    fun applySyncIn(
        c: Context,
        eventId: String,
        employeeId: String,
        date: String,
        hour: String,
        shiftLabel: String = "",
        // Retardo TAR del evento AE (auditoría 2026-12-07 M5): si viene
        // (> 0) se guarda tal cual en Asistencias; si no viene, el
        // núcleo lo recalcula con el horario local. Quien llama
        // (SeneSyncAndroidBackend.recordAttendanceIn) debe pasarlo.
        lateMinutes: Int = 0
    ): Boolean {
        migrateProvisionalAttendance(c)
        val ts = AttendanceCore.tsOf(date, hour)
        if (employeeId.isBlank() || date.length != 10 || ts <= 0L) return false
        return try {
            val sched = schedule(c, employeeId)
            val day = loadDay(c, employeeId, date)
            // 2026-12-27: AS de después de medianoche llegó antes que
            // el AE de ayer: la huérfana vive en el día siguiente.
            // Se mueve a este día y el núcleo la reconcilia con el
            // AE en un solo turno cerrado; no queda huérfana ni
            // turno abierto. Solo si el AE no estaba ya aplicado.
            val already = day != null && (AttendanceCore.hasEventId(day, eventId) ||
                day.shifts.any { it.inTs > 0L && it.inTs == AttendanceCore.stableTs(ts) })
            var baseDay = day
            if (!already) {
                val tomorrow = AttendanceCore.nextDay(date)
                val nextDay = if (tomorrow.isNotBlank()) loadDay(c, employeeId, tomorrow) else null
                val orphan = nextDay?.shifts?.firstOrNull {
                    it.status == AttendanceCore.SHIFT_SALIDA_SIN_ENTRADA &&
                        it.inTs <= 0L && it.outTs > ts && it.outTs - ts <= 24L * 3600000L
                }
                if (nextDay != null && orphan != null &&
                    day?.shifts?.none { it.status == AttendanceCore.SHIFT_SALIDA_SIN_ENTRADA } != false) {
                    val moved = orphan.copy(date = date)
                    baseDay = (day ?: AttendanceCore.DayRecord(employeeId, date, emptyList()))
                        .copy(shifts = (day?.shifts.orEmpty()) + moved)
                    val cleaned = nextDay.copy(shifts = nextDay.shifts.filter { it.id != orphan.id })
                    val cleanedFinal = AttendanceCore.finalizeDay(cleaned, sched) ?: cleaned
                    if (!saveDay(c, cleanedFinal)) return false
                }
            }
            val next = AttendanceCore.applySyncIn(baseDay, employeeId, date, ts, shiftLabel, eventId, sched, lateMinutes)
            val finalized = AttendanceCore.finalizeDay(next, sched) ?: next
            saveDay(c, finalized)
        } catch (_: Exception) {
            false
        }
    }

    /** Día anterior `yyyy-MM-dd` ("" si la fecha no es válida). */
    private fun previousDay(date: String): String {
        return try {
            val cal = Calendar.getInstance().apply {
                time = SimpleDateFormat("yyyy-MM-dd", Locale.US).parse(date) ?: return ""
                add(Calendar.DAY_OF_YEAR, -1)
            }
            SimpleDateFormat("yyyy-MM-dd", Locale.US).format(cal.time)
        } catch (_: Exception) {
            ""
        }
    }

    /**
     * Día al que pertenece una salida: el día del evento si tiene un turno
     * abierto que empezó antes que la salida; si no, el día anterior si
     * tiene uno abierto que empezó antes que la salida (cruce de
     * medianoche); si no, el día del evento y la salida queda huérfana,
     * como antes. Devuelve null si el evento ya estaba aplicado en alguno
     * de los dos días (idempotencia por eventId).
     *
     * Una salida solo puede cerrar un turno que empezó antes que ella
     * (F-26): si el turno abierto de hoy empezó después de la hora de
     * salida — el trabajador abrió un turno nuevo hoy dejando el de ayer
     * abierto —, la salida no es de hoy aunque hoy tenga turno abierto;
     * es del turno de ayer. Sin esta comprobación, la salida cerraba el
     * turno de hoy y el de ayer quedaba abierto para siempre.
     */
    private fun resolveOutTarget(
        c: Context,
        employeeId: String,
        date: String,
        eventId: String,
        day: DayRecord?,
        ts: Long
    ): Pair<DayRecord?, String>? {
        if (day != null && AttendanceCore.hasEventId(day, eventId)) return null
        val openBeforeOut: (AttendanceCore.ShiftRecord) -> Boolean = {
            it.status == AttendanceCore.SHIFT_EN_CURSO && (it.inTs <= 0L || it.inTs <= ts)
        }
        if (day?.shifts?.any(openBeforeOut) == true) return day to date
        // 2026-12-27: la salida busca el turno abierto más reciente
        // hasta 7 días atrás (medianoche y turno olvidado de más de
        // un día), no solo ayer. Sin abierto, queda huérfana hoy y
        // un AE posterior la reconcilia.
        var cursor = date
        for (back in 1..7) {
            cursor = previousDay(cursor)
            if (cursor.isBlank()) break
            val prev = loadDay(c, employeeId, cursor)
            if (prev != null && AttendanceCore.hasEventId(prev, eventId)) return null
            if (prev?.shifts?.any(openBeforeOut) == true) return prev to cursor
        }
        return day to date
    }

    /** Aplica un evento AS. Igual que [applySyncIn]: nunca rechaza por perfil desconocido. */
    @Synchronized
    fun applySyncOut(
        c: Context,
        eventId: String,
        employeeId: String,
        date: String,
        hour: String,
        shiftLabel: String = "",
        motive: String? = null
    ): Boolean {
        migrateProvisionalAttendance(c)
        val ts = AttendanceCore.tsOf(date, hour)
        if (employeeId.isBlank() || date.length != 10 || ts <= 0L) return false
        return try {
            val sched = schedule(c, employeeId)
            val day = loadDay(c, employeeId, date)
            // Si el día del evento no tiene turno abierto, la salida puede
            // ser del turno que empezó el día anterior y cruzó la medianoche
            // (2026-12-01: la salida de las 00:12 quedó como segundo turno
            // huérfano del martes, sin entrada, y el lunes quedó "En curso"
            // para siempre). En ese caso se cierra el turno del día anterior.
            // Y si el día del evento SÍ tiene turno abierto pero empezó
            // después de la hora de salida (F-26: apertura siguiente sin
            // cerrar el turno de ayer), la salida tampoco es de hoy: es
            // del turno de ayer. Sin turno abierto en ninguno de los dos
            // días, queda como salida sin entrada, como antes. La
            // idempotencia por eventId se revisa en los dos días para no
            // aplicar el mismo evento dos veces.
            val target = resolveOutTarget(c, employeeId, date, eventId, day, ts) ?: return true
            val (targetDay, targetDate) = target
            val next = AttendanceCore.applySyncOut(targetDay, employeeId, targetDate, ts, shiftLabel, eventId, motive, sched)
            val finalized = AttendanceCore.finalizeDay(next, sched) ?: next
            saveDay(c, finalized)
        } catch (_: Exception) {
            false
        }
    }

    /**
     * Repara los días ya guardados con un cierre que cruzó la medianoche
     * (F-17): si un día tiene una salida huérfana (sin entrada) y el día
     * anterior tiene un turno abierto, la salida cierra ese turno y la
     * huérfana se quita del día. Corre una sola vez (bandera propia): la
     * migración del log provisional ya corrió en el teléfono y no vuelve a
     * correr, así que sin este paso el lunes seguiría "En curso" y el
     * martes seguiría mostrando el segundo turno fantasma. No inventa
     * entradas: si el día anterior no tiene turno abierto, la huérfana se
     * deja como está para resolverla a mano. Tampoco toca la nómina: el
     * dinero ya estaba bien gracias a workedMillisOfShift; solo el registro
     * queda como debió quedar. Si algo falla a mitad, no se pone la
     * bandera y se reintenta en la próxima llamada (lo ya reparado no se
     * vuelve a tocar: la huérfana ya no está y el cierre ya lleva el
     * eventId de la salida).
     */
    private fun repairStoredCrossMidnightOrphans(c: Context) {
        if (prefs(c).getBoolean(KEY_REPAIRED_CROSS_MIDNIGHT, false)) return
        try {
            for (employeeId in attendanceWorkerIds(c)) {
                val days = loadDays(c, employeeId).toSortedMap()
                for ((date, day) in days) {
                    val orphans = day.shifts.filter {
                        it.status == AttendanceCore.SHIFT_SALIDA_SIN_ENTRADA && it.inTs <= 0L && it.outTs > 0L
                    }
                    if (orphans.isEmpty()) continue
                    val yesterday = previousDay(date)
                    if (yesterday.isBlank()) continue
                    var prev = loadDay(c, employeeId, yesterday) ?: continue
                    var changedPrev = false
                    var changedDay = false
                    var current = day
                    for (orphan in orphans) {
                        val open = prev.shifts.firstOrNull {
                            it.status == AttendanceCore.SHIFT_EN_CURSO && it.inTs > 0L
                        } ?: continue
                        // La salida tiene que ser después de la entrada del
                        // turno abierto; si no, no es su cierre y se deja.
                        if (orphan.outTs <= open.inTs) continue
                        val sched = schedule(c, employeeId)
                        val closed = AttendanceCore.applySyncOut(
                            prev, employeeId, yesterday, orphan.outTs,
                            orphan.shiftLabel, orphan.outEventId, orphan.motive.ifBlank { null }, sched
                        )
                        prev = AttendanceCore.finalizeDay(closed, sched) ?: closed
                        changedPrev = true
                        current = current.copy(shifts = current.shifts.filter { it.id != orphan.id })
                        changedDay = true
                    }
                    if (changedPrev) saveDay(c, prev)
                    if (changedDay) {
                        val finalized = AttendanceCore.finalizeDay(current, schedule(c, employeeId)) ?: current
                        saveDay(c, finalized)
                    }
                }
            }
            prefs(c).edit().putBoolean(KEY_REPAIRED_CROSS_MIDNIGHT, true).commit()
        } catch (_: Exception) {
            // Sin bandera: se reintenta en la próxima llamada.
        }
    }

    // ---- Migración del log provisional (una sola vez) ----

    /**
     * Migra el log provisional LOG_ATTENDANCE de SeneSyncStore a
     * attendance_days, en orden por ts. Idempotente por eventId (el núcleo
     * no vuelve a aplicar un evento ya guardado). Las filas del log NO se
     * borran: son el rastro crudo. La bandera "migrated_v1" solo se pone
     * cuando todas las filas se procesaron sin fallo de guardado, para que
     * un fallo a mitad reintente en la próxima llamada.
     */
    @Synchronized
    fun migrateProvisionalAttendance(c: Context): Boolean {
        // Primero se reparan los días ya guardados con un cierre que cruzó
        // la medianoche (F-17). La migración ya corrió una vez en el
        // teléfono y no vuelve a correr, así que este arreglo lleva su
        // propia bandera y corre aunque la migración ya esté hecha.
        repairStoredCrossMidnightOrphans(c)
        if (prefs(c).getBoolean(KEY_MIGRATED, false)) return true
        return try {
            val rows = SeneSyncStore.readLog(c, SeneSyncStore.LOG_ATTENDANCE)
            val ordered = (0 until rows.length())
                .mapNotNull { rows.optJSONObject(it) }
                .sortedBy { it.optLong("ts", 0L) }
            var allOk = true
            for (row in ordered) {
                val employeeId = row.optString("employeeId")
                val date = row.optString("date")
                if (employeeId.isBlank() || date.length != 10) continue
                val eventId = row.optString("eventId")
                val shift = row.optString("shift")
                val inHour = row.optString("inHour")
                val outHour = row.optString("outHour")
                val sched = schedule(c, employeeId)
                var day = loadDay(c, employeeId, date)
                if (inHour.isNotBlank()) {
                    val inTs = AttendanceCore.tsOf(date, inHour)
                    if (inTs > 0L) {
                        day = AttendanceCore.applySyncIn(
                            day, employeeId, date, inTs, shift, eventId, sched
                        )
                    }
                }
                if (outHour.isNotBlank()) {
                    val outTs = AttendanceCore.tsOf(date, outHour)
                    if (outTs > 0L) {
                        // La salida de una fila cerrada siempre trae
                        // outEventId; si faltara y la fila también trae
                        // entrada, no se puede reutilizar el eventId de la
                        // entrada (hasEventId lo daría por aplicado y se
                        // perdería el cierre), así que se deriva uno.
                        val outEventId = row.optString("outEventId").ifBlank {
                            if (inHour.isNotBlank()) "$eventId|OUT" else eventId
                        }
                        // La salida puede pertenecer al turno del día
                        // anterior (cruce de medianoche): misma búsqueda
                        // que applySyncOut (F-17). Sin ella, un cierre que
                        // aún esté en el log provisional volvería a quedar
                        // como salida huérfana en el día del evento.
                        val target = resolveOutTarget(c, employeeId, date, outEventId, day, outTs)
                        if (target != null) {
                            val (targetDay, targetDate) = target
                            val applied = AttendanceCore.applySyncOut(
                                targetDay, employeeId, targetDate, outTs, shift, outEventId,
                                row.optString("motive").ifBlank { null }, sched
                            )
                            if (targetDate == date) {
                                day = applied
                            } else {
                                // La salida cerró el turno del día anterior:
                                // se guarda ese día ahora; `day` sigue siendo
                                // el día del evento y se guarda abajo.
                                val fin = AttendanceCore.finalizeDay(applied, sched) ?: applied
                                if (!saveDay(c, fin)) allOk = false
                            }
                        }
                    }
                }
                val current = day ?: continue
                val finalized = AttendanceCore.finalizeDay(current, sched) ?: current
                if (!saveDay(c, finalized)) allOk = false
            }
            if (allOk) prefs(c).edit().putBoolean(KEY_MIGRATED, true).commit() else false
        } catch (_: Exception) {
            false
        }
    }

    // ---- Excepciones de día ----

    /** Marca un día como PERMISO o VACACIONES. False si el tipo no es válido.
     * [paid] es si va con goce de sueldo (orden del dueño 2026-12-06:
     * el patrón lo elige al aprobar cada día). */
    fun setException(
        c: Context,
        employeeId: String,
        date: String,
        type: String,
        motive: String,
        by: String,
        paid: Boolean = true
    ): Boolean {
        if (type != AttendanceCore.EXCEPTION_PERMISO &&
            type != AttendanceCore.EXCEPTION_VACACIONES
        ) return false
        // B15: fecha real, no solo formato. B13: semana ya pagada no
        // se toca. M8: licencia no vigente = solo lectura.
        if (employeeId.isBlank() || !AttendanceCore.validDate(date)) return false
        if (LicenseGate.isReadOnly(c)) return false
        if (payrollPaid(c, employeeId, date)) return false
        val base = loadDay(c, employeeId, date)
            ?: DayRecord(employeeId, date, emptyList())
        val updated = base.copy(
            exception = type,
            exceptionMotive = motive,
            exceptionBy = by,
            exceptionAtMillis = System.currentTimeMillis(),
            exceptionPaid = paid
        )
        return saveDay(c, updated)
    }

    /** ¿La nómina de la semana de esta fecha ya está PAGADA? (B13) */
    fun isPayrollPaidForDate(c: Context, employeeId: String, date: String): Boolean =
        payrollPaid(c, employeeId, date)

    /** Quita la excepción de un día. False si no había día o semana pagada. */
    fun clearException(c: Context, employeeId: String, date: String): Boolean {
        if (!AttendanceCore.validDate(date)) return false
        if (LicenseGate.isReadOnly(c)) return false
        if (payrollPaid(c, employeeId, date)) return false
        val day = loadDay(c, employeeId, date) ?: return false
        if (day.exception.isBlank()) return true
        val updated = day.copy(
            exception = AttendanceCore.EXCEPTION_NONE,
            exceptionMotive = "",
            exceptionBy = "",
            exceptionAtMillis = 0L,
            exceptionPaid = true
        )
        return saveDay(c, updated)
    }

    // ---- Correcciones ----

    private fun payDayNumber(value: String): Int = when (value.trim().lowercase(Locale("es", "MX"))) {
        "domingo" -> Calendar.SUNDAY
        "lunes" -> Calendar.MONDAY
        "martes" -> Calendar.TUESDAY
        "miércoles", "miercoles" -> Calendar.WEDNESDAY
        "jueves" -> Calendar.THURSDAY
        "viernes" -> Calendar.FRIDAY
        "sábado", "sabado" -> Calendar.SATURDAY
        else -> Calendar.MONDAY
    }

    /** Fin de semana (día de pago) del periodo al que pertenece una fecha. Igual que OwnerPayrollStore.periodForDate. */
    private fun periodForDate(value: String, payDay: Int): String {
        val date = try {
            SimpleDateFormat("yyyy-MM-dd", Locale.US).apply { isLenient = false }.parse(value)
        } catch (_: Exception) {
            null
        } ?: return ""
        val cal = Calendar.getInstance().apply { time = date }
        val delta = (payDay - cal.get(Calendar.DAY_OF_WEEK) + 7) % 7
        cal.add(Calendar.DAY_OF_YEAR, delta)
        return SimpleDateFormat("yyyy-MM-dd", Locale.US).format(cal.time)
    }

    /** ¿La nómina del periodo de esta fecha ya está PAGADA? */
    private fun payrollPaid(c: Context, employeeId: String, date: String): Boolean {
        return try {
            val profile = OwnerPayrollStore.profile(c, employeeId) ?: return false
            val period = periodForDate(date, payDayNumber(profile.payDay))
            if (period.isBlank()) return false
            OwnerPayrollStore.payrolls(c, employeeId)
                .any { it.period == period && it.status == "PAGADA" }
        } catch (_: Exception) {
            false
        }
    }

    /**
     * Corrige un turno. Con nómina PAGADA no se toca el día vivo: la
     * corrección queda guardada con applied=false. Sin nómina pagada se
     * aplica, se finaliza el día y se guardan día + corrección.
     */
    @Synchronized
    fun applyCorrection(
        c: Context,
        employeeId: String,
        date: String,
        shiftId: String,
        newInTs: Long,
        newOutTs: Long,
        motive: String,
        by: String
    ): CorrectionResult {
        val day = loadDay(c, employeeId, date)
        val paid = payrollPaid(c, employeeId, date)
        val result = AttendanceCore.applyCorrection(
            day, shiftId, newInTs, newOutTs, motive, by,
            System.currentTimeMillis(), paid, schedule(c, employeeId)
        )
        when (result) {
            is CorrectionResult.Applied -> {
                val sched = schedule(c, employeeId)
                val finalized = AttendanceCore.finalizeDay(result.day, sched) ?: result.day
                if (!saveDay(c, finalized)) return result
                saveCorrection(c, result.correction)
                return CorrectionResult.Applied(finalized, result.correction)
            }
            is CorrectionResult.BlockedByPaidPayroll -> {
                saveCorrection(c, result.correction)
                return result
            }
            is CorrectionResult.NotFound -> return result
        }
    }

    private fun saveCorrection(c: Context, correction: Correction): Boolean {
        return try {
            val arr = try {
                JSONArray(prefs(c).getString(KEY_CORRECTIONS, "[]") ?: "[]")
            } catch (_: Exception) {
                JSONArray()
            }
            arr.put(mapToJson(AttendanceCore.correctionToMap(correction)))
            prefs(c).edit().putString(KEY_CORRECTIONS, arr.toString()).commit()
        } catch (_: Exception) {
            false
        }
    }

    /** Historial de correcciones; si se pasa employeeId, solo las de ese trabajador. */
    fun corrections(c: Context, employeeId: String? = null): List<Correction> {
        return try {
            val arr = JSONArray(prefs(c).getString(KEY_CORRECTIONS, "[]") ?: "[]")
            (0 until arr.length()).mapNotNull { i ->
                val raw = arr.optJSONObject(i) ?: return@mapNotNull null
                AttendanceCore.correctionFromMap(jsonToMap(raw))
            }.filter { employeeId.isNullOrBlank() || it.employeeId == employeeId }
        } catch (_: Exception) {
            emptyList()
        }
    }

    // ---- Resúmenes ----

    private fun parseWorkDays(raw: String): Set<String> {
        return raw.split(Regex("[,;|]")).map {
            it.trim().lowercase(Locale("es", "MX"))
                .replace("á", "a").replace("é", "e").replace("í", "i")
                .replace("ó", "o").replace("ú", "u")
        }.filter { it.isNotBlank() }.toSet()
    }

    /**
     * Jornada esperada del día: la del horario configurado, o la del perfil
     * (horas por día) cuando no hay horario. Nunca se inventa un horario:
     * sin horario, la medida es la jornada del perfil, no las 08:00.
     * Turno nocturno (salida <= entrada): la salida es del día siguiente,
     * así que la jornada es exit + 24 h - entry (auditoría 2026-12-07 M8).
     */
    fun expectedMillisPerDay(sched: Schedule?, hours: Int): Long {
        if (sched != null) {
            val entry = AttendanceCore.hourToMinutes(sched.entryHour)
            val exit = AttendanceCore.hourToMinutes(sched.exitHour)
            if (entry >= 0 && exit >= 0) {
                val minutes = (exit - entry + 1440) % 1440
                if (minutes > 0) return minutes.toLong() * 60_000L
            }
        }
        return hours.coerceIn(1, 24).toLong() * 60 * 60_000L
    }

    /**
     * Fecha desde la que el trabajador puede tener faltas: su primer
     * inicio de turno; la creación de su perfil es la referencia de ese
     * primer inicio y, si no se guardó, la evidencia más antigua DE ESTE
     * PERFIL (primer día guardado). "" si no hay nada: esos días no son
     * falta, son sin registro. Nunca se inventa una fecha ni se usan los
     * días de otro trabajador (decisión del dueño 2026-12-02).
     */
    fun effectiveStartDate(profile: OwnerPayrollStore.Profile?, days: Map<String, DayRecord>): String {
        return AttendanceCore.effectiveStartDate(
            profile?.createdAt.orEmpty(), profile?.firstShiftAt.orEmpty(),
            days.keys.minOrNull().orEmpty()
        )
    }

    /** Lo mismo, cargando los días guardados del trabajador. */
    fun effectiveStartDate(c: Context, employeeId: String, profile: OwnerPayrollStore.Profile?): String {
        val days = try { loadDays(c, employeeId) } catch (_: Exception) { emptyMap() }
        return effectiveStartDate(profile, days)
    }

    fun periodSummary(
        c: Context,
        employeeId: String,
        startDate: String,
        endDate: String
    ): PeriodSummary {
        val days = loadDays(c, employeeId)
        val profile = try { OwnerPayrollStore.profile(c, employeeId) } catch (_: Exception) { null }
        val workDays = parseWorkDays(profile?.workDays.orEmpty())
        val sched = schedule(c, employeeId)
        return AttendanceCore.periodSummary(
            days, startDate, endDate, workDays, today(),
            expectedMillisPerDay(sched, profile?.hours ?: 9),
            effectiveStartDate(profile, days)
        )
    }

    /** Resumen mensual de un trabajador (días, horas, adicionales, faltas, cierres anticipados). */
    fun monthSummary(
        c: Context,
        employeeId: String,
        startDate: String,
        endDate: String
    ): AttendanceCore.MonthSummary {
        val days = loadDays(c, employeeId)
        val profile = try { OwnerPayrollStore.profile(c, employeeId) } catch (_: Exception) { null }
        val workDays = parseWorkDays(profile?.workDays.orEmpty())
        val sched = schedule(c, employeeId)
        return AttendanceCore.monthSummary(
            days, startDate, endDate, workDays, today(),
            expectedMillisPerDay(sched, profile?.hours ?: 9),
            effectiveStartDate(profile, days)
        )
    }

    /** Totales del panel del patrón para una fecha (todos los perfiles). */
    fun panelTotals(c: Context, date: String): PanelTotals {
        val profiles = try { OwnerPayrollStore.profiles(c) } catch (_: Exception) { emptyList() }
        val daysByWorker = linkedMapOf<String, DayRecord?>()
        val workDaysByWorker = linkedMapOf<String, Set<String>>()
        val createdByWorker = linkedMapOf<String, String>()
        for (profile in profiles) {
            val days = try { loadDays(c, profile.id) } catch (_: Exception) { emptyMap() }
            // El día se lee como antes (loadDay); los días completos solo
            // aportan la evidencia del primer día guardado.
            daysByWorker[profile.id] = try { loadDay(c, profile.id, date) } catch (_: Exception) { days[date] }
            workDaysByWorker[profile.id] = parseWorkDays(profile.workDays)
            createdByWorker[profile.id] = effectiveStartDate(profile, days)
        }
        return AttendanceCore.panelTotals(daysByWorker, date, today(), workDaysByWorker, createdByWorker)
    }

    /** Hoy en "yyyy-MM-dd". */
    fun today(): String =
        SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date())

    // ---- Reporte en texto plano ----

    private fun formatMillis(millis: Long): String {
        val totalMinutes = millis / 60_000L
        return "${totalMinutes / 60}h ${"%02d".format(totalMinutes % 60)}m"
    }

    /** Un día del reporte, ya separado para mostrarlo como su propia
     * tarjeta (2026-12-05, orden del dueño: que cada día se diferencie
     * del otro). Mismos datos que dayLine, sin texto armado: título
     * ("Miércoles 1 dic"), estado ("Jornada completada"), motivo de
     * permiso/vacaciones, un grupo de líneas por turno ("Entrada 22:13",
     * "Salida 10:48", "Retardo 5 min") y la duración ("12h 35m"). */
    data class ReportDay(
        val title: String,
        val status: String,
        val motive: String = "",
        val shifts: List<List<String>> = emptyList(),
        val duration: String = "",
        // Turnos crudos para el texto compartido (detectar salida al
        // día siguiente y duración por turno sin re-parsar texto).
        val shiftsRaw: List<AttendanceCore.ShiftRecord> = emptyList()
    )

    /** Un trabajador del reporte: sus días y su resumen con etiquetas. */
    data class ReportWorker(
        val name: String,
        val days: List<ReportDay>,
        val summary: List<Pair<String, String>>
    )

    private fun dayReport(
        day: DayRecord?,
        date: String,
        today: String,
        scheduled: Boolean,
        expectedMillis: Long,
        faltaStartDate: String = ""
    ): ReportDay? {
        val status = AttendanceCore.dayStatus(day, date, today, scheduled, expectedMillis, faltaStartDate)
        if (day == null && !scheduled) return null
        if (day == null && date >= today) return null
        if (day != null && day.shifts.isEmpty() && day.exception.isBlank() && !scheduled) return null
        // Título legible igual que el texto compartido ("Miércoles 1 dic"),
        // no en ISO (auditoría 2026-12-07 L-1).
        val title = dayNameDisplay(date).let { name ->
            if (name.isNotBlank()) "$name ${shortDate(date)}" else shortDate(date)
        }
        val statusLabel = AttendanceCore.dayStatusLabel(status)
        // Un día con permiso/vacaciones Y turnos trabajados muestra los
        // turnos también: antes se perdían en tarjeta y en compartir
        // (auditoría 2026-12-07 L-2).
        if (day != null && day.shifts.isNotEmpty()) {
            val shifts = day.shifts.map { shift ->
                val parts = mutableListOf(
                    "Entrada ${AttendanceCore.displayInHour(shift)}",
                    "Salida ${AttendanceCore.displayOutHour(shift)}"
                )
                if (shift.late) parts.add("Retardo ${shift.lateMinutes} min")
                parts
            }
            // El total solo suma turnos cerrados: con un turno EN CURSO
            // se dice que es parcial (auditoría 2026-12-07 L-8).
            val partial = day.shifts.any { it.status == AttendanceCore.SHIFT_EN_CURSO }
            val duration = formatMillis(AttendanceCore.workedMillis(day)) +
                if (partial) " (parcial)" else ""
            return ReportDay(
                title, statusLabel,
                motive = day.exceptionMotive,
                shifts = shifts,
                duration = duration,
                shiftsRaw = day.shifts
            )
        }
        if (day?.exception?.isNotBlank() == true) {
            return ReportDay(title, statusLabel, motive = day.exceptionMotive)
        }
        return ReportDay(title, statusLabel)
    }

    // ---- Texto para compartir (WhatsApp) ----
    // Día en negrita (*Lunes*), fecha corta ("1 dic"), horas con
    // flecha y (+1) cuando la salida es al día siguiente, turnos
    // separados cuando hay más de uno, resumen uno por línea.
    // Orden del dueño 2026-12-07.

    private fun dayNameDisplay(date: String): String = when (AttendanceCore.dayOfWeekName(date)) {
        "lunes" -> "Lunes"
        "martes" -> "Martes"
        "miercoles" -> "Miércoles"
        "jueves" -> "Jueves"
        "viernes" -> "Viernes"
        "sabado" -> "Sábado"
        "domingo" -> "Domingo"
        else -> ""
    }

    private fun shortDate(date: String): String {
        // "2026-12-01" -> "1 dic"
        val parts = date.split("-")
        if (parts.size != 3) return date
        val day = parts[2].toIntOrNull()?.toString() ?: return date
        val month = when (parts[1].toIntOrNull()) {
            1 -> "ene"; 2 -> "feb"; 3 -> "mar"; 4 -> "abr"
            5 -> "may"; 6 -> "jun"; 7 -> "jul"; 8 -> "ago"
            9 -> "sep"; 10 -> "oct"; 11 -> "nov"; 12 -> "dic"
            else -> return date
        }
        return "$day $month"
    }

    private fun shortDateWithYear(date: String): String {
        // "2026-12-05" -> "5 dic 2026"
        val parts = date.split("-")
        if (parts.size != 3) return date
        return "${shortDate(date)} ${parts[0]}"
    }

    private fun shiftShareText(shift: AttendanceCore.ShiftRecord): String {
        val inHour = AttendanceCore.displayInHour(shift)
        val outHour = AttendanceCore.displayOutHour(shift)
        val sb = StringBuilder()
        sb.append(inHour).append(" → ").append(outHour)
        if (shift.inTs > 0L && shift.outTs > 0L &&
            AttendanceCore.dayOf(shift.outTs) != AttendanceCore.dayOf(shift.inTs)
        ) {
            sb.append(" (+1)")
        }
        if (shift.inTs > 0L && shift.outTs > 0L) {
            sb.append(" · ").append(formatMillis((shift.outTs - shift.inTs).coerceAtLeast(0L)))
        }
        if (shift.late) sb.append(" · Retardo ${shift.lateMinutes} min")
        return sb.toString()
    }

    private fun dayLine(
        day: DayRecord?,
        date: String,
        today: String,
        scheduled: Boolean,
        expectedMillis: Long,
        faltaStartDate: String = ""
    ): String? {
        // El texto para compartir se arma desde el mismo día
        // estructurado, para que nunca se desincronice de las tarjetas.
        val r = dayReport(day, date, today, scheduled, expectedMillis, faltaStartDate) ?: return null
        val dayName = dayNameDisplay(date)
        val head = if (dayName.isNotBlank()) "*$dayName* ${shortDate(date)}" else shortDate(date)
        val label = StringBuilder()
        if (r.motive.isNotBlank()) {
            label.append(head).append(": ").append(r.status).append(" · ").append(r.motive)
            // Día con permiso/vacaciones Y turnos: las horas trabajadas
            // también se comparten (auditoría 2026-12-07 L-2).
            if (r.shiftsRaw.isNotEmpty()) {
                r.shiftsRaw.forEachIndexed { idx, shift ->
                    label.append("\n  Turno ${idx + 1}: ").append(shiftShareText(shift))
                }
                if (r.duration.isNotBlank()) label.append("\n  Total: ").append(r.duration)
            }
            return label.toString()
        }
        if (r.shiftsRaw.isNotEmpty()) {
            val showStatus = r.status != "Jornada completada"
            if (r.shiftsRaw.size == 1) {
                label.append(head).append(": ")
                if (showStatus) label.append(r.status).append(" · ")
                label.append(shiftShareText(r.shiftsRaw[0]))
                return label.toString()
            }
            label.append(head).append(":")
            if (showStatus) label.append(" ").append(r.status)
            r.shiftsRaw.forEachIndexed { idx, shift ->
                label.append("\n  Turno ${idx + 1}: ").append(shiftShareText(shift))
            }
            if (r.duration.isNotBlank()) label.append("\n  Total: ").append(r.duration)
            return label.toString()
        }
        label.append(head).append(": ").append(r.status)
        return label.toString()
    }

    /**
     * Texto plano del periodo. Sin datos inventados: solo días cargados,
     * faltas calculadas por el núcleo y el resumen del periodo. "Sin datos"
     * cuando no hay nada que mostrar.
     */
    fun buildReportText(
        c: Context,
        employeeId: String? = null,
        startDate: String,
        endDate: String
    ): String {
        val today = today()
        val profiles = try { OwnerPayrollStore.profiles(c) } catch (_: Exception) { emptyList() }
        val profileById = profiles.associateBy { it.id }
        val workerIds = if (!employeeId.isNullOrBlank()) {
            listOf(employeeId)
        } else {
            (profiles.map { it.id } + attendanceWorkerIds(c)).distinct().sorted()
        }
        val out = StringBuilder()
        var anyData = false
        for (workerId in workerIds) {
            val profile = profileById[workerId]
            // B17 + auditoría 2026-12-07 L-9: sin nombre nunca se
            // muestra el id crudo en la cabecera, sea corto o largo.
            val name = profile?.name?.trim()?.takeIf { it.isNotEmpty() }
                ?: "Sin datos"
            val days = loadDays(c, workerId)
            val workDays = parseWorkDays(profile?.workDays.orEmpty())
            val sched = schedule(c, workerId)
            val expected = expectedMillisPerDay(sched, profile?.hours ?: 9)
            val start = effectiveStartDate(profile, days)
            val lines = mutableListOf<String>()
            var current = startDate
            while (current <= endDate && current.isNotBlank()) {
                val day = days[current]
                val scheduled = AttendanceCore.dayOfWeekName(current) in workDays
                val line = dayLine(day, current, today, scheduled, expected, start)
                if (line != null) {
                    lines.add(line)
                    anyData = true
                }
                current = AttendanceCore.nextDay(current)
            }
            val summary = AttendanceCore.periodSummary(
                days, startDate, endDate, workDays, today, expected, start
            )
            if (lines.isEmpty() && summary.workedDays == 0 && summary.absenceCount == 0 &&
                summary.permissionDays == 0 && summary.vacationDays == 0
            ) {
                continue
            }
            anyData = true
            out.append("TRABAJADOR: ").append(name).append("\n")
            out.append("Semana ").append(shortDate(startDate)).append(" – ")
                .append(shortDateWithYear(endDate)).append("\n\n")
            for (line in lines) out.append(line).append("\n")
            out.append("\nResumen\n")
                .append("Días trabajados: ").append(summary.workedDays).append("\n")
                .append("Turnos: ").append(summary.shifts).append("\n")
                .append("Horas: ").append(formatMillis(summary.hoursMillis)).append("\n")
                .append("Retardos: ").append(summary.lateCount).append("\n")
                .append("Faltas: ").append(summary.absenceCount).append("\n")
                .append("Incompletos: ").append(summary.incompleteDays).append("\n")
                .append("Permisos: ").append(summary.permissionDays).append("\n")
                .append("Vacaciones: ").append(summary.vacationDays).append("\n\n")
        }
        if (!anyData) return "Sin datos"
        return out.toString().trimEnd()
    }

    /**
     * Reporte estructurado para la pantalla: un trabajador con sus días
     * y su resumen con etiquetas. Mismos datos y mismas reglas que
     * [buildReportText] (mismo recorrido, mismo salto de trabajadores
     * sin datos); el texto para compartir no cambia.
     */
    fun buildReport(
        c: Context,
        employeeId: String? = null,
        startDate: String,
        endDate: String
    ): List<ReportWorker> {
        val today = today()
        val profiles = try { OwnerPayrollStore.profiles(c) } catch (_: Exception) { emptyList() }
        val profileById = profiles.associateBy { it.id }
        val workerIds = if (!employeeId.isNullOrBlank()) {
            listOf(employeeId)
        } else {
            (profiles.map { it.id } + attendanceWorkerIds(c)).distinct().sorted()
        }
        val out = mutableListOf<ReportWorker>()
        for (workerId in workerIds) {
            val profile = profileById[workerId]
            // B17 + auditoría 2026-12-07 L-9: sin nombre nunca se
            // muestra el id crudo en la cabecera, sea corto o largo.
            val name = profile?.name?.trim()?.takeIf { it.isNotEmpty() }
                ?: "Sin datos"
            val days = loadDays(c, workerId)
            val workDays = parseWorkDays(profile?.workDays.orEmpty())
            val sched = schedule(c, workerId)
            val expected = expectedMillisPerDay(sched, profile?.hours ?: 9)
            val start = effectiveStartDate(profile, days)
            val reportDays = mutableListOf<ReportDay>()
            var current = startDate
            while (current <= endDate && current.isNotBlank()) {
                val day = days[current]
                val scheduled = AttendanceCore.dayOfWeekName(current) in workDays
                val r = dayReport(day, current, today, scheduled, expected, start)
                if (r != null) reportDays.add(r)
                current = AttendanceCore.nextDay(current)
            }
            val summary = AttendanceCore.periodSummary(
                days, startDate, endDate, workDays, today, expected, start
            )
            if (reportDays.isEmpty() && summary.workedDays == 0 && summary.absenceCount == 0 &&
                summary.permissionDays == 0 && summary.vacationDays == 0
            ) {
                continue
            }
            val summaryLines = listOf(
                "Días trabajados" to summary.workedDays.toString(),
                "Turnos" to summary.shifts.toString(),
                "Horas" to formatMillis(summary.hoursMillis),
                "Retardos" to summary.lateCount.toString(),
                "Faltas" to summary.absenceCount.toString(),
                "Incompletos" to summary.incompleteDays.toString(),
                "Permisos" to summary.permissionDays.toString(),
                "Vacaciones" to summary.vacationDays.toString()
            )
            out.add(ReportWorker(name, reportDays, summaryLines))
        }
        return out
    }
}
