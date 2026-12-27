package com.sene.admin

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.widget.Toast
import androidx.activity.result.ActivityResultLauncher
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.sene.admin.SeneSyncProtocol.SyncEvent
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/**
 * Avisos al dueño (orden del dueño 2026-12-03 19:06 y 19:07 CST):
 * SeneAdmin avisa de lo más importante cuando llega por sync, sin que el
 * dueño tenga que abrir la app para enterarse. Solo estos 3 avisos,
 * nada más:
 * 1. Nueva solicitud de préstamo o de consumo (PR / CO): hay que
 *    autorizarla. Al tocarla se abre Nómina en SOLICITUDES DE
 *    TRABAJADORES.
 * 2. Turno cerrado (CC): al tocarlo se abre la caja del día del cierre
 *    (CAJA por fecha).
 * 3. Un trabajador inició su turno (AE): al tocarlo se abre su
 *    asistencia (Asistencias, detalle del trabajador). Si llegó tarde,
 *    el aviso dice cuántos minutos tarde (campo TAR del AE, calculado
 *    en VENTAS con su horario fijo): "Mónica inició su turno 15
 *    minutos tarde."
 *
 * El aviso se dispara en SeneSyncReceiver, justo cuando el aplicador
 * confirma un evento NUEVO (SeneSyncApplier, onNewEvent): un evento que
 * ya estaba guardado se salta sin avisar, y un reintento del servidor
 * tampoco vuelve a avisar. Además cada aviso queda anotado por ID de
 * evento en estas preferencias (KEY_NOTIFIED_IDS): un mismo evento
 * nunca se avisa dos veces. Esta lista es aparte de las marcas de sync
 * (SeneSyncStore): esas se olvidan al confirmar el ACK y no servirían
 * para no repetir avisos.
 *
 * Todo es best-effort y con try/catch: si algo falla (sin permiso, sin
 * nombre, sin cantidad...), la app sigue igual y el sync no se rompe.
 * Nunca se inventa un nombre ni una cantidad: si falta el dato, el
 * texto sale en neutro, sin el dato. Nunca se muestra "null" ni se
 * cierra la app por un aviso.
 *
 * Permiso (Android 13 en adelante): para avisar hace falta el permiso
 * de notificaciones. La primera vez que un aviso no se pudo mostrar
 * por falta de permiso, queda anotado (KEY_PERMISSION_NEEDED) y la
 * próxima vez que el dueño abra el tablero MainActivity le pregunta
 * UNA sola vez, con palabras sencillas. Si dice que no, no se le
 * vuelve a preguntar y la app sigue igual, solo sin avisos; los avisos
 * que no se pudieron mostrar se ven en el tablero (L43).
 */
object SeneNotifier {

    // M24 (auditoría 2026-12-27): IDs nuevos _v2. Android recuerda la
    // importancia de un canal borrado si se recrea con el mismo ID, así
    // que borrar y recrear el viejo no subía la importancia en
    // instalaciones viejas; un ID nuevo sí nace en importancia alta.
    const val CHANNEL_ID = "sene_avisos_v2"
    /** Canal del aviso de cierre de turno: importancia alta y sonido (M34). */
    const val CHANNEL_CLOSE_ID = "sene_cierre_turno_v2"
    private const val OLD_CHANNEL_ID = "sene_avisos"
    private const val OLD_CHANNEL_CLOSE_ID = "sene_cierre_turno"

    /**
     * M27 (auditoría 2026-12-27): candado único de avisos. Dos push a la
     * vez no pueden repetir un aviso ni pisarse el número. Es
     * reentrante: notify/flush llaman a notificationIdFor ya con el
     * candado tomado. Residual: el Worker de respaldo podría correr el
     * sync a la vez que un push; el aviso ya no se repite ni se pisa
     * por este candado, pero cerrar también el sync exigiría tocar
     * SeneSyncReceiver (fuera de este bloque).
     */
    private val lock = Any()

