package com.sene.admin

import android.content.Context

/**
 * M8 (auditoría 2026-12-27): licencia no vigente = solo lectura suave.
 *
 * No se esconden ni se borran datos: el dueño puede ver todo lo
 * guardado, pero no puede tomar decisiones nuevas (autorizar/rechazar
 * préstamos o consumos, pagar nómina, permisos/vacaciones ni corregir
 * turnos) sobre datos viejos que VENTAS ya no recibe.
 *
 * Solo bloquea cuando el servidor CONFIRMÓ que la licencia no está
 * vigente (último estado conocido, guardado aquí). Sin red, sin
 * vínculo o sin respuesta nunca bloquea: un fallo de red no debe
 * detener el negocio. Al renovar, la siguiente consulta con respuesta
 * activa levanta el bloqueo sola. Los datos que llegan por sync se
 * siguen guardando igual (esto solo frena decisiones locales).
 */
object LicenseGate {

    private const val PREFS = "sene_admin_license_gate"
    private const val KEY_KNOWN_ACTIVE = "known_active"
    private const val KEY_KNOWN_AT = "known_at"

    /** Anota el último estado confirmado por el servidor. */
    fun record(context: Context, active: Boolean) {
        try {
            context.applicationContext
                .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .edit()
                .putBoolean(KEY_KNOWN_ACTIVE, active)
                .putLong(KEY_KNOWN_AT, System.currentTimeMillis())
                .commit()
        } catch (_: Exception) {
        }
    }

    /**
     * True solo si el último estado confirmado fue "no vigente".
     * Sin estado conocido (nunca se pudo consultar) es false.
     */
    fun isReadOnly(context: Context): Boolean {
        return try {
            val prefs = context.applicationContext
                .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            prefs.contains(KEY_KNOWN_ACTIVE) && !prefs.getBoolean(KEY_KNOWN_ACTIVE, true)
        } catch (_: Exception) {
            false
        }
    }

    /** Texto sencillo para avisar por qué no se puede decidir. */
    const val READ_ONLY_MESSAGE =
        "La licencia no está vigente: puedes ver tus datos, pero no " +
            "autorizar, pagar ni cambiar nada hasta renovarla."
}
