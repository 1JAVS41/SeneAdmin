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
 * Recepción de la conexión desde SENE VENTAS ("PASAR A SENEADMIN").
 *
 * SENE VENTAS le manda por intent explícito: installationId, ingestToken
 * y sharedKey. Esta pantalla llena sola los ajustes de GUARDIÁN y la
 * clave compartida, sin escribir nada a mano.
 *
 * Seguridad: solo acepta el intent si lo envió SENE VENTAS
 * (paquete com.sene.ventas, verificado con callingActivity, que solo
 * existe cuando se abre con startActivityForResult).
 *
 * Clave compartida: OwnerKeyStore solo guarda una clave y no la reemplaza
 * si ya hay otra distinta (hay que volver a vincular para cambiarla). Si
 * SeneAdmin ya tiene otra clave, se guarda solo la configuración de
 * GUARDIÁN y se le avisa al usuario; los reportes cifrados con la clave
 * anterior no se ven afectados.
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
        if (installationId.isBlank() || ingestToken.isBlank() || sharedKey.isBlank()) {
            Toast.makeText(this, "Faltan datos de SENE VENTAS. Inténtalo de nuevo.", Toast.LENGTH_LONG).show()
            setResult(RESULT_CANCELED)
            finish()
            return
        }

        val lines = mutableListOf<String>()
        var guardianSaved = false
        var keySaved = false
        var keyAlreadyDifferent = false
        try {
            val existing = GuardianConfigStore.read(this)
            // Se conserva el consentimiento que ya tenía; si no había ninguno,
            // el usuario lo dio al tocar "PASAR A SENEADMIN" en SENE VENTAS.
            val consent = existing?.consent ?: true
            GuardianConfigStore.save(this, installationId, ingestToken, consent)
            guardianSaved = true
            if (consent) GuardianAutoSyncScheduler.ensureScheduled(this)
        } catch (e: Exception) {
            lines.add("No se pudo guardar la configuración de GUARDIÁN: " + (e.message ?: "error"))
        }
        try {
            val hadKey = OwnerKeyStore.hasKey(this)
            keySaved = OwnerKeyStore.save(this, sharedKey)
            if (!keySaved && hadKey) keyAlreadyDifferent = true
        } catch (_: Exception) {
            keySaved = false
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
            lines.add("✓ Clave compartida guardada.")
        } else if (keyAlreadyDifferent) {
            lines.add("SeneAdmin ya tenía otra clave guardada y no se cambió. " +
                "La conexión de GUARDIÁN sí quedó guardada, pero los reportes " +
                "nuevos no se van a poder leer hasta que vincules de nuevo " +
                "con la misma clave en SENE VENTAS y SeneAdmin.")
        } else {
            lines.add("La clave compartida no se pudo guardar.")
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
        root.addView(Button(this).apply {
            text = "VOLVER"
            textSize = 15f
            setTypeface(null, android.graphics.Typeface.BOLD)
            minHeight = dp(54)
            setTextColor(-1)
            background = rounded(GREEN_MAIN, 14)
            setPadding(dp(18), dp(12), dp(18), dp(12))
            setOnClickListener {
                setResult(RESULT_OK)
                finish()
            }
        })
        setContentView(ScrollView(this).apply {
            addView(root, ViewGroup.LayoutParams(-1, -2))
        })
    }
}