    private const val PREFS = "sene_admin_notifier_v1"
    private const val KEY_NOTIFIED_IDS = "notified_event_ids"
    private const val KEY_PERMISSION_ASKED = "permission_asked"
    private const val KEY_PERMISSION_NEEDED = "permission_needed"
    /** Avisos que no se pudieron mostrar por falta de permiso (A16). */
    private const val KEY_PENDING_NOTICES = "pending_notices"
    /** Número de aviso por evento, para no repetir ni pisar (B28). */
    private const val KEY_NOTIFICATION_IDS = "notification_ids"
    private const val KEY_NOTIFICATION_SEQ = "notification_seq"
    private const val KEEP_IDS = 2000
    private const val KEEP_PENDING_NOTICES = 200
    /** Avisos viejos descartados al llenarse la cola (L44). */
    private const val KEY_PENDING_DISCARDED = "pending_notices_discarded"

    /** Un aviso guardado porque no se pudo mostrar todavía (A16). */
    data class PendingNotice(val id: String, val type: String, val text: String, val tsMillis: Long, val target: String = "")

    /**
     * Texto del aviso. Puro, sin Android: se puede probar sin teléfono.
     * [workerName] es el nombre real del trabajador, o null si no se
     * conoce; [amountText] es la cantidad ya con formato ("$500.00"),
     * o null si no se conoce; [lateMinutes] son los minutos de retardo
     * al iniciar el turno (campo TAR del AE), o null si llegó a tiempo
     * o no se sabe. Si falta un dato, el texto sale en neutro sin ese
     * dato. Null si el tipo no tiene aviso (solo PR, CO, CC, AE).
     */
    fun notificationText(type: String, workerName: String?, amountText: String?, lateMinutes: Int? = null, expectedAmountText: String? = null, eventTimeText: String? = null): String? {
        val name = workerName?.trim()?.takeIf { it.isNotEmpty() }
        val amount = amountText?.trim()?.takeIf { it.isNotEmpty() }
        val expected = expectedAmountText?.trim()?.takeIf { it.isNotEmpty() }
        val base = when (type) {
            "PR", "CO" -> {
                val what = if (type == "PR") "préstamo" else "consumo"
                when {
                    name != null && amount != null ->
                        "Nueva solicitud de $what: $name pide $amount. Toca para autorizar."
                    name != null ->
                        "Nueva solicitud de $what de $name. Toca para autorizar."
                    amount != null ->
                        "Nueva solicitud de $what: $amount. Toca para autorizar."
                    else -> "Nueva solicitud de $what. Toca para autorizar."
                }
            }
            // B29: si el cierre no trae lo contado, lo esperado NO se
            // presenta como la caja real: "se esperaban $X".
            "CC" -> when {
                amount != null -> "Turno cerrado: la caja quedó en $amount."
                expected != null -> "Turno cerrado: se esperaban $expected."
                else -> "Turno cerrado."
            }
            "AE" -> {
                val late = lateMinutes?.takeIf { it > 0 }
                val lateText = late?.let { if (it == 1) "1 minuto tarde" else "$it minutos tarde" }
                when {
                    name != null && lateText != null -> "$name inició su turno $lateText."
                    name != null -> "$name inició su turno."
                    lateText != null -> "Un trabajador inició su turno $lateText."
                    else -> "Un trabajador inició su turno."
                }
            }
            else -> null
        }
        // M28 (auditoría 2026-12-27): hora del evento, para que un aviso
        // tardío no parezca de ahora. Parámetro opcional al final: las
        // llamadas y pruebas anteriores no cambian.
        val eventTime = eventTimeText?.trim()?.takeIf { it.isNotEmpty() }
        // La hora ya puede terminar en punto ("9:05 a. m."): no se
        // agrega otro, para que no salga "a. m..".
        val suffix = if (eventTime?.endsWith(".") == true) "" else "."
        return if (base == null || eventTime == null) base else "$base Evento: $eventTime$suffix"
    }

    /**
     * M28: hora del evento en palabras simples ("27 dic, 9:05 a. m.").
     * Puro salvo la zona que se le pase; null si no hay hora válida.
     */
    fun formatEventTime(tsMillis: Long, timeZone: TimeZone = TimeZone.getDefault()): String? {
        if (tsMillis <= 0L) return null
        return try {
            SimpleDateFormat("d MMM, h:mm a", Locale("es", "MX")).apply {
                this.timeZone = timeZone
            }.format(Date(tsMillis))
        } catch (_: Exception) {
            null
        }
    }

    /**
     * M29 (auditoría 2026-12-27): texto para la pantalla bloqueada, sin
     * nombre ni cantidad. Puro. Null si el tipo no tiene aviso.
     */
    fun publicNotificationText(type: String): String? = when (type) {
        "PR", "CO" -> "Nueva solicitud pendiente. Toca para revisar."
        "CC" -> "Turno cerrado."
        "AE" -> "Inicio de turno registrado."
        else -> null
    }

