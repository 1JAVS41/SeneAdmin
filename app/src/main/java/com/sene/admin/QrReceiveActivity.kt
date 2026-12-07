package com.sene.admin

import android.app.Activity
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.view.ViewGroup
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast

/**
 * Recepción de la conexión desde SENE VENTAS (pase automático).
 *
 * SENE VENTAS le manda por intent explícito: installationId, ingestToken
 * y sharedKey. Esta pantalla llena sola los ajustes de GUARDIÁN y la
 * clave compartida, sin escribir nada a mano.
 *
 * Código de activación (A13, auditoría 2026-12-06): SENE VENTAS manda
 * también el extra "activation_code" en el pase automático, y se guarda
 * cifrado en ActivationCodeStore para firmar las llamadas /sync/... con
 * HMAC. Si en algún pase no viniera, el código no se exige: sin él la
 * vinculación sigue igual y el sync sale sin firmar (modo transición del
 * servidor). La clave compartida NO es el código: es la clave de los
 * reportes para Muse y nunca se usa para firmar.
 *
 * Seguridad: solo acepta el intent si lo envió SENE VENTAS
 * (paquete com.sene.ventas, verificado con callingActivity, que solo
 * existe cuando se abre con startActivityForResult).
 *
 * Clave compartida: si SeneAdmin ya tenía otra clave distinta, la nueva que
 * llega por este intent verificado SÍ se guarda (OwnerKeyStore.saveFromVerifiedIntent)
 * y la anterior se conserva en el historial, así los reportes cifrados con la
 * clave anterior se siguen pudiendo leer.
 */
class QrReceiveActivity : Activity() {
    private fun dp(v: Int) = (v * resources.displayMetrics.density + 0.5f).toInt()
    private fun rounded(color: Int, radius: Int, stroke: Int = 0) =
        android.graphics.drawable.GradientDrawable().apply { setColor(color); cornerRadius = dp(radius).toFloat(); if (stroke != 0) setStroke(dp(1), stroke) }


    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val caller = callingActivity?.packageName
        if (caller != "com.sene.ventas") {
            Toast.makeText(this, "Esta pantalla solo se abre desde SENE VENTAS.", Toast.LENGTH_LONG).show()
            setResult(RESULT_CANCELED)
            finish()
            return
        }
        val installationId = intent.getStringExtra("installation_id").orEmpty().trim()
        val ingestToken = intent.getStringExtra("ingest_token").orEmpty().trim()
        val sharedKey = intent.getStringExtra("shared_key").orEmpty().trim()
        // Código de activación (A13): SENE VENTAS lo manda en el pase
        // automático. Si viene, se guarda cifrado para firmar las
        // llamadas /sync/*; si no viene, la vinculación sigue igual y
        // el sync sale sin firmar.
        val activationCode = intent.getStringExtra("activation_code").orEmpty().trim()
        // Nombre del negocio, si SENE VENTAS lo manda (clave "businessName"):
        // se muestra en el encabezado del tablero en vez de "SENE ADMIN".
        val businessName = intent.getStringExtra("businessName").orEmpty().trim()
        if (installationId.isBlank() || ingestToken.isBlank() || sharedKey.isBlank()) {
            Toast.makeText(this, "Faltan datos de SENE VENTAS. Inténtalo de nuevo.", Toast.LENGTH_LONG).show()
            setResult(RESULT_CANCELED)
            finish()
            return
        }

