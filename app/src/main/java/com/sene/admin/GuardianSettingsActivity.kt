package com.sene.admin

import android.app.Activity
import android.app.AlertDialog
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.text.InputType
import android.view.ViewGroup
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast

/** Configuración local y envío manual con consentimiento explícito del propietario. */
class GuardianSettingsActivity : Activity() {
    private lateinit var installation: EditText
    private lateinit var token: EditText
    private lateinit var consent: CheckBox
    private lateinit var status: TextView

    private fun dp(v: Int) = (v * resources.displayMetrics.density + 0.5f).toInt()
    private fun rounded(color: Int, radius: Int, stroke: Int = 0) =
        android.graphics.drawable.GradientDrawable().apply { setColor(color); cornerRadius = dp(radius).toFloat(); if (stroke != 0) setStroke(dp(1), stroke) }


    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(20), dp(20), dp(24))
            setBackgroundColor(SENE_BG)
        }
        root.addView(TextView(this).apply {
            text = "SENE GUARDIÁN"
            textSize = 23f
            setTypeface(null, android.graphics.Typeface.BOLD)
            setTextColor(GREEN_DARK)
        })
        root.addView(TextView(this).apply {
            text = "Conexión de solo lectura. Con el consentimiento activo, la captura se revisa cada 2 horas y solo se envía si algo cambió (o una vez al día como señal); también puedes enviarla ahora manualmente."
            textSize = 14f
            setTextColor(SENE_MUTED)
            setPadding(0, dp(8), 0, dp(16))
        })
        installation = EditText(this).apply {
            hint = "Identificador de instalación (installationId)"
            setSingleLine(true)
            setTextColor(SENE_TEXT)
            setPadding(dp(15), dp(13), dp(15), dp(13))
            background = rounded(-1, 14, SENE_BORDER)
        }
        root.addView(installation)
        token = EditText(this).apply {
            hint = "Token de ingestión (ingestToken)"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            setSingleLine(true)
            setTextColor(SENE_TEXT)
            setPadding(dp(15), dp(13), dp(15), dp(13))
            background = rounded(-1, 14, SENE_BORDER)
        }
        root.addView(token)
        consent = CheckBox(this).apply {
            text = "Autorizo a SENE GUARDIÁN a enviar el resumen agregado de inventario de este dispositivo."
            textSize = 14f
            setTextColor(SENE_TEXT)
            setPadding(0, dp(12), 0, dp(12))
        }
        root.addView(consent)
        status = TextView(this).apply { textSize = 13f; setTextColor(SENE_TEXT); setPadding(0, dp(8), 0, dp(12)) }
        root.addView(status)

        val save = Button(this).apply {
            text = "GUARDAR CONFIGURACIÓN"
            textSize = 15f
            setTypeface(null, android.graphics.Typeface.BOLD)
            minHeight = dp(54)
            setTextColor(-1)
            background = rounded(GREEN_MAIN, 14)
            setPadding(dp(18), dp(12), dp(18), dp(12))
        }
        root.addView(save)
        save.setOnClickListener {
            try {
                val enteredToken = token.text.toString().trim()
                if (enteredToken.isNotEmpty()) {
                    GuardianConfigStore.save(this, installation.text.toString().trim(), enteredToken, consent.isChecked)
                    token.text?.clear()
                } else {
                    GuardianConfigStore.updateConsent(this, consent.isChecked)
                }
                if (consent.isChecked) GuardianAutoSyncScheduler.ensureScheduled(this)
                else GuardianAutoSyncScheduler.cancel(this)
                status.text = if (consent.isChecked) "Configuración protegida. El envío automático cada 2 horas está autorizado." else
                    "Configuración protegida. El envío está desactivado porque no hay consentimiento."
                Toast.makeText(this, "Configuración guardada de forma cifrada.", Toast.LENGTH_SHORT).show()
            } catch (e: Exception) {
                status.text = e.message ?: "No se pudo guardar la configuración."
            }
        }

        val send = Button(this).apply {
            text = "ENVIAR CAPTURA AHORA"
            textSize = 15f
            setTypeface(null, android.graphics.Typeface.BOLD)
            minHeight = dp(54)
            setTextColor(-1)
            background = rounded(GREEN_MAIN, 14)
            setPadding(dp(18), dp(12), dp(18), dp(12))
        }
        root.addView(send)
        send.setOnClickListener {
            val config = GuardianConfigStore.read(this)
            if (config == null) {
                status.text = "Primero guarda el identificador y el token de esta instalación."
                return@setOnClickListener
            }
            if (!config.consent || !consent.isChecked) {
                status.text = "El envío está desactivado. Marca el consentimiento y guarda la configuración."
                return@setOnClickListener
            }
            send.isEnabled = false
            status.text = "Preparando captura agregada..."
            Thread {
                val result = try {
                    GuardianSnapshotExporter.export(applicationContext, config.installationId, config.ingestToken)
                } catch (_: Exception) {
                    GuardianSnapshotExporter.ExportResult(false, 0, "No se pudo preparar o enviar la captura.")
                }
                runOnUiThread {
                    send.isEnabled = true
                    status.text = result.message
                }
            }.start()
        }

        val disable = Button(this).apply {
            text = "DESACTIVAR Y BORRAR CREDENCIALES"
            textSize = 15f
            setTypeface(null, android.graphics.Typeface.BOLD)
            minHeight = dp(54)
            setTextColor(SENE_TEXT)
            background = rounded(-1, 14, SENE_BORDER)
            setPadding(dp(18), dp(12), dp(18), dp(12))
        }
        root.addView(disable)
        disable.setOnClickListener {
            AlertDialog.Builder(this)
                .setTitle("DESACTIVAR SENE GUARDIÁN")
                .setMessage("Se borrarán del dispositivo el identificador y el token guardados. Esto no revoca la instalación del servidor.")
                .setNegativeButton("CANCELAR", null)
                .setPositiveButton("DESACTIVAR") { _, _ ->
                    GuardianConfigStore.clear(this)
                    GuardianSyncState.clear(this)
                    GuardianAutoSyncScheduler.cancel(this)
                    installation.text?.clear()
                    token.text?.clear()
                    consent.isChecked = false
                    status.text = "GUARDIÁN desactivado en este dispositivo."
                }.show()
        }

        GuardianConfigStore.read(this)?.let {
            installation.setText(it.installationId)
            consent.isChecked = it.consent
            status.text = if (it.consent) "Configuración protegida y consentimiento activo." else "Configuración protegida; consentimiento desactivado."
        }
        setContentView(ScrollView(this).apply {
            addView(root, ViewGroup.LayoutParams(-1, -2))
        })
    }
}