    /**
     * B19 (auditoría 2026-12-27): avisos que se muestran en la tarjeta
     * del tablero: máximo [max], los más recientes (la cola guarda los
     * viejos primero). Puro.
     */
    fun visiblePendingNotices(list: List<PendingNotice>, max: Int = 10): List<PendingNotice> =
        if (max <= 0) emptyList() else list.takeLast(max)

    /**
     * Avisa por un evento recién aplicado. True si el aviso se mostró.
     * Se llama solo para eventos nuevos (ver SeneSyncReceiver): si el
     * evento ya se avisó antes, no se repite.
     */
    fun notifyForEvent(context: Context, event: SyncEvent): Boolean =
        synchronized(lock) { notifyForEventLocked(context, event) }

    private fun notifyForEventLocked(context: Context, event: SyncEvent): Boolean {
        return try {
            val app = context.applicationContext
            if (event.type != "PR" && event.type != "CO" &&
                event.type != "CC" && event.type != "AE"
            ) return false
            if (alreadyNotified(app, event.id)) return false
            // Nombre real del trabajador (del perfil que ya llegó por TR)
            // y cantidad real del evento. Si falta el dato, el texto sale
            // en neutro: nunca se inventa nada.
            val workerName = when (event.type) {
                "PR", "CO", "AE" -> workerName(app, event.field("EMP"))
                else -> null
            }
            // Cierre de caja (B29): lo contado (CON) es lo que quedó
            // en la caja; lo esperado (ESP) solo se usa para decir
            // "se esperaban $X", nunca como caja real.
            val countedCents: Long? = if (event.type == "CC") event.money("CON") else null
            val expectedCents: Long? = if (event.type == "CC") event.money("ESP") else null
            val amountCents: Long? = when (event.type) {
                "PR", "CO" -> event.money("IMP")
                "CC" -> countedCents
                else -> null
            }
            val amountText = amountCents?.let {
                try { OwnerPayrollStore.money(it) } catch (_: Exception) { null }
            }
            val expectedText = expectedCents?.let {
                try { OwnerPayrollStore.money(it) } catch (_: Exception) { null }
            }
            // Retardo al iniciar el turno (campo TAR del AE, calculado en
            // VENTAS con el horario fijo): solo si llegó tarde. Sin TAR
            // el aviso sale como antes, sin el retardo.
            val lateMinutes = if (event.type == "AE") event.intField("TAR")?.takeIf { it > 0 } else null
            val text = notificationText(event.type, workerName, amountText, lateMinutes, expectedText, formatEventTime(event.tsMillis)) ?: return false
            // Android 13 en adelante: sin permiso no se puede avisar.
            // A16: el aviso NO se pierde: queda en la cola de
            // pendientes y se muestra cuando el dueño conceda el
            // permiso (o se ve en el tablero). Queda anotado que hizo
            // falta el permiso para preguntárselo al dueño la próxima
            // vez que abra la app.
            if (Build.VERSION.SDK_INT >= 33 &&
                ContextCompat.checkSelfPermission(
                    app, Manifest.permission.POST_NOTIFICATIONS
                ) != PackageManager.PERMISSION_GRANTED
            ) {
                markPermissionNeeded(app)
                queuePendingNotice(app, event, text)
                return false
            }
            ensureChannel(app)
            val manager = app.getSystemService(Context.NOTIFICATION_SERVICE)
                as? NotificationManager ?: return false
            manager.notify(notificationIdFor(app, event), buildNotification(app, event, text))
            markNotified(app, event.id)
            true
        } catch (_: Exception) {
            // Un aviso nunca debe romper el sync ni cerrar la app.
            false
        }
    }

    private fun buildNotification(app: Context, event: SyncEvent, text: String) =
        buildNotificationFor(app, event.type, event.id, noticeTarget(event), text, event.tsMillis)

    /** Destino al tocar el aviso: día del cierre (CC) o trabajador (AE). */
    private fun noticeTarget(event: SyncEvent): String = when (event.type) {
        "CC" -> SeneSyncProtocol.dayOf(event.tsMillis)
        "AE" -> event.field("EMP")?.trim().orEmpty()
        else -> ""
    }