        val lines = mutableListOf<String>()
        var guardianSaved = false
        var keySaved = false
        var keyReplaced = false
        var codeSaved = false
        try {
            val existing = GuardianConfigStore.read(this)
            // Se conserva el consentimiento que ya tenía; si no había ninguno,
            // el usuario lo dio al escanear el QR y confirmar la activación
            // en SENE VENTAS, que pasa los datos a SeneAdmin sola (pase
            // automático, sin botón "PASAR A SENEADMIN").
            val consent = existing?.consent ?: true
            // El nombre del negocio se guarda si viene en el pase; si no
            // viene, se conserva el que ya estaba guardado.
            val nameToSave = businessName.ifBlank { existing?.businessName.orEmpty() }
            GuardianConfigStore.save(this, installationId, ingestToken, consent, nameToSave)
            guardianSaved = true
            if (consent) {
                GuardianAutoSyncScheduler.ensureScheduled(this)
                // Envío inmediato al vincular (arreglo 1): la primera captura
                // se manda luego luego, sin esperar el ciclo de 2 horas.
                // Se borra el estado anterior para que el envío no se salte
                // por una huella vieja de otra vinculación.
                GuardianSyncState.clear(this)
                GuardianAutoSyncScheduler.enqueueImmediate(this)
            }
        } catch (e: Exception) {
            lines.add("No se pudo guardar la configuración de GUARDIÁN: " + (e.message ?: "error"))
        }
        try {
            // Este intent ya está verificado (solo lo envía SENE VENTAS), así que
            // la clave nueva sí reemplaza a la anterior y la anterior se conserva
            // en el historial para seguir leyendo los reportes viejos.
            val previousKey = OwnerKeyStore.read(this)
            keySaved = OwnerKeyStore.saveFromVerifiedIntent(this, sharedKey)
            keyReplaced = keySaved && !previousKey.isNullOrBlank() && previousKey != sharedKey
        } catch (_: Exception) {
            keySaved = false
        }
        if (activationCode.isNotBlank()) {
            try {
                codeSaved = ActivationCodeStore.saveFromVerifiedIntent(this, activationCode)
            } catch (_: Exception) {
                codeSaved = false
            }
        }

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(20), dp(20), dp(24))
            setBackgroundColor(SENE_BG)
        }
        root.addView(TextView(this).apply {
            text = "DATOS RECIBIDOS DE SENE VENTAS"
            textSize = 22f
            setTypeface(null, android.graphics.Typeface.BOLD)
            setTextColor(GREEN_DARK)
            setPadding(0, 0, 0, dp(12))
        })
        if (guardianSaved) {
            lines.add(0, "✓ Conexión de GUARDIÁN guardada (identificador y token).")
        }
        if (keySaved) {
            lines.add(if (keyReplaced)
                "✓ Clave compartida actualizada. La clave anterior se conserva para seguir leyendo los reportes históricos."
            else
                "✓ Clave compartida guardada.")
        } else {
            lines.add("La clave compartida no se pudo guardar.")
        }
        if (codeSaved) {
            lines.add("✓ Código de activación guardado para firmar la sincronización.")
        }
        if (guardianSaved && keySaved) {
            lines.add("Ya no tienes que escribir nada a mano.")
        }
        for (line in lines) {
            root.addView(TextView(this).apply {
                text = line
                textSize = 15f
                setTextColor(SENE_TEXT)
                setPadding(0, dp(4), 0, dp(8))
            })
        }
        // L51 (auditoría 2026-12-07): VOLVER devuelve RESULT_OK solo si
        // la configuración de GUARDIÁN y la clave compartida quedaron
        // guardadas; si alguna falló, devuelve RESULT_CANCELED para que
        // SENE VENTAS no reporte el pase como éxito. El código de
        // activación es opcional (sin él el sync sale sin firmar), así
        // que su fallo no cambia el resultado.
        val passOk = guardianSaved && keySaved
        root.addView(Button(this).apply {
            text = "VOLVER"
            textSize = 15f
            setTypeface(null, android.graphics.Typeface.BOLD)
            minHeight = dp(54)
            setTextColor(-1)
            background = rounded(GREEN_MAIN, 14)
            setPadding(dp(18), dp(12), dp(18), dp(12))
            setOnClickListener {
                setResult(if (passOk) RESULT_OK else RESULT_CANCELED)
                finish()
            }
        })
        setContentView(ScrollView(this).apply {
            addView(root, ViewGroup.LayoutParams(-1, -2))
        })
    }
}
