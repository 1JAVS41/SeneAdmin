package com.sene.admin

import com.google.firebase.messaging.FirebaseMessagingService
import com.google.firebase.messaging.RemoteMessage

/**
 * Recepción push FCM — SeneAdmin recibe al instante.
 *
 * Orden del dueño (2026-11-30): cuando SENE VENTAS manda algo (inicio o
 * fin de turno, préstamos, consumos...), SeneAdmin debe recibirlo al
 * instante, sin pedirle nada al servidor. El servidor avisa con un
 * mensaje FCM de datos (type="sync") y este servicio, al recibirlo, corre
 * el mismo ciclo [SYNC] que ya existe: pedir pendientes, guardar en local
 * idempotente y responder ACK (ver SeneSyncReceiver.syncBlocking).
 *
 * El Worker de 15 minutos (SeneSyncAutoWorker) NO se toca: queda solo de
 * respaldo por si algún aviso push no llega. No hay UI nueva, no se
 * muestra ninguna notificación al dueño: el push solo despierta el sync.
 *
 * Todo es best-effort y con try/catch: si algo falla, la app nunca se
 * cierra por culpa de un push.
 */
class SeneFcmService : FirebaseMessagingService() {

    companion object {
        /**
         * M27 (auditoría 2026-12-27): candado de push. Dos avisos push
         * a la vez corren el sync uno tras otro, no al mismo tiempo.
         * Residual: el Worker de respaldo podría correr el sync a la
         * vez que un push; el aviso al dueño ya no se repite ni se
         * pisa por el candado de SeneNotifier, pero cerrar también
         * eso exigiría tocar SeneSyncReceiver (fuera de este bloque).
         */
        private val syncLock = Any()
    }

    override fun onMessageReceived(message: RemoteMessage) {
        try {
            // Solo nos interesan los avisos de novedades [SYNC]. Cualquier
            // otro mensaje (si lo hubiera) se ignora sin hacer nada.
            if (message.data["type"] != "sync") return
            Thread {
                try {
                    synchronized(syncLock) {
                        SeneSyncReceiver.syncBlocking(applicationContext)
                    }
                } catch (_: Exception) {
                    // Sin red o servidor caído: el paquete queda pendiente
                    // en el servidor y lo toma el Worker de respaldo.
                }
            }.start()
        } catch (_: Exception) {
            // Nunca cerrar la app por un push.
        }
    }

    override fun onNewToken(token: String) {
        try {
            // El token cambió (reinstalación, limpieza de datos...): se
            // registra de nuevo para que el servidor sepa a qué teléfono
            // avisar. Si aún no hay vínculo por QR, no hay nada que
            // registrar y se intentará de nuevo al abrir la app.
            SeneFcmTokenRegistrar.register(applicationContext, token)
        } catch (_: Exception) {
        }
    }
}