    private fun buildNotificationFor(
        app: Context, type: String, eventId: String, target: String, text: String,
        tsMillis: Long = 0L
    ): Notification {
        val channelId = if (type == "CC") CHANNEL_CLOSE_ID else CHANNEL_ID
        val builder = NotificationCompat.Builder(app, channelId)
            .setSmallIcon(R.drawable.sene_admin_icon_color)
            .setContentTitle("SeneAdmin")
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setContentIntent(pendingIntentFor(app, type, eventId, target))
            .setAutoCancel(true)
            // M29: en pantalla bloqueada solo la versión pública, sin
            // nombre ni cantidad; el texto completo al desbloquear.
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
        publicNotificationText(type)?.let { publicText ->
            builder.setPublicVersion(
                NotificationCompat.Builder(app, channelId)
                    .setSmallIcon(R.drawable.sene_admin_icon_color)
                    .setContentTitle("SeneAdmin")
                    .setContentText(publicText)
                    .build()
            )
        }
        // M28: la hora que muestra el aviso es la del evento.
        if (tsMillis > 0L) {
            builder.setWhen(tsMillis)
            builder.setShowWhen(true)
        }
        return builder.build()
    }

    /** Al tocar el aviso se abre la pantalla de ese aviso. */
    private fun pendingIntent(app: Context, event: SyncEvent): PendingIntent? =
        pendingIntentFor(app, event.type, event.id, noticeTarget(event))

    private fun pendingIntentFor(app: Context, type: String, eventId: String, target: String): PendingIntent? {
        return try {
            val intent = when (type) {
                // Solicitudes: Nómina en SOLICITUDES DE TRABAJADORES.
                "PR", "CO" -> Intent(app, PayrollActivity::class.java)
                    .putExtra("show_requests", true)
                // Cierre: la caja del día del cierre.
                "CC" -> Intent(app, CashByDateActivity::class.java)
                    .putExtra("day", target)
                // Inicio de turno: la asistencia de ese trabajador.
                "AE" -> Intent(app, AttendanceActivity::class.java).apply {
                    if (target.isNotEmpty()) putExtra("employee_id", target)
                }
                else -> return null
            }.apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
            }
            PendingIntent.getActivity(
                app, notificationIdFor(app, eventId, type), intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
        } catch (_: Exception) {
            null
        }
    }

    /** Canales de avisos: nombre sencillo en español. */
    private fun ensureChannel(app: Context) {
        if (Build.VERSION.SDK_INT < 26) return
        val manager = app.getSystemService(Context.NOTIFICATION_SERVICE)
            as? NotificationManager ?: return
        // M24: se borran los canales viejos y se crean los _v2 en
        // importancia alta. Recrear el mismo ID no sube la importancia
        // en instalaciones viejas (Android la recuerda); el ID nuevo sí.
        // M29: el canal también queda privado en pantalla bloqueada.
        try { manager.deleteNotificationChannel(OLD_CHANNEL_ID) } catch (_: Exception) { }
        try { manager.deleteNotificationChannel(OLD_CHANNEL_CLOSE_ID) } catch (_: Exception) { }
        if (manager.getNotificationChannel(CHANNEL_ID) == null) {
            val channel = NotificationChannel(
                CHANNEL_ID, "Avisos de SeneAdmin", NotificationManager.IMPORTANCE_HIGH
            ).apply {
                description = "Avisos de lo más importante: solicitudes, turnos y caja."
                lockscreenVisibility = Notification.VISIBILITY_PRIVATE
            }
            try { manager.createNotificationChannel(channel) } catch (_: Exception) { }
        }
        // M34: el aviso de cierre de turno va por canal propio de
        // importancia alta (con sonido), para que no pase desapercibido.
        if (manager.getNotificationChannel(CHANNEL_CLOSE_ID) == null) {
            val closeChannel = NotificationChannel(
                CHANNEL_CLOSE_ID, "Cierre de turno", NotificationManager.IMPORTANCE_HIGH
            ).apply {
                description = "Aviso cuando se cierra un turno."
                lockscreenVisibility = Notification.VISIBILITY_PRIVATE
            }
            try { manager.createNotificationChannel(closeChannel) } catch (_: Exception) { }
        }
    }

