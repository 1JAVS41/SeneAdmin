package com.sene.admin

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.activity.result.ActivityResultLauncher
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.sene.admin.SeneSyncProtocol.SyncEvent
import org.json.JSONArray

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
 * vuelve a preguntar y la app sigue igual, solo sin avisos.
 */
object SeneNotifier {

    const val CHANNEL_ID = "sene_avisos"

    private const val PREFS = "sene_admin_notifier_v1"
    private const val KEY_NOTIFIED_IDS = "notified_event_ids"
    private const val KEY_PERMISSION_ASKED = "permission_asked"
    private const val KEY_PERMISSION_NEEDED = "permission_needed"
    private const val KEEP_IDS = 200

    /**
     * Texto del aviso. Puro, sin Android: se puede probar sin teléfono.
     * [workerName] es el nombre real del trabajador, o null si no se
     * conoce; [amountText] es la cantidad ya con formato ("$500.00"),
     * o null si no se conoce; [lateMinutes] son los minutos de retardo
     * al iniciar el turno (campo TAR del AE), o null si llegó a tiempo
     * o no se sabe. Si falta un dato, el texto sale en neutro sin ese
     * dato. Null si el tipo no tiene aviso (solo PR, CO, CC, AE).
     */
    fun notificationText(type: String, workerName: String?, amountText: String?, lateMinutes: Int? = null): String? {
        val name = workerName?.trim()?.takeIf { it.isNotEmpty() }
        val amount = amountText?.trim()?.takeIf { it.isNotEmpty() }
        return when (type) {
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
            "CC" -> if (amount != null) "Turno cerrado: la caja quedó en $amount."
                else "Turno cerrado."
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
    }

    /**
     * Avisa por un evento recién aplicado. True si el aviso se mostró.
     * Se llama solo para eventos nuevos (ver SeneSyncReceiver): si el
     * evento ya se avisó antes, no se repite.
     */
    fun notifyForEvent(context: Context, event: SyncEvent): Boolean {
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
            val amountCents: Long? = when (event.type) {
                "PR", "CO" -> event.money("IMP")
                // Cierre de caja: lo contado (CON) es lo que quedó en la
                // caja; si no viene, lo esperado (ESP).
                "CC" -> event.money("CON") ?: event.money("ESP")
                else -> null
            }
            val amountText = amountCents?.let {
                try { OwnerPayrollStore.money(it) } catch (_: Exception) { null }
            }
            // Retardo al iniciar el turno (campo TAR del AE, calculado en
            // VENTAS con el horario fijo): solo si llegó tarde. Sin TAR
            // el aviso sale como antes, sin el retardo.
            val lateMinutes = if (event.type == "AE") event.intField("TAR")?.takeIf { it > 0 } else null
            val text = notificationText(event.type, workerName, amountText, lateMinutes) ?: return false
            // Android 13 en adelante: sin permiso no se puede avisar. No
            // se marca el evento como avisado: si el dueño luego concede
            // el permiso, un reintento del servidor no lo volvería a
            // traer (ya está aplicado), así que ese aviso se pierde, pero
            // la app no se rompe. Queda anotado que hizo falta el permiso
            // para preguntárselo al dueño la próxima vez que abra la app.
            if (Build.VERSION.SDK_INT >= 33 &&
                ContextCompat.checkSelfPermission(
                    app, Manifest.permission.POST_NOTIFICATIONS
                ) != PackageManager.PERMISSION_GRANTED
            ) {
                markPermissionNeeded(app)
                return false
            }
            ensureChannel(app)
            val manager = app.getSystemService(Context.NOTIFICATION_SERVICE)
                as? NotificationManager ?: return false
            manager.notify(event.id.hashCode(), buildNotification(app, event, text))
            markNotified(app, event.id)
            true
        } catch (_: Exception) {
            // Un aviso nunca debe romper el sync ni cerrar la app.
            false
        }
    }

    private fun buildNotification(app: Context, event: SyncEvent, text: String) =
        NotificationCompat.Builder(app, CHANNEL_ID)
            .setSmallIcon(R.drawable.sene_admin_icon_color)
            .setContentTitle("SeneAdmin")
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setContentIntent(pendingIntent(app, event))
            .setAutoCancel(true)
            .build()

    /** Al tocar el aviso se abre la pantalla de ese aviso. */
    private fun pendingIntent(app: Context, event: SyncEvent): PendingIntent? {
        return try {
            val intent = when (event.type) {
                // Solicitudes: Nómina en SOLICITUDES DE TRABAJADORES.
                "PR", "CO" -> Intent(app, PayrollActivity::class.java)
                    .putExtra("show_requests", true)
                // Cierre: la caja del día del cierre.
                "CC" -> Intent(app, CashByDateActivity::class.java)
                    .putExtra("day", SeneSyncProtocol.dayOf(event.tsMillis))
                // Inicio de turno: la asistencia de ese trabajador.
                "AE" -> Intent(app, AttendanceActivity::class.java).apply {
                    val employeeId = event.field("EMP")?.trim().orEmpty()
                    if (employeeId.isNotEmpty()) putExtra("employee_id", employeeId)
                }
                else -> return null
            }.apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
            }
            PendingIntent.getActivity(
                app, event.id.hashCode(), intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
        } catch (_: Exception) {
            null
        }
    }

    /** Canal de avisos (no existía ninguno): nombre sencillo en español. */
    private fun ensureChannel(app: Context) {
        if (Build.VERSION.SDK_INT < 26) return
        val manager = app.getSystemService(Context.NOTIFICATION_SERVICE)
            as? NotificationManager ?: return
        if (manager.getNotificationChannel(CHANNEL_ID) != null) return
        val channel = NotificationChannel(
            CHANNEL_ID, "Avisos de SeneAdmin", NotificationManager.IMPORTANCE_DEFAULT
        ).apply {
            description = "Avisos de lo más importante: solicitudes, turnos y caja."
        }
        try { manager.createNotificationChannel(channel) } catch (_: Exception) { }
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
            if (granted) clearPermissionNeeded(context.applicationContext)
        } catch (_: Exception) {
        }
    }

    /**
     * Pregunta UNA sola vez por el permiso, con palabras sencillas.
     * Se llama desde MainActivity al volver al tablero, y solo si un
     * aviso no se pudo mostrar por falta de permiso: si nunca hizo
     * falta avisar, no se pregunta nada. Si el dueño dice que no, no
     * se le vuelve a preguntar y la app sigue igual, solo sin avisos.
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
                return
            }
            if (!permissionNeeded(app) || permissionAsked(app)) return
            markPermissionAsked(app)
            AlertDialog.Builder(activity)
                .setTitle("AVISOS DE SENEADMIN")
                .setMessage(
                    "¿Te aviso cuando llegue algo importante? Por ejemplo, " +
                        "cuando un trabajador pida un préstamo, cuando se " +
                        "cierre un turno o cuando alguien inicie su turno. " +
                        "Si no quieres, la app sigue igual, solo no te aviso."
                )
                .setPositiveButton("SÍ, AVÍSAME") { _, _ ->
                    try { launcher.launch(Manifest.permission.POST_NOTIFICATIONS) } catch (_: Exception) { }
                }
                .setNegativeButton("AHORA NO", null)
                .show()
        } catch (_: Exception) {
            // Si no se pudo preguntar, la app sigue igual.
        }
    }
}
