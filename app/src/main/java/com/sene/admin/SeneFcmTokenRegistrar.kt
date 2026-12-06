package com.sene.admin

import android.content.Context
import com.google.android.gms.tasks.Tasks
import com.google.firebase.messaging.FirebaseMessaging
import java.util.concurrent.TimeUnit

/**
 * Registro del token FCM de este teléfono en SERVER-SENE.
 *
 * El servidor solo puede avisar por push al teléfono de SeneAdmin si sabe
 * su token. El token se registra junto con el installationId del negocio
 * (el que llegó por QR desde SENE VENTAS) en POST /sync/register-push.
 *
 * Cuándo se registra:
 * - Al abrir la app (MainActivity.onCreate), si el token o el
 *   installationId cambió respecto al último enviado (se guardan en
 *   SharedPreferences). Si no cambió nada, no se manda nada: cero
 *   tráfico extra.
 * - Cuando Firebase renueva el token (SeneFcmService.onNewToken).
 *
 * Por qué se guarda también el installationId: el token de Firebase no
 * cambia al vincular de nuevo (mismo teléfono), así que si solo se
 * compara el token, después de vincular a una instalación nueva el
 * token nunca se vuelve a registrar con esa instalación nueva y el
 * aviso instantáneo no llega. Comparando también el installationId,
 * al cambiar de instalación se registra de nuevo.
 *
 * Si el registro falla (sin internet, servidor caído, aún no hay vínculo
 * por QR), no pasa nada: se reintenta en el próximo arranque de la app.
 * El token FCM NO es un secreto del negocio: solo sirve para que el
 * servidor le avise a este teléfono; el servidor solo acepta el registro
 * si el installationId tiene licencia vigente.
 */
object SeneFcmTokenRegistrar {

    private const val PREFS = "sene_fcm_token_v1"
    private const val KEY_LAST_SENT = "last_sent_token"
    private const val KEY_LAST_SENT_INSTALLATION_ID = "last_sent_installation_id"

    /** Registra [token] en el servidor; true si el servidor lo aceptó. */
    fun register(context: Context, token: String) {
        Thread {
            try {
                val app = context.applicationContext
                val installationId = SeneSyncReceiver.installationId(app) ?: return@Thread
                if (token.isBlank()) return@Thread
                if (SeneSyncApi.registerPushToken(app, installationId, token)) {
                    app.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                        .edit()
                        .putString(KEY_LAST_SENT, token)
                        .putString(KEY_LAST_SENT_INSTALLATION_ID, installationId)
                        .apply()
                }
            } catch (_: Exception) {
            }
        }.start()
    }

    /** Al abrir la app: registra el token actual solo si cambió el token o el installationId. */
    fun registerIfChanged(context: Context) {
        Thread {
            try {
                val app = context.applicationContext
                // Sin vínculo por QR todavía: no hay installationId que
                // registrar; se intentará de nuevo al abrir la app.
                val installationId = SeneSyncReceiver.installationId(app) ?: return@Thread
                val token = try {
                    Tasks.await(
                        FirebaseMessaging.getInstance().token,
                        10, TimeUnit.SECONDS
                    )
                } catch (_: Exception) {
                    return@Thread
                } ?: return@Thread
                val prefs = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                val lastSent = prefs.getString(KEY_LAST_SENT, null)
                val lastSentInstallationId = prefs.getString(KEY_LAST_SENT_INSTALLATION_ID, null)
                if (token == lastSent && installationId == lastSentInstallationId) return@Thread
                register(app, token)
            } catch (_: Exception) {
            }
        }.start()
    }
}