    /**
     * Número de aviso para un evento (B28): distinto por tipo y por
     * evento, guardado por evento en vez de usar hashCode() (dos
     * eventos distintos podían pisarse con el mismo número). La base
     * por tipo evita que un aviso pise a otro de otro tipo.
     */
    private fun notificationIdFor(app: Context, event: SyncEvent): Int =
        notificationIdFor(app, event.id, event.type)

    private fun notificationIdFor(app: Context, eventId: String, type: String): Int =
        synchronized(lock) { notificationIdForLocked(app, eventId, type) }

    private fun notificationIdForLocked(app: Context, eventId: String, type: String): Int {
        if (eventId.isBlank()) return 0
        val base = when (type) {
            "PR" -> 100000
            "CO" -> 200000
            "CC" -> 300000
            "AE" -> 400000
            else -> 500000
        }
        return try {
            val raw = JSONObject(prefs(app).getString(KEY_NOTIFICATION_IDS, "{}") ?: "{}")
            if (raw.has(eventId)) return raw.optInt(eventId)
            val seq = (prefs(app).getInt(KEY_NOTIFICATION_SEQ, 0) + 1) % 90000
            val id = base + seq
            raw.put(eventId, id)
            // Se conservan las marcas más recientes (tope 2000).
            val keys = raw.keys()
            val allKeys = mutableListOf<String>()
            while (keys.hasNext()) allKeys.add(keys.next())
            if (allKeys.size > KEEP_IDS) {
                for (old in allKeys.dropLast(KEEP_IDS)) raw.remove(old)
            }
            prefs(app).edit().putString(KEY_NOTIFICATION_IDS, raw.toString())
                .putInt(KEY_NOTIFICATION_SEQ, seq).apply()
            id
        } catch (_: Exception) {
            base + (eventId.hashCode() and 0x7fffffff) % 90000
        }
    }

    private fun workerName(app: Context, employeeId: String?): String? {
        val id = employeeId?.trim().orEmpty()
        if (id.isEmpty()) return null
        return try {
            OwnerPayrollStore.profile(app, id)?.name?.trim()?.takeIf { it.isNotEmpty() }
        } catch (_: Exception) {
            null
        }
    }

    // ---- Avisos ya mostrados (no repetir) ----

    private fun prefs(app: Context) =
        app.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    private fun alreadyNotified(app: Context, eventId: String): Boolean {
        if (eventId.isBlank()) return true
        return readIds(app).contains(eventId)
    }

    private fun markNotified(app: Context, eventId: String) {
        if (eventId.isBlank()) return
        val ids = readIds(app)
        if (eventId in ids) return
        ids.add(eventId)
        writeIds(app, ids.takeLast(KEEP_IDS))
    }

    private fun readIds(app: Context): MutableList<String> {
        val raw = try { prefs(app).getString(KEY_NOTIFIED_IDS, "[]").orEmpty() } catch (_: Exception) { "" }
        return try {
            val arr = JSONArray(raw)
            (0 until arr.length()).mapNotNull { arr.optString(it).takeIf { it.isNotBlank() } }.toMutableList()
        } catch (_: Exception) {
            mutableListOf()
        }
    }

    private fun writeIds(app: Context, values: List<String>) {
        try {
            val arr = JSONArray()
            values.forEach { arr.put(it) }
            prefs(app).edit().putString(KEY_NOTIFIED_IDS, arr.toString()).apply()
        } catch (_: Exception) {
        }
    }

    // ---- Avisos en cola por falta de permiso (A16) ----

    private fun queuePendingNotice(app: Context, event: SyncEvent, text: String) {
        try {
            val list = readPendingNotices(app).toMutableList()
            if (list.any { it.id == event.id }) return
            list.add(PendingNotice(event.id, event.type, text, event.tsMillis, noticeTarget(event)))
            val kept = list.takeLast(KEEP_PENDING_NOTICES)
            // L44: si la cola llegó al tope, los avisos más viejos se
            // descartan: se anota cuántos se perdieron para avisar al
            // conceder el permiso (ver flushPendingNotices).
            val dropped = list.size - kept.size
            if (dropped > 0) {
                val prev = try { prefs(app).getInt(KEY_PENDING_DISCARDED, 0) } catch (_: Exception) { 0 }
                prefs(app).edit().putInt(KEY_PENDING_DISCARDED, prev + dropped).apply()
            }
            writePendingNotices(app, kept)
        } catch (_: Exception) {
        }
    }

    /** Avisos guardados sin mostrar todavía (para el tablero). */
    fun pendingNotices(context: Context): List<PendingNotice> =
        try { readPendingNotices(context.applicationContext) } catch (_: Exception) { emptyList() }

    fun pendingNoticeCount(context: Context): Int = pendingNotices(context).size

    /**
     * Abre la pantalla de un aviso guardado (L43): la solicitud, la caja
     * del día del cierre o la asistencia del trabajador. Es la misma
     * pantalla que se abre al tocar el aviso ya mostrado.
     */
    /**
     * B19: quita un aviso de la cola y lo marca como avisado para que
     * no reaparezca ni se vuelva a mostrar al conceder el permiso.
     */
    fun removePendingNotice(context: Context, id: String) {
        synchronized(lock) {
            try {
                val app = context.applicationContext
                val kept = readPendingNotices(app).filter { it.id != id }
                writePendingNotices(app, kept)
                markNotified(app, id)
            } catch (_: Exception) {
            }
        }
    }

    fun openPendingNotice(activity: Activity, notice: PendingNotice) {
        // B19: al tocarlo sale de la lista, no se queda hasta 200.
        removePendingNotice(activity, notice.id)
        try {
            val intent = when (notice.type) {
                "PR", "CO" -> Intent(activity, PayrollActivity::class.java)
                    .putExtra("show_requests", true)
                "CC" -> Intent(activity, CashByDateActivity::class.java)
                    .putExtra("day", notice.target)
                "AE" -> Intent(activity, AttendanceActivity::class.java).apply {
                    if (notice.target.isNotEmpty()) putExtra("employee_id", notice.target)
                }
                else -> return
            }
            activity.startActivity(intent)
        } catch (_: Exception) {
        }
    }

    private fun readPendingNotices(app: Context): List<PendingNotice> {
        val raw = try { prefs(app).getString(KEY_PENDING_NOTICES, "[]").orEmpty() } catch (_: Exception) { "" }
        return try {
            val arr = org.json.JSONArray(raw)
            (0 until arr.length()).mapNotNull { i ->
                val o = arr.optJSONObject(i) ?: return@mapNotNull null
                val id = o.optString("id").takeIf { it.isNotBlank() } ?: return@mapNotNull null
                PendingNotice(id, o.optString("type"), o.optString("text"), o.optLong("ts"), o.optString("target"))
            }
        } catch (_: Exception) {
            emptyList()
        }
    }

    private fun writePendingNotices(app: Context, values: List<PendingNotice>) {
        try {
            val arr = org.json.JSONArray()
            values.forEach {
                arr.put(org.json.JSONObject().put("id", it.id).put("type", it.type)
                    .put("text", it.text).put("ts", it.tsMillis).put("target", it.target))
            }
            prefs(app).edit().putString(KEY_PENDING_NOTICES, arr.toString()).apply()
        } catch (_: Exception) {
        }
    }

    /**
     * Muestra los avisos guardados por falta de permiso, ahora que ya
     * hay permiso. Devuelve cuántos se mostraron. Los que no se
     * pudieron mostrar quedan en la cola.
     */
    fun flushPendingNotices(context: Context): Int =
        synchronized(lock) { flushPendingNoticesLocked(context) }

    private fun flushPendingNoticesLocked(context: Context): Int {
        val app = context.applicationContext
        return try {
            if (Build.VERSION.SDK_INT >= 33 &&
                ContextCompat.checkSelfPermission(app, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
            ) return 0
            val pending = readPendingNotices(app)
            if (pending.isEmpty()) return 0
            ensureChannel(app)
            val manager = app.getSystemService(Context.NOTIFICATION_SERVICE)
                as? NotificationManager ?: return 0
            var shown = 0
            val remaining = mutableListOf<PendingNotice>()
            for (notice in pending) {
                if (notice.text.isBlank() || alreadyNotified(app, notice.id)) continue
                try {
                    manager.notify(
                        notificationIdFor(app, notice.id, notice.type),
                        buildNotificationFor(app, notice.type, notice.id, notice.target, notice.text, notice.tsMillis)
                    )
                    markNotified(app, notice.id)
                    shown++
                } catch (_: Exception) {
                    remaining.add(notice)
                }
            }
            writePendingNotices(app, remaining)
            // L44: si se descartaron avisos viejos al llenarse la cola, se
            // avisa al conceder el permiso, para que el dueño lo sepa.
            val discarded = try { prefs(app).getInt(KEY_PENDING_DISCARDED, 0) } catch (_: Exception) { 0 }
            if (discarded > 0) {
                try { prefs(app).edit().putInt(KEY_PENDING_DISCARDED, 0).apply() } catch (_: Exception) { }
                try {
                    Toast.makeText(
                        app,
                        if (discarded == 1) "Se descartó 1 aviso viejo sin mostrar."
                        else "Se descartaron $discarded avisos viejos sin mostrar.",
                        Toast.LENGTH_LONG
                    ).show()
                } catch (_: Exception) { }
            }
            shown
        } catch (_: Exception) {
            0
        }
    }

    // ---- Permiso de notificaciones (Android 13 en adelante) ----

    private fun markPermissionNeeded(app: Context) {
        try { prefs(app).edit().putBoolean(KEY_PERMISSION_NEEDED, true).apply() } catch (_: Exception) { }
    }

    private fun clearPermissionNeeded(app: Context) {
        try { prefs(app).edit().putBoolean(KEY_PERMISSION_NEEDED, false).apply() } catch (_: Exception) { }
    }

    private fun permissionNeeded(app: Context): Boolean =
        try { prefs(app).getBoolean(KEY_PERMISSION_NEEDED, false) } catch (_: Exception) { false }

    private fun permissionAsked(app: Context): Boolean =
        try { prefs(app).getBoolean(KEY_PERMISSION_ASKED, false) } catch (_: Exception) { false }

    private fun markPermissionAsked(app: Context) {
        try { prefs(app).edit().putBoolean(KEY_PERMISSION_ASKED, true).apply() } catch (_: Exception) { }
    }

    /** El dueño concedió (o no) el permiso en el diálogo del sistema. */
    fun onPermissionResult(context: Context, granted: Boolean) {
        try {
            if (granted) {
                clearPermissionNeeded(context.applicationContext)
                // A16: al conceder el permiso salen los avisos guardados.
                flushPendingNotices(context.applicationContext)
            }
        } catch (_: Exception) {
        }
    }

    /**
     * Pregunta UNA sola vez por el permiso, con palabras sencillas.
     * Se llama desde MainActivity al volver al tablero, y solo si un
     * aviso no se pudo mostrar por falta de permiso: si nunca hizo
     * falta avisar, no se pregunta nada. Si el dueño dice que no, no
     * se le vuelve a preguntar y la app sigue igual, solo sin avisos;
     * los avisos guardados se ven en el tablero y ahí puede activar
     * los avisos (L43).
     */
    fun askPermissionIfNeeded(activity: Activity, launcher: ActivityResultLauncher<String>) {
        try {
            if (Build.VERSION.SDK_INT < 33) return
            val app = activity.applicationContext
            if (ContextCompat.checkSelfPermission(
                    app, Manifest.permission.POST_NOTIFICATIONS
                ) == PackageManager.PERMISSION_GRANTED
            ) {
                clearPermissionNeeded(app)
                // A16: el permiso ya está concedido (por ejemplo, desde
                // los ajustes): salen los avisos guardados.
                flushPendingNotices(app)
                return
            }
            if (!permissionNeeded(app) || permissionAsked(app)) return
            AlertDialog.Builder(activity)
                .setTitle("AVISOS DE SENEADMIN")
                .setMessage(
                    "¿Te aviso cuando llegue algo importante? Por ejemplo, " +
                        "cuando un trabajador pida un préstamo, cuando se " +
                        "cierre un turno o cuando alguien inicie su turno. " +
                        "Si no quieres, la app sigue igual, solo no te aviso."
                )
                .setPositiveButton("SÍ, AVÍSAME") { _, _ ->
                    // L46: la marca se escribe al recibir la respuesta, no
                    // antes de mostrar el diálogo: si el diálogo no llega
                    // a mostrarse, se vuelve a preguntar la próxima vez.
                    markPermissionAsked(app)
                    try { launcher.launch(Manifest.permission.POST_NOTIFICATIONS) } catch (_: Exception) { }
                }
                .setNegativeButton("AHORA NO") { _, _ -> markPermissionAsked(app) }
                .show()
        } catch (_: Exception) {
            // Si no se pudo preguntar, la app sigue igual.
        }
    }
}
