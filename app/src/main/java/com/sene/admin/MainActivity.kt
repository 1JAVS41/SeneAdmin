package com.sene.admin

import androidx.appcompat.app.AppCompatActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.biometric.BiometricManager
import androidx.biometric.BiometricPrompt
import androidx.core.content.ContextCompat
import android.app.AlertDialog
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.graphics.Typeface
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.util.Base64
import android.text.InputType
import android.view.ViewGroup
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import java.io.ByteArrayOutputStream
import java.util.Locale

internal const val GREEN_MAIN=0xFF00A651.toInt()
internal const val GREEN_DARK=0xFF145A43.toInt()
internal const val GREEN_MID=0xFF237A55.toInt()
internal const val SENE_BG=0xFFF4F7F4.toInt()
internal const val SENE_TINT=0xFFDDF4E5.toInt()
internal const val SENE_BORDER=0xFFD5E5DA.toInt()
internal const val SENE_TEXT=0xFF1C2B23.toInt()
internal const val SENE_MUTED=0xFF64748B.toInt()

class MainActivity : AppCompatActivity() {
    @Volatile private var reportEnvelopeProcessing = false
    private var showReportProcessingResult = false
    private lateinit var root: LinearLayout
    private var accessGranted = false
    private var biometricFallbackShown = false
    // M44 (auditoria 2026-12-07): aviso de licencia no vigente, mostrado
    // una sola vez por instancia de la pantalla para no repetir el dialogo
    // en cada redibujado del tablero.
    private var licenseExpiredNoticeShown = false
    // Permiso de avisos (Android 13 en adelante): se pide una sola vez,
    // con palabras sencillas, la primera vez que un aviso no se pudo
    // mostrar por falta de permiso (ver SeneNotifier).
    private val notificationPermissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            try { SeneNotifier.onPermissionResult(this, granted) } catch (_: Exception) { }
        }
    // Foto de producto (2026-12-27): elegir de la galeria sin pedir
    // permiso de almacenamiento (selector del sistema, sin manifest).
    private var pendingPhotoCode = ""
    private var pendingPhotoCategory = ""
    private val productPhotoLauncher =
        registerForActivityResult(ActivityResultContracts.GetContent()) { uri ->
            if (uri != null) savePickedProductPhoto(uri)
        }
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        SeneAdminAutoSyncScheduler.ensureScheduled(this)
        GuardianAutoSyncScheduler.ensureScheduled(this)
        // Recepción automática [SYNC]: el Worker revisa las novedades de
        // SENE VENTAS cada 15 minutos, sin que el dueño apriete nada.
        SeneSyncAutoScheduler.ensureScheduled(this)
        // Push FCM: registra el token de este teléfono para que el servidor
        // avise al instante cuando llegue algo nuevo. Solo se manda si el
        // token cambió; el Worker de 15 min queda de respaldo.
        SeneFcmTokenRegistrar.registerIfChanged(this)
        // No mostrar la pantalla principal hasta crear el PIN o autenticar al dueño.
        // La limpieza de archivos no debe retrasar el acceso inicial a SeneAdmin.
        val cleanupContext = applicationContext
        Thread {
            try { SeneAdminStore.cleanupIfDue(cleanupContext) } catch (_: Exception) { }
            try { InventoryLocalStore.cleanupIfDue(cleanupContext) } catch (_: Exception) { }
            // F-17: la migración del log provisional y el arreglo de los
            // días ya guardados con cierre cruzado (lunes "En curso" +
            // huérfano 00:12 del martes) corren al abrir la app: antes solo
            // se llamaban desde asistencias/sync, que hoy están parados,
            // así que sin esto el arreglo no se vería. Una sola vez por
            // bandera; después solo son dos lecturas de bandera.
            try { AttendanceStore.migrateProvisionalAttendance(cleanupContext) } catch (_: Exception) { }
        }.start()
        if (!AccessPinStore.hasPin(this)) {
            askCreatePin {
                accessGranted = true
                showHome()
            }
        } else {
            requestMainAccess()
        }
    }

    // M44 (auditoria 2026-12-07): puerta de licencia local de SeneAdmin.
    // Consulta /subscription/status con el installation_id que llego por QR
    // (GuardianConfigStore). Solo avisa cuando el servidor responde que el
    // negocio esta vinculado y la licencia no esta vigente; sin red, sin
    // vinculo o sin respuesta no se avisa nada (no se bloquea la pantalla
    // por un fallo de red). No se cierra la app ni se borran datos: solo se
    // avisa que las decisiones locales ya no llegaran a VENTAS hasta
    // renovar la licencia.
    private fun checkLicenseStatus() {
        val installationId = try {
            GuardianConfigStore.read(this)?.installationId
        } catch (_: Exception) {
            null
        }
        if (installationId.isNullOrBlank()) return
        Thread {
            val response = try {
                ServerPairing.post("/subscription/status",
                    org.json.JSONObject().put("installation_id", installationId))
            } catch (_: Exception) {
                null
            } ?: return@Thread
            if (!response.optBoolean("ok", false)) return@Thread
            if (!response.optBoolean("linked", false)) return@Thread
            val active = response.optBoolean("active", false)
            val expired = response.optBoolean("expired", false)
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                // M8: se guarda el estado confirmado; si no está
                // vigente, SeneAdmin queda en solo lectura (se puede
                // ver todo, no decidir) hasta que se renueve.
                val wasReadOnly = LicenseGate.isReadOnly(this)
                LicenseGate.record(this, active)
                if (active) {
                    licenseExpiredNoticeShown = false
                    if (wasReadOnly) showHome()
                    return@runOnUiThread
                }
                if (!wasReadOnly) showHome()
                if (licenseExpiredNoticeShown) return@runOnUiThread
                licenseExpiredNoticeShown = true
                val business = response.optString("business_name").orEmpty()
                val message = if (expired)
                    "La licencia de ${business.ifBlank { "tu negocio" }} esta vencida. Puedes ver tus datos guardados, pero SeneAdmin queda en solo lectura: no se puede autorizar, pagar ni cambiar nada hasta renovar la licencia."
                else
                    "La licencia de ${business.ifBlank { "tu negocio" }} no esta vigente. Puedes ver tus datos guardados, pero SeneAdmin queda en solo lectura: no se puede autorizar, pagar ni cambiar nada hasta que la licencia se active o se renueve."
                AlertDialog.Builder(this).setTitle("LICENCIA NO VIGENTE")
                    .setMessage(message)
                    .setPositiveButton("ENTENDIDO", null).show()
            }
        }.start()
    }

    private fun requestMainAccess() {
        accessGranted = false
        if (AccessPinStore.fingerprintEnabled(this) &&
            BiometricManager.from(this).canAuthenticate(BiometricManager.Authenticators.BIOMETRIC_STRONG) == BiometricManager.BIOMETRIC_SUCCESS) {
            biometricFallbackShown = false
            var failedAttempts = 0
            val prompt = BiometricPrompt(this, ContextCompat.getMainExecutor(this),
                object : BiometricPrompt.AuthenticationCallback() {
                    override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) {
                        accessGranted = true
                        showHome()
                    }
                    override fun onAuthenticationFailed() {
                        failedAttempts++
                        if (failedAttempts >= 5 && !biometricFallbackShown) {
                            biometricFallbackShown = true
                            Toast.makeText(this@MainActivity, "Huella no reconocida. Intenta con tu PIN", Toast.LENGTH_LONG).show()
                            // Cancelar el diálogo biométrico antes de presentar el teclado del PIN.
                            window.decorView.post {
                                promptRef?.cancelAuthentication()
                                showPinAccess()
                            }
                        }
                    }
                    override fun onAuthenticationError(errorCode: Int, errString: CharSequence) {
                        if (!biometricFallbackShown) {
                            biometricFallbackShown = true
                            showPinAccess()
                        }
                    }
                })
            promptRef = prompt
            prompt.authenticate(BiometricPrompt.PromptInfo.Builder()
                .setTitle("SENE ADMIN")
                .setSubtitle("Desbloquea para entrar a la pantalla principal")
                .setNegativeButtonText("USAR PIN")
                .build())
        } else {
            showPinAccess()
        }
    }

    private var promptRef: BiometricPrompt? = null

    private fun showPinAccess() {
        if (isFinishing || isDestroyed || accessGranted) return
        val pin = EditText(this).apply {
            hint = "Tu PIN de SeneAdmin"
            setSingleLine(true)
            inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_VARIATION_PASSWORD
        }
        val dialog = AlertDialog.Builder(this)
            .setTitle("DESBLOQUEAR SENE ADMIN")
            .setMessage("Introduce el PIN que estableciste al configurar la aplicación.")
            .setView(pin)
            .setCancelable(false)
            .setPositiveButton("ENTRAR", null)
            .create()
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                if (AccessPinStore.matches(this, pin.text.toString())) {
                    accessGranted = true
                    dialog.dismiss()
                    showHome()
                } else {
                    pin.text?.clear()
                    pin.error = "PIN incorrecto"
                }
            }
        }
        dialog.show()
    }

    override fun onResume() {
        super.onResume()
        // El tablero se redibuja al volver a la app: lo que llegó por sync
        // mientras estaba en segundo plano se ve sin salir y entrar
        // (auditoría, hallazgo 5). Solo con el acceso ya concedido: en el
        // primer arranque, detrás del diálogo de PIN no se muestra nada.
        if (accessGranted) showHome()
        // Avisos al dueño (2026-12-03): si un aviso no se pudo mostrar
        // por falta de permiso, se le pregunta una sola vez, con palabras
        // sencillas. Solo con el acceso ya concedido, nunca detrás del PIN.
        if (accessGranted) SeneNotifier.askPermissionIfNeeded(this, notificationPermissionLauncher)
        // La actualización se solicita automáticamente cada dos horas.
        // Al volver a primer plano solo se comprueba si ya venció ese intervalo.
        if (ServerPairing.isLinked(this)) {
            AdminPayrollRequestSync.sync(this, false, onComplete = {
                if (!isFinishing && !isDestroyed) processServerReportEnvelopes()
            })
        }
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == SharedInventoryManager.REQUEST_TREE && resultCode == RESULT_OK) {
            val uri = data?.data ?: return
            try {
                SharedInventoryManager.acceptFolder(this, uri)
                Toast.makeText(this, "Carpeta INVENTARIO SENE vinculada", Toast.LENGTH_LONG).show()
                showHome()
                checkForWorkerRecovery()
            } catch (e: Exception) {
                info("NO SE PUDO VINCULAR", "No se pudo vincular la carpeta. Inténtalo de nuevo.")
            }
        }
    }

    /**
     * En un teléfono nuevo, ofrece recuperar los trabajadores y su historial desde
     * los reportes cifrados que ya existen en la carpeta compartida. Nunca modifica
     * ni elimina los archivos de origen.
     */
    private fun checkForWorkerRecovery(after: () -> Unit = {}) {
        val migrationPrefs = getSharedPreferences("sene_admin_worker_recovery", MODE_PRIVATE)
        if (migrationPrefs.getBoolean("completed", false)) {
            after()
            return
        }
        val key = OwnerKeyStore.read(this)
        if (key.isNullOrBlank() || SharedInventoryManager.savedTree(this) == null) {
            after()
            return
        }

        val (progress, updateProgress) = createProcessingDialog(3)
        updateProgress(0, "Buscando respaldos de trabajadores...")
        progress.window?.decorView?.post {
            Thread {
                var reports: List<SeneReport> = emptyList()
                var failure: String? = null
                try {
                    reports = SharedInventoryManager.archivedReports(this@MainActivity, key)
                        .distinctBy { it.id }
                    runOnUiThread {
                        if (!isFinishing && !isDestroyed) updateProgress(2, "Identificando los perfiles disponibles...")
                    }
                } catch (e: Exception) {
                    failure = e.message ?: "No se pudieron revisar los respaldos."
                }

                val workerReports = reports.filter { report ->
                    !report.body.startsWith("SENE-ORDER|1") &&
                        report.body.replace("\r", "").lines().any {
                            it.trim().startsWith("TRABAJADOR:", true)
                        }
                }
                val candidates = workerReports.groupBy { it.workerId }.mapNotNull { (workerId, items) ->
                    val latest = items.maxWithOrNull(
                        compareBy<SeneReport> { it.date }.thenBy { it.time }.thenBy { it.number }
                    ) ?: return@mapNotNull null
                    val name = latest.body.replace("\r", "").lines()
                        .firstOrNull { it.trim().startsWith("TRABAJADOR:", true) }
                        ?.substringAfter(":")?.trim().orEmpty().ifBlank { workerId }
                    workerId to name
                }.sortedBy { it.second.lowercase(Locale.ROOT) }

                runOnUiThread {
                    progress.dismiss()
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    if (failure != null) {
                        info("NO SE PUDIERON REVISAR LOS RESPALDOS", failure!!)
                        after()
                        return@runOnUiThread
                    }
                    if (candidates.isEmpty()) {
                        after()
                        return@runOnUiThread
                    }

                    val names = candidates.joinToString("\n") { "• " + it.second }
                    AlertDialog.Builder(this@MainActivity)
                        .setTitle("RECUPERAR TRABAJADORES")
                        .setMessage(
                            "Encontramos estos perfiles en los reportes guardados de INVENTARIO SENE:\n\n" +
                                names +
                                "\n\n¿Reconoces a estos trabajadores? Si respondes SÍ, SENE ADMIN recuperará sus perfiles, " +
                                "asistencias, solicitudes y movimientos de nómina que estén disponibles en los reportes, " +
                                "además del historial de reportes. Los archivos originales no se modificarán."
                        )
                        .setPositiveButton("SÍ, LOS RECONOZCO") { _, _ ->
                            restoreArchivedWorkerHistory(reports, after)
                        }
                        .setNegativeButton("NO LOS RECONOZCO") { _, _ ->
                            migrationPrefs.edit().putBoolean("completed", true).commit()
                            after()
                        }
                        .setCancelable(false)
                        .show()
                }
            }.start()
        }
    }

    /** Reproduce localmente los reportes en orden cronológico para reconstruir los datos disponibles. */
    private fun restoreArchivedWorkerHistory(reports: List<SeneReport>, after: () -> Unit = {}) {
        val ordered = reports.sortedWith(
            compareBy<SeneReport> { it.date }.thenBy { it.time }.thenBy { it.number }
        )
        val total = (ordered.size + 1).coerceAtLeast(1)
        val (progress, updateProgress) = createProcessingDialog(total)
        updateProgress(0, "Preparando la recuperación...")
        progress.window?.decorView?.post {
            Thread {
                var restoredProfiles = 0
                var restoredReports = 0
                val restoredReportBatch = mutableListOf<SeneReport>()
                val errors = mutableListOf<String>()
                ordered.forEachIndexed { index, report ->
                    try {
                        val ok = if (report.body.startsWith("SENE-ORDER|1")) {
                            OwnerPayrollStore.importOrder(this@MainActivity, report)
                        } else {
                            OwnerPayrollStore.importProfile(this@MainActivity, report)
                        }
                        if (!ok) {
                            errors.add("No se pudieron recuperar los datos de ${report.workerId}.")
                        } else {
                            if (!report.body.startsWith("SENE-ORDER|1")) restoredProfiles++
                            restoredReportBatch.add(report)
                            if(restoredReportBatch.size>=10) {
                                if(SeneAdminStore.saveReports(this@MainActivity,restoredReportBatch)) {
                                    restoredReports+=restoredReportBatch.distinctBy{it.id}.size
                                    restoredReportBatch.clear()
                                } else errors.add("No se pudo guardar un bloque del historial local.")
                            }
                        }
                    } catch (e: Exception) {
                        errors.add("Reporte ${report.number}: " + (e.message ?: "error de recuperación"))
                    }
                    val completed = index + 1
                    runOnUiThread {
                        if (!isFinishing && !isDestroyed) {
                            updateProgress(completed, "Recuperando historial ${completed} de ${ordered.size}...")
                        }
                    }
                }
                try {
                    if(!SeneAdminStore.saveReports(this@MainActivity,restoredReportBatch))
                        errors.add("No se pudo guardar el historial local de reportes.")
                    else restoredReports+=restoredReportBatch.distinctBy{it.id}.size
                } catch(e:Exception) {
                    errors.add(e.message ?: "No se pudo guardar el historial local de reportes.")
                }
                try {
                    OwnerPayrollStore.profiles(this@MainActivity)
                        .filter { it.weeklySalaryCents > 0L }
                        .forEach { profile ->
                            OwnerPayrollStore.createOrGetPayroll(this@MainActivity, profile.id)
                        }
                } catch (e: Exception) {
                    errors.add(e.message ?: "No se pudo preparar la nómina.")
                }
                restoredProfiles = OwnerPayrollStore.profiles(this@MainActivity).size
                runOnUiThread {
                    if (!isFinishing && !isDestroyed) updateProgress(total, "Finalizando la recuperación...")
                    progress.dismiss()
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    if (errors.isEmpty()) {
                        getSharedPreferences("sene_admin_worker_recovery", MODE_PRIVATE)
                            .edit().putBoolean("completed", true).commit()
                    }
                    showHome()
                    val summary = buildString {
                        append("Perfiles y datos de trabajadores procesados: ").append(restoredProfiles)
                        append("\nReportes recuperados: ").append(restoredReports)
                        if (errors.isNotEmpty()) {
                            append("\n\nAlgunos datos no se pudieron recuperar:")
                            errors.take(6).forEach { append("\n• ").append(it) }
                            if (errors.size > 6) append("\nY ").append(errors.size - 6).append(" más.")
                            append("\n\nPuedes volver a vincular la carpeta para reintentar. Los reportes ya recuperados no se duplicarán.")
                        } else {
                            append("\n\nLa recuperación terminó. Los respaldos originales permanecen intactos.")
                        }
                    }
                    AlertDialog.Builder(this@MainActivity).setTitle("RECUPERACIÓN TERMINADA")
                        .setMessage(summary).setPositiveButton("ACEPTAR") { _, _ -> after() }.show()
                }
            }.start()
        }
    }

    /**
     * Primera apertura tras vincular: pide los datos una sola vez de
     * inmediato (syncNow). Solo si hay vínculo por QR y nunca llegó nada:
     * después de la primera vez, el push y el ciclo de 15 min se encargan.
     */
    private fun requestFirstSyncIfNeeded() {
        try {
            if (GuardianConfigStore.read(this) == null) return
            val prefs = getSharedPreferences("sene_admin_first_sync", MODE_PRIVATE)
            if (prefs.getBoolean("requested", false)) return
            if (SeneSyncStore.lastSuccess(this) > 0L) return
            prefs.edit().putBoolean("requested", true).commit()
            SeneSyncReceiver.syncNow(this)
        } catch (_: Exception) {
        }
    }

    private fun showHome() {
        // M44 (auditoria 2026-12-07): SeneAdmin no tenia ninguna puerta de
        // licencia local. Al abrir se consulta /subscription/status y, si la
        // licencia no esta vigente, se avisa: sin esto el dueno seguia
        // autorizando prestamos y pagando nomina sobre datos viejos que el
        // servidor ya rechaza (LICENCIA_NO_VIGENTE) sin enterarse.
        checkLicenseStatus()
        // Primera apertura tras vincular: pedir los datos una vez de
        // inmediato, sin esperar al ciclo automático (auditoría, hallazgo 19).
        requestFirstSyncIfNeeded()
        fun dp(value: Int) = (value * resources.displayMetrics.density + 0.5f).toInt()
        val navy = 0xFF145A43.toInt()
        val pale = 0xFFF4F7F4.toInt()
        root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(18), dp(18), dp(28))
            setBackgroundColor(pale)
        }
        val hero = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(22), dp(22), dp(22), dp(22))
            background = android.graphics.drawable.GradientDrawable(
                android.graphics.drawable.GradientDrawable.Orientation.TL_BR,
                intArrayOf(navy, 0xFF237A55.toInt(), 0xFF27875B.toInt())
            ).apply { cornerRadius = dp(25).toFloat() }
            elevation = dp(5).toFloat()
        }
        val linked = ServerPairing.isLinked(this)
        val guardianConfig = GuardianConfigStore.read(this)
        val guardianLinked = guardianConfig != null
        val headerRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = android.view.Gravity.CENTER_VERTICAL
        }
        val logo = ImageView(this).apply {
            setImageResource(R.drawable.sene_admin_icon)
            scaleType = android.widget.ImageView.ScaleType.FIT_CENTER
            contentDescription = "Logo de SENE"
            isClickable = true
            isFocusable = true
            setOnClickListener { showSeneThanksPresentation() }
        }
        headerRow.addView(logo, LinearLayout.LayoutParams(dp(68), dp(68)).apply {
            rightMargin = dp(16)
        })
        val headerText = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        headerText.addView(TextView(this).apply {
            // Nombre del negocio que llegó con el QR; si aún no llegó
            // ninguno, "SENE ADMIN" (auditoría, hallazgo 9).
            text = if(linked) ServerPairing.businessName(this@MainActivity)
                else guardianConfig?.businessName?.takeIf { it.isNotBlank() } ?: "SENE ADMIN"
            textSize = 24f; typeface = Typeface.DEFAULT_BOLD; setTextColor(-1)
        })
        headerText.addView(TextView(this).apply {
            text = if(guardianLinked) "Conectado a SENE SERVER" else "Sin conexión con SENE SERVER"
            textSize = 13f; typeface = Typeface.DEFAULT_BOLD
            setTextColor(if(guardianLinked) 0xFFDDF4E5.toInt() else 0xFFFFE5D8.toInt())
            setPadding(0, dp(7), 0, 0)
        })
        // A13 (auditoría 2026-12-27): marca de versión visible, leída de
        // la app instalada para que nunca se desincronice del build.
        val installedVersion = try {
            packageManager.getPackageInfo(packageName, 0).versionName
        } catch (_: Exception) { null }
        if (!installedVersion.isNullOrBlank()) {
            headerText.addView(TextView(this).apply {
                text = "Versión $installedVersion"
                textSize = 12f; setTextColor(0xFFDDF4E5.toInt())
                setPadding(0, dp(3), 0, 0)
            })
        }
        headerRow.addView(headerText, LinearLayout.LayoutParams(0, -2, 1f))
        hero.addView(headerRow)
        root.addView(hero, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(20) })

        // L43: avisos que no se pudieron mostrar por falta de permiso: se
        // ven en el tablero aunque el dueño haya dicho "AHORA NO", para que
        // no se pierdan. Tocar un aviso abre su pantalla; el botón activa
        // los avisos. Solo si el permiso sigue sin concederse.
        val pendingNotices = try { SeneNotifier.pendingNotices(this) } catch (_: Exception) { emptyList() }
        val noticesPermissionMissing = android.os.Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(this, android.Manifest.permission.POST_NOTIFICATIONS) !=
            android.content.pm.PackageManager.PERMISSION_GRANTED
        if (pendingNotices.isNotEmpty() && noticesPermissionMissing) {
            val noticesCard = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(16), dp(14), dp(16), dp(14))
                background = android.graphics.drawable.GradientDrawable().apply {
                    setColor(-1); cornerRadius = dp(18).toFloat()
                    setStroke(dp(1), SENE_BORDER)
                }
                elevation = dp(2).toFloat()
            }
            noticesCard.addView(TextView(this).apply {
                text = "AVISOS SIN MOSTRAR (${pendingNotices.size})"
                textSize = 12f; typeface = Typeface.DEFAULT_BOLD; setTextColor(0xFF9C2F25.toInt())
            })
            noticesCard.addView(TextView(this).apply {
                text = "Estos avisos no se pudieron mostrar porque los avisos están apagados. Toca uno para verlo."
                textSize = 12f; setTextColor(SENE_MUTED)
                setPadding(0, dp(4), 0, dp(8))
            })
            // B19 (auditoría 2026-12-27): máximo 10, los más recientes;
            // tocar uno lo quita de la lista y abre su pantalla.
            val visibleNotices = SeneNotifier.visiblePendingNotices(pendingNotices)
            for (notice in visibleNotices) {
                noticesCard.addView(TextView(this).apply {
                    text = "• ${notice.text}"
                    textSize = 13f; setTextColor(SENE_TEXT)
                    setPadding(0, dp(4), 0, dp(4))
                    isClickable = true; isFocusable = true
                    setOnClickListener {
                        SeneNotifier.removePendingNotice(this@MainActivity, notice.id)
                        SeneNotifier.openPendingNotice(this@MainActivity, notice)
                    }
                })
            }
            if (pendingNotices.size > visibleNotices.size) {
                noticesCard.addView(TextView(this).apply {
                    text = "Se muestran los ${visibleNotices.size} más recientes de ${pendingNotices.size}."
                    textSize = 12f; setTextColor(SENE_MUTED)
                    setPadding(0, dp(6), 0, dp(2))
                })
            }
            val enableNoticesButton = TextView(this).apply {
                text = "ACTIVAR AVISOS"
                textSize = 13f; typeface = Typeface.DEFAULT_BOLD; setTextColor(-1)
                gravity = android.view.Gravity.CENTER
                setPadding(0, dp(10), 0, dp(10))
                background = android.graphics.drawable.GradientDrawable().apply {
                    setColor(GREEN_MAIN); cornerRadius = dp(12).toFloat()
                }
                isClickable = true; isFocusable = true
                setOnClickListener {
                    try {
                        notificationPermissionLauncher.launch(android.Manifest.permission.POST_NOTIFICATIONS)
                    } catch (_: Exception) { }
                }
            }
            noticesCard.addView(enableNoticesButton,
                LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8) })
            root.addView(noticesCard, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(20) })
        }

        // ---- Tablero de admin: resumen de hoy con datos reales de la app ----
        // Ventas hoy: mismo criterio que ReportPresentation ("Ventas del día")
        // sobre los reportes de hoy ya recibidos. Sin reporte de ventas, la
        // tarjeta dice "Sin datos de hoy": nunca se inventa una cifra.
        val todayIso = java.text.SimpleDateFormat("yyyy-MM-dd", Locale.US).format(java.util.Date())
        val todayLabel = java.text.SimpleDateFormat("EEEE, d 'de' MMMM 'de' yyyy", Locale("es", "MX"))
            .format(java.util.Date()).replaceFirstChar { it.uppercaseChar() }
        val allReports = SeneAdminStore.reports(this)
        val salesKeys = setOf("VENTAS DEL DIA", "VENTA DEL DIA", "TOTAL DE VENTAS",
            "VENTAS TOTALES", "VENTA NETA DEL DIA", "VENTAS NETAS")
        fun normalizeKey(raw: String) = raw.uppercase(Locale.ROOT)
            .replace("Á", "A").replace("É", "E").replace("Í", "I")
            .replace("Ó", "O").replace("Ú", "U")
            .replace(Regex("\\s+"), " ").trim()
        var salesToday: String? = null
        var salesFromSync = false
        // A1: detalle de venta libre de hoy (nombre y monto por
        // renglón LIBn) para mostrarlo bajo VENTAS HOY.
        var freeSaleDetailToday = ""
        var salesReportTs = 0L
        allReports.filter { normalizeReportDate(it.date) == todayIso }
            .sortedBy { reportTimestamp(it) }
            .forEach { report ->
                report.body.replace("\r", "").lines().forEach { raw ->
                    val line = raw.trim()
                    val sep = line.indexOf(':')
                    if (sep <= 0) return@forEach
                    val key = normalizeKey(line.substring(0, sep))
                    if (key in salesKeys || key.startsWith("VENTAS NETAS ")) {
                        val value = line.substring(sep + 1).trim()
                        if (value.isNotBlank() && value != "-" && !value.equals("N/A", true)) {
                            salesToday = value
                            salesReportTs = reportTimestamp(report)
                        }
                    }
                }
            }
        // B6: ventas de hoy del sync (LOG_SALES) cuando no hay reporte
        // o cuando el sync trae ventas más nuevas que el reporte: el
        // tablero no prefiere un reporte viejo sobre datos nuevos.
        run {
            var syncTotal = 0L
            var syncLatestTs = 0L
            try {
                val log = SeneSyncStore.readLog(this, SeneSyncStore.LOG_SALES)
                for (i in 0 until log.length()) {
                    val row = log.optJSONObject(i) ?: continue
                    val ts = row.optLong("ts", 0L)
                    if (SeneSyncProtocol.dayOf(ts) == todayIso) {
                        syncTotal += row.optLong("totalCents", 0L)
                        if (ts > syncLatestTs) syncLatestTs = ts
                        val detail = row.optJSONArray("freeItems")
                        if (detail != null) {
                            for (j in 0 until detail.length()) {
                                val item = detail.optJSONObject(j) ?: continue
                                val label = item.optString("name") + " " +
                                    OwnerPayrollStore.money(item.optLong("cents", 0L))
                                if (freeSaleDetailToday.length < 160) {
                                    freeSaleDetailToday =
                                        if (freeSaleDetailToday.isBlank()) label
                                        else freeSaleDetailToday + " · " + label
                                }
                            }
                        }
                    }
                }
            } catch (_: Exception) { }
            if (syncTotal > 0L && (salesToday == null || syncLatestTs > salesReportTs)) {
                salesToday = OwnerPayrollStore.money(syncTotal)
                salesFromSync = true
            }
        }
        // Productos y poco stock: el inventario más reciente ya recibido
        // (misma fuente que showSeneInventory). Si no hay reporte con
        // inventario, la copia local que dejó el [SYNC] (InventoryLocalStore).
        // Sin inventario en ningún lado, no hay banner.
        // B6: se compara la fecha del reporte con la del inventario
        // del sync y gana el más nuevo (antes el reporte viejo tapaba
        // los datos nuevos del sync).
        val latestReportInventory = allReports
            .sortedWith(compareByDescending<SeneReport> { reportTimestamp(it) }.thenByDescending { it.number })
            .mapNotNull { report ->
                SharedInventoryManager.inventoryFromReport(report)?.let {
                    reportTimestamp(report) to it
                }
            }
            .firstOrNull()
        val latestInventory = latestReportInventory?.second
        val syncInventory = try {
            InventoryLocalStore.snapshot(this, "INVENTARIO_MAESTRO")
                ?: InventoryLocalStore.snapshot(this, "INVENTARIO_SENE")
        } catch (_: Exception) { null }
        val syncInventoryTs = syncInventory?.updated?.let { updated ->
            try {
                java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US)
                    .apply { isLenient = false }.parse(updated)?.time ?: 0L
            } catch (_: Exception) { 0L }
        } ?: 0L
        val effectiveInventory = when {
            syncInventory == null -> latestInventory
            latestInventory == null -> syncInventory
            syncInventoryTs >= (latestReportInventory?.first ?: 0L) -> syncInventory
            else -> latestInventory
        }
        val lowStockCount = effectiveInventory?.items
            ?.distinctBy { it.code.ifBlank { it.name } }
            ?.count { it.stock <= 5 } ?: 0
        // Trabajadores registrados y nómina del periodo vigente (nóminas ya
        // calculadas y guardadas en OwnerPayrollStore).
        val workerProfiles = OwnerPayrollStore.profiles(this)
        val latestPayrolls = workerProfiles.mapNotNull { profile ->
            OwnerPayrollStore.payrolls(this, profile.id).maxByOrNull { it.createdAt }
        }
        val payrollPeriods = latestPayrolls.map { it.period }.distinct()

        val dashboard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        dashboard.addView(TextView(this).apply {
            text = "¡Buen día!"
            textSize = 22f; typeface = Typeface.DEFAULT_BOLD; setTextColor(GREEN_DARK)
        })
        dashboard.addView(TextView(this).apply {
            text = "Resumen de hoy · $todayLabel"
            textSize = 13f; setTextColor(SENE_MUTED)
            setPadding(0, dp(4), 0, dp(2))
        })
        // Protocolo §10.11: mostrar la última sincronización, solo con datos
        // locales (última sincronización guardada, o fecha del reporte más
        // reciente). Sin fuente local, no se pone la línea ni se inventa nada.
        val lastSyncMillis = getSharedPreferences("sene_admin_payroll_sync", MODE_PRIVATE)
            .getLong("last_success", 0L)
        val lastSyncText = when {
            lastSyncMillis > 0L -> "Última sincronización: " +
                java.text.SimpleDateFormat("d 'de' MMMM 'de' yyyy, HH:mm", Locale("es", "MX"))
                    .format(java.util.Date(lastSyncMillis))
            else -> allReports.maxByOrNull { reportTimestamp(it) }
                ?.let { "Último reporte recibido: ${it.date} ${it.time}" }
        }
        if (lastSyncText != null) {
            dashboard.addView(TextView(this).apply {
                text = lastSyncText
                textSize = 12f; setTextColor(SENE_MUTED)
                setPadding(0, dp(2), 0, dp(14))
            })
        }
        // Primera apertura tras vincular, mientras no haya llegado nada: el
        // tablero dice que está recibiendo datos, no solo "Sin datos"
        // (auditoría, hallazgo 19).
        if (guardianLinked && lastSyncMillis == 0L && allReports.isEmpty() &&
            effectiveInventory == null && workerProfiles.isEmpty()) {
            dashboard.addView(TextView(this).apply {
                text = "Recibiendo datos..."
                textSize = 12f; setTextColor(SENE_MUTED)
                setPadding(0, dp(2), 0, dp(14))
            })
        }
        // Si algo de lo último que llegó no se pudo guardar, avisarlo con
        // palabras simples en vez de dejar el tablero como si todo estuviera
        // bien (auditoría, hallazgo 6).
        val lastSyncErrors = try { SeneSyncStore.lastResult(this).third } catch (_: Exception) { 0 }
        if (lastSyncErrors > 0) {
            // F-05: decir qué fue lo que no se guardó, no culpar al
            // inventario cuando la falla es de otra cosa (caja,
            // asistencia, nómina...). Si no hay detalle guardado, texto
            // neutral: no se culpa a nada en concreto.
            val lastErrorDetail = try { SeneSyncStore.lastErrorDetail(this) } catch (_: Exception) { "" }
            dashboard.addView(TextView(this).apply {
                text = if (lastErrorDetail.isNotBlank())
                    "No se pudo guardar todo lo que llegó. $lastErrorDetail Se volverá a intentar."
                else
                    "No se pudo guardar todo lo que llegó. Se volverá a intentar."
                textSize = 12f; setTextColor(0xFF9C2F25.toInt())
                setPadding(0, dp(2), 0, dp(14))
            })
        }
        // M8: aviso fijo de solo lectura (los datos se siguen viendo).
        if (LicenseGate.isReadOnly(this)) {
            dashboard.addView(TextView(this).apply {
                text = "Licencia no vigente: solo lectura. Puedes ver tus datos, " +
                    "pero no autorizar, pagar ni cambiar nada hasta renovarla."
                textSize = 12f; setTextColor(0xFF9C2F25.toInt())
                setPadding(0, dp(2), 0, dp(14))
            })
        }
        // M9: historial de ventas truncado por el tope: avisar.
        if (try { SeneSyncStore.logTruncated(this, SeneSyncStore.LOG_SALES) } catch (_: Exception) { false }) {
            dashboard.addView(TextView(this).apply {
                text = "Aviso: el historial de ventas guardado llegó a su tope y " +
                    "pudo perder ventas viejas; los totales de semanas pasadas pueden salir menores."
                textSize = 12f; setTextColor(0xFF9C2F25.toInt())
                setPadding(0, dp(2), 0, dp(14))
            })
        }
        fun dashboardCard(label: String, value: String, sub: String): LinearLayout {
            val card = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(14), dp(13), dp(14), dp(13))
                background = android.graphics.drawable.GradientDrawable().apply {
                    setColor(-1); cornerRadius = dp(18).toFloat()
                    setStroke(dp(1), SENE_BORDER)
                }
                elevation = dp(2).toFloat()
            }
            card.addView(TextView(this).apply {
                text = label; textSize = 10f; typeface = Typeface.DEFAULT_BOLD
                setTextColor(SENE_MUTED)
            })
            card.addView(TextView(this).apply {
                text = value
                textSize = if (value.length > 12) 15f else 20f
                typeface = Typeface.DEFAULT_BOLD; setTextColor(GREEN_DARK)
                setPadding(0, dp(4), 0, 0)
            })
            card.addView(TextView(this).apply {
                text = sub; textSize = 11f; setTextColor(SENE_MUTED)
                setPadding(0, dp(3), 0, 0)
            })
            return card
        }
        fun dashboardRow(first: LinearLayout, second: LinearLayout) {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
            }
            row.addView(first, LinearLayout.LayoutParams(0, -2, 1f))
            row.addView(second, LinearLayout.LayoutParams(0, -2, 1f).apply { leftMargin = dp(10) })
            dashboard.addView(row, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(10) })
        }
        dashboardRow(
            dashboardCard("VENTAS HOY", salesToday ?: "Sin datos de hoy",
                (if (salesToday == null) "Sin reporte de ventas"
                else if (salesFromSync) "Según lo recibido hoy"
                else "Según reportes de hoy") +
                    if (freeSaleDetailToday.isNotBlank()) {
                        "\nVenta libre: " + freeSaleDetailToday
                    } else ""),
            dashboardCard("PRODUCTOS",
                effectiveInventory?.let { it.items.size.toString() } ?: "Sin datos",
                if (effectiveInventory == null) "Sin inventario recibido"
                else if (latestInventory == null) "En inventario"
                else "En inventario")
        )
        dashboardRow(
            dashboardCard("TRABAJADORES", workerProfiles.size.toString(), "Registrados"),
            dashboardCard("NÓMINA",
                if (latestPayrolls.isEmpty()) "Sin datos"
                else OwnerPayrollStore.money(latestPayrolls.sumOf { it.netCents }),
                if (latestPayrolls.isEmpty()) "Sin nómina calculada"
                else if (payrollPeriods.size == 1) "Periodo ${payrollPeriods.first()}"
                else "Nómina vigente")
        )
        // Turno actual según el log de caja [SYNC] (CA/CC): si el último
        // movimiento es una apertura sin cierre posterior, el turno está
        // abierto; si es un cierre, está cerrado. Sin registros no se
        // muestra nada: nunca se inventa un turno. Toca la tarjeta para
        // ver la caja por fecha.
        val lastCash = cashLogRecords().lastOrNull()
        if (lastCash != null) {
            val turnoCard = when (lastCash.optString("kind")) {
                "CA" -> dashboardCard("TURNO", "Turno abierto", cashOpenSub(lastCash))
                "CC" -> dashboardCard("TURNO", "Turno cerrado", cashCloseSub(lastCash))
                else -> null
            }
            if (turnoCard != null) {
                turnoCard.isClickable = true
                turnoCard.isFocusable = true
                // Abre la caja por fecha en el día del último movimiento:
                // si el turno sigue abierto desde ayer, se ve ahí mismo.
                turnoCard.setOnClickListener {
                    val day = lastCash.optLong("ts", 0L).let {
                        if (it > 0L) SeneSyncProtocol.dayOf(it) else null
                    }
                    openCashByDate(day)
                }
                dashboard.addView(turnoCard, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(10) })
            }
        }
        dashboard.addView(TextView(this).apply {
            text = "ACCIONES RÁPIDAS"
            textSize = 14f; typeface = Typeface.DEFAULT_BOLD; setTextColor(GREEN_DARK)
            setPadding(0, dp(6), 0, dp(10))
        })
        fun quickAction(icon: String, label: String, action: () -> Unit): LinearLayout {
            val card = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                gravity = android.view.Gravity.CENTER
                setPadding(dp(8), dp(13), dp(8), dp(13))
                background = android.graphics.drawable.GradientDrawable().apply {
                    setColor(-1); cornerRadius = dp(18).toFloat()
                    setStroke(dp(1), SENE_BORDER)
                }
                elevation = dp(2).toFloat()
                isClickable = true; isFocusable = true
                setOnClickListener { action() }
            }
            card.addView(TextView(this).apply {
                text = icon; textSize = 22f; gravity = android.view.Gravity.CENTER
                setTextColor(GREEN_DARK)
            })
            card.addView(TextView(this).apply {
                text = label; textSize = 12f; typeface = Typeface.DEFAULT_BOLD
                gravity = android.view.Gravity.CENTER; setTextColor(SENE_TEXT)
                setPadding(0, dp(6), 0, 0)
            })
            return card
        }
        fun quickActionRow(vararg actions: Triple<String, String, () -> Unit>) {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
            }
            actions.forEachIndexed { index, (icon, label, action) ->
                row.addView(quickAction(icon, label, action),
                    LinearLayout.LayoutParams(0, -2, 1f).apply {
                        if (index > 0) leftMargin = dp(10)
                    })
            }
            dashboard.addView(row, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(10) })
        }
        // Trabajadores y Nómina viven en PayrollActivity. Nómina abre directo
        // la nómina cuando hay un solo trabajador (hallazgo 17); con varios,
        // abre la lista. Asistencias tiene su pantalla propia
        // (AttendanceActivity): panel del patrón, registro por PIN, detalle,
        // configuración, correcciones y reportes. Dañados tiene su pantalla propia.
        quickActionRow(
            Triple("▦", "Inventario") { showSeneInventory() },
            Triple("♙", "Trabajadores") { startActivity(Intent(this, PayrollActivity::class.java)) },
            Triple("$", "Nómina") {
                startActivity(Intent(this, PayrollActivity::class.java).apply {
                    putExtra("open_payroll", true)
                })
            }
        )
        quickActionRow(
            Triple("≡", "Reportes") { showReports() },
            Triple("✓", "Asistencias") {
                try {
                    startActivity(Intent(this, AttendanceActivity::class.java))
                } catch (e: Exception) {
                    Toast.makeText(this, "No se pudo abrir Asistencias.", Toast.LENGTH_LONG).show()
                }
            },
            Triple("⚠", "Dañados") { showDamagedProducts() }
        )
        if (effectiveInventory != null && lowStockCount > 0) {
            val banner = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = android.view.Gravity.CENTER_VERTICAL
                setPadding(dp(15), dp(13), dp(15), dp(13))
                background = android.graphics.drawable.GradientDrawable().apply {
                    setColor(0xFFFFF3CD.toInt()); cornerRadius = dp(18).toFloat()
                    setStroke(dp(1), 0xFFE8C468.toInt())
                }
                isClickable = true; isFocusable = true
                setOnClickListener { showSeneInventory() }
            }
            banner.addView(TextView(this).apply {
                text = "⚠"; textSize = 20f; setTextColor(0xFF7A5A00.toInt())
                setPadding(0, 0, dp(10), 0)
            })
            banner.addView(TextView(this).apply {
                text = if (lowStockCount == 1) "Tienes 1 producto con poco stock. Toca para revisarlo."
                else "Tienes $lowStockCount productos con poco stock. Toca para revisarlos."
                textSize = 13f; typeface = Typeface.DEFAULT_BOLD; setTextColor(0xFF7A5A00.toInt())
            }, LinearLayout.LayoutParams(0, -2, 1f))
            dashboard.addView(banner, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(10) })
        }
        root.addView(dashboard, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(18) })

        fun mainOption(icon: String, label: String, detail: String? = null, action: () -> Unit) {
            val card = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = android.view.Gravity.CENTER_VERTICAL
                setPadding(dp(15), dp(15), dp(16), dp(15))
                background = android.graphics.drawable.GradientDrawable().apply {
                    setColor(-1); cornerRadius = dp(19).toFloat()
                    setStroke(dp(1), 0xFFE4EAE5.toInt())
                }
                elevation = dp(2).toFloat()
                isClickable = true; isFocusable = true
                setOnClickListener { action() }
            }
            card.addView(TextView(this).apply {
                text = icon; textSize = 23f; gravity = android.view.Gravity.CENTER
                setTextColor(navy)
                background = android.graphics.drawable.GradientDrawable().apply {
                    setColor(0xFFE6F3EA.toInt()); cornerRadius = dp(15).toFloat()
                }
            }, LinearLayout.LayoutParams(dp(52), dp(52)))
            val labels = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL; setPadding(dp(13), 0, dp(6), 0)
            }
            labels.addView(TextView(this).apply {
                text = label; textSize = 15f; typeface = Typeface.DEFAULT_BOLD
                setTextColor(0xFF194A39.toInt())
            })
            if (!detail.isNullOrBlank()) {
                val detailView = TextView(this).apply {
                    text = detail; textSize = 11f
                    setTextColor(0xFF64748B.toInt())
                    setPadding(0, dp(4), 0, 0)
                }
                labels.addView(detailView)
            }
            card.addView(labels, LinearLayout.LayoutParams(0, -2, 1f))
            card.addView(TextView(this).apply {
                text = "›"; textSize = 28f; setTextColor(0xFF237A55.toInt())
            })
            root.addView(card, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(10) })
        }

        mainOption("!", "PENDIENTES") {
            showPendingReviews()
        }
        mainOption("▤", "CAJA", cashOptionDetail()) {
            openCashByDate()
        }
        mainOption("🗓", "FIN DE SEMANA", weekendOptionDetail()) {
            startActivity(Intent(this, WeekendSummaryActivity::class.java))
        }
        mainOption("⚙", "AJUSTES") {
            showSettings()
        }

        setContentView(ScrollView(this).apply {
            isFillViewport = true; clipToPadding = false; addView(root)
        })
        // Procesar lo ya recibido localmente; el Worker [SYNC] consulta
        // SERVER-SENE cada 15 minutos, sin que el dueño apriete nada.
        processServerReportEnvelopes()
    }

    private fun showServerReportInbox() {
        // El buzón muestra exclusivamente lo que ya está guardado en el teléfono.
        val events = ReportInboxStore.events(this)
        if (events.length() == 0) {
            AlertDialog.Builder(this).setTitle("REPORTES DEL SERVIDOR")
                .setMessage("No hay reportes pendientes en el buzón local. Cuando SERVER-SENE entregue reportes, se guardarán aquí de forma cifrada.")
                .setPositiveButton("ACEPTAR", null).show()
            return
        }
        val lines = (0 until events.length()).mapNotNull { index ->
            val event = events.optJSONObject(index) ?: return@mapNotNull null
            val worker = event.optString("w").ifBlank { "Trabajador" }
            val kindCode = event.optString("k")
            val kind = when (kindCode) {
                "[EC]" -> "Inicio de turno"
                "[CO]" -> "Cierre de jornada"
                "[CA]" -> "Cierre anticipado"
                "[AD]" -> "Cierre administrativo"
                "[SYNC]" -> "Reporte sincronizado"
                else -> kindCode.ifBlank { "Reporte" }
            }
            val date = event.optLong("i").takeIf { it > 0L }?.let {
                java.text.SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US).format(java.util.Date(it))
            }.orEmpty()
            "• $worker · $kind" + if (date.isBlank()) "" else " · $date"
        }
        val message = "Reportes recibidos y protegidos en este dispositivo:\n\n" +
            lines.joinToString("\n") +
            "\n\nLos reportes nuevos se descifran con la clave privada protegida de este dispositivo. Los reportes históricos conservan su compatibilidad y pueden requerir la clave anterior."
        val builder = AlertDialog.Builder(this).setTitle("BUZÓN DE REPORTES")
            .setMessage(message).setPositiveButton("CERRAR", null)
        builder.show()
    }

    /** Descifra e importa reportes en segundo plano; el ACK de recepción ya es durable. */
    private fun processServerReportEnvelopes(showResult: Boolean = false) {
        if (showResult) showReportProcessingResult = true
        if (reportEnvelopeProcessing) return
        reportEnvelopeProcessing = true
        val appContext = applicationContext
        Thread {
            var dialogTitle: String? = null
            var dialogMessage: String? = null
            try {
                // Clave actual primero y luego las históricas (si la clave cambió
                // por QR, los reportes viejos se siguen pudiendo leer).
                val allKeys = OwnerKeyStore.readAllKeys(appContext)
                val legacyKey = allKeys.firstOrNull()
                // La retención también queda fuera del hilo principal y nunca borra
                // respaldos sin disponer de la clave necesaria para verificarlos.
                if (!legacyKey.isNullOrBlank() && SharedInventoryManager.savedTree(appContext) != null) {
                    Thread {
                        try { SharedInventoryManager.cleanupAllIfDue(appContext, legacyKey) }
                        catch (_: Exception) { }
                    }.start()
                }
                val events = ReportInboxStore.events(appContext)
                val imported = mutableListOf<SeneReport>()
                val removeIds = mutableSetOf<String>()
                val failures = mutableListOf<String>()
                for (i in 0 until events.length()) {
                    val event = events.optJSONObject(i) ?: continue
                    val id = event.optString("e")
                    try {
                        val encryptedPayload = event.optString("b")
                        val report = if (encryptedPayload.trimStart().startsWith("SENE-ADMIN-REPORT|2")) {
                            SeneReportV2Reader.read(encryptedPayload)
                        } else {
                            // Reportes v1: se prueban la clave actual y luego las
                            // históricas, en orden, hasta que una funcione. Si
                            // ninguna abre el reporte, se conserva el fallo actual.
                            var decoded: SeneReport? = null
                            for (candidateKey in allKeys) {
                                try {
                                    decoded = SeneReportReader.read(encryptedPayload, candidateKey)
                                    break
                                } catch (_: Exception) { }
                            }
                            decoded ?: throw IllegalStateException("Este reporte histórico requiere la clave de cifrado anterior.")
                        }
                        val envelopeWorker = event.optString("w")
                        require(envelopeWorker.isBlank() || envelopeWorker == report.workerId) {
                            "El trabajador del sobre no coincide con el reporte cifrado."
                        }
                        val ok = when {
                            report.body.startsWith("SENE-ORDER|1") -> OwnerPayrollStore.importOrder(appContext, report)
                            report.type == SeneWireProtocol.SYNC && report.body.startsWith("SENE VENTAS  •  REPORTE DE MOVIMIENTOS") -> true
                            else -> OwnerPayrollStore.importProfile(appContext, report)
                        }
                        if (!ok) {
                            failures.add("No se pudieron aplicar los datos del reporte ${report.number}.")
                            continue
                        }
                        imported.add(report)
                        removeIds.add(id)
                    } catch (e: Exception) {
                        failures.add(e.message ?: "No se pudo leer un reporte.")
                    }
                }
                if (imported.isNotEmpty() && !SeneAdminStore.saveReports(appContext, imported)) {
                    dialogTitle = "NO SE PUDO GUARDAR"
                    dialogMessage = "Los reportes siguen en el buzón para volver a intentar."
                    return@Thread
                }
                if (!ReportInboxStore.removeImported(appContext, removeIds)) {
                    dialogTitle = "IMPORTACIÓN PARCIAL"
                    dialogMessage = "Los reportes se importaron, pero no se pudo actualizar el buzón. No se borraron los datos recibidos."
                    return@Thread
                }
                if (imported.isNotEmpty() || failures.isNotEmpty()) {
                    dialogTitle = "REPORTES PROCESADOS AUTOMÁTICAMENTE"
                    dialogMessage = "Reportes importados: ${imported.size}" +
                        if (failures.isEmpty()) "\nTodos los reportes válidos quedaron registrados."
                        else "\n\nPendientes por revisar:\n" + failures.take(5).joinToString("\n")
                }
            } catch (e: Exception) {
                dialogTitle = "NO SE PUDO PROCESAR"
                dialogMessage = e.message ?: "Los reportes permanecen guardados para volver a intentar."
            } finally {
                runOnUiThread {
                    reportEnvelopeProcessing = false
                    val shouldShowResult = showReportProcessingResult
                    showReportProcessingResult = false
                    if (shouldShowResult && !isFinishing && !isDestroyed && dialogTitle != null && dialogMessage != null) {
                        AlertDialog.Builder(this@MainActivity).setTitle(dialogTitle)
                            .setMessage(dialogMessage).setPositiveButton("ACEPTAR", null).show()
                    }
                }
            }
        }.start()
    }

    private fun showPendingReviews() {
        AlertDialog.Builder(this).setTitle("PENDIENTES")
            .setItems(arrayOf("PRODUCTOS SIN STOCK", "PRODUCTOS DAÑADOS", "SOLICITUDES DE TRABAJADORES")) { _, which ->
                when(which) {
                    0 -> showOutOfStockProducts()
                    1 -> showDamagedProducts()
                    2 -> startActivity(Intent(this, PayrollActivity::class.java).putExtra("show_requests", true))
                }
            }.setNegativeButton("CERRAR", null).show()
    }

    private fun inventoryTimestamp(value: String): Long {
        val patterns = listOf("yyyy-MM-dd HH:mm:ss", "dd/MM/yyyy HH:mm:ss", "yyyy-MM-dd", "dd/MM/yyyy")
        for (pattern in patterns) {
            val parsed = try {
                java.text.SimpleDateFormat(pattern, Locale.US).apply { isLenient = false }
                    .parse(value.trim())?.time
            } catch (_: Exception) { null }
            if (parsed != null) return parsed
        }
        return 0L
    }

    private fun showOutOfStockProducts() {
        // Primero usa el inventario más reciente de cada trabajador recibido en reportes.
        // Así no se confunde la copia operativa de un turno anterior con la de otro trabajador.
        val candidates = SeneAdminStore.reports(this)
            .sortedWith(compareByDescending<SeneReport> { reportTimestamp(it) }.thenByDescending { it.number })
            .mapNotNull { report ->
                SharedInventoryManager.inventoryFromReport(report)?.let { report to it }
            }
        val latestByWorker = candidates.groupBy { it.first.workerId }.mapNotNull { (workerId, items) ->
            val latest = items.firstOrNull() ?: return@mapNotNull null
            val reportName = latest.first.body.replace("\r", "").lineSequence()
                .firstOrNull { it.trim().startsWith("TRABAJADOR:", true) }
                ?.substringAfter(":")?.trim().orEmpty()
            val name = OwnerPayrollStore.profile(this, workerId)?.name ?: reportName.ifBlank { workerId }
            Triple(name, latest.first.date + " " + latest.first.time, latest.second)
        }.sortedBy { it.first.lowercase(Locale.ROOT) }

        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(14, 12, 14, 12)
            setBackgroundColor(SENE_BG)
        }
        if (latestByWorker.isNotEmpty()) {
            var totalOutOfStock = 0
            latestByWorker.forEach { (workerName, reportDate, snapshot) ->
                val empty = snapshot.items.filter { it.stock <= 0 }.distinctBy { it.code.ifBlank { it.name } }
                totalOutOfStock += empty.size
                addLabel(content, "TRABAJADOR", workerName, SENE_TINT)
                addLabel(content, "INVENTARIO ACTUALIZADO", reportDate, SENE_TINT)
                if (empty.isEmpty()) {
                    addLabel(content, "ESTADO", "Sin productos agotados", 0xFFDDF4E5.toInt())
                } else {
                    empty.sortedBy { it.name.lowercase(Locale.ROOT) }.forEach { item ->
                        addLabel(content, item.name,
                            "Código: " + item.code + " · Existencia: " + item.stock,
                            0xFFFFE8E5.toInt())
                    }
                }
            }
            if (totalOutOfStock == 0) {
                addLabel(content, "ESTADO", "No hay productos agotados en los inventarios más recientes de los trabajadores.", 0xFFDDF4E5.toInt())
            }
            AlertDialog.Builder(this).setTitle("PRODUCTOS SIN STOCK")
                .setView(ScrollView(this).apply { addView(content) })
                .setPositiveButton("CERRAR", null).show()
            return
        }

        // Si aún no hay reportes individuales, consulta la copia compacta local.
        val local = listOfNotNull(
            SharedInventoryManager.localSnapshot(this, "INVENTARIO_SENE"),
            SharedInventoryManager.localSnapshot(this, "INVENTARIO_MAESTRO")
        ).maxByOrNull { inventoryTimestamp(it.updated) }
        if (local == null) {
            info("PRODUCTOS SIN STOCK", "Todavía no hay un inventario válido recibido.")
            return
        }
        val empty = local.items.filter { it.stock <= 0 }.distinctBy { it.code.ifBlank { it.name } }
        addLabel(content, "INVENTARIO ACTUALIZADO", local.updated, SENE_TINT)
        if (local.category != "INVENTARIO_SENE") addLabel(content, "ORIGEN DE LA COPIA", "Inventario maestro", SENE_TINT)
        if (empty.isEmpty()) addLabel(content, "ESTADO", "No hay productos agotados en el inventario más reciente.", 0xFFDDF4E5.toInt())
        empty.sortedBy { it.name.lowercase(Locale.ROOT) }.forEach { item ->
            addLabel(content, item.name, "Código: " + item.code + " · Existencia: " + item.stock, 0xFFFFE8E5.toInt())
        }
        AlertDialog.Builder(this).setTitle("PRODUCTOS SIN STOCK")
            .setView(ScrollView(this).apply { addView(content) })
            .setPositiveButton("CERRAR", null).show()
    }

    /** Nombre del producto por su código, según la última copia de inventario recibida. */
    private fun productNameFor(code: String): String {
        if (code.isBlank()) return code
        return try {
            val snap = InventoryLocalStore.snapshot(this, "INVENTARIO_MAESTRO")
                ?: InventoryLocalStore.snapshot(this, "INVENTARIO_SENE")
            snap?.items?.firstOrNull { it.code == code }?.name?.takeIf { it.isNotBlank() } ?: code
        } catch (_: Exception) { code }
    }

    /** Categoría del producto según el último hecho de catálogo recibido (SI/MC). */
    private fun categoryFor(code: String): String {
        if (code.isBlank()) return ""
        return try {
            val log = SeneSyncStore.readLog(this, SeneSyncStore.LOG_CATALOG)
            var found = ""
            for (i in 0 until log.length()) {
                val row = log.optJSONObject(i) ?: continue
                if (row.optString("code") == code) {
                    val cat = row.optString("category").trim()
                    if (cat.isNotBlank()) found = cat
                }
            }
            found
        } catch (_: Exception) { "" }
    }

    private fun formatDamagedDate(ts: Long): String =
        if (ts <= 0L) "Sin fecha"
        else java.text.SimpleDateFormat("d 'de' MMMM 'de' yyyy, HH:mm", Locale("es", "MX")).format(java.util.Date(ts))

    private fun showDamagedProducts() {
        val reports = SeneAdminStore.reports(this)
            .sortedWith(compareBy<SeneReport> { it.date }.thenBy { it.time }.thenBy { it.number })
        val records = linkedMapOf<String, List<String>>()
        reports.forEach { report ->
            val lines = report.body.replace("\r", "").lines()
            val marker = lines.indexOfLast { it.trim().equals("PRODUCTOS_DANADOS_SENE_V1", true) }
            if (marker < 0) return@forEach
            for (raw in lines.drop(marker + 1)) {
                val line = raw.trim()
                if (line.isBlank() || line.startsWith("ETIQUETA:", true) || line.startsWith("Guarde este reporte", true)) break
                if (line.startsWith("CODIGO", true) || line.startsWith("CÓDIGO", true)) continue
                val parts = line.split("|").map { it.trim() }
                if (parts.size < 6) continue
                val identity = listOf(parts[0], parts[3], parts[4], parts[5]).joinToString("|")
                records.putIfAbsent(identity, parts)
            }
        }
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(14, 12, 14, 12)
            setBackgroundColor(SENE_BG)
        }
        // Dañados que llegaron por el canal nuevo [SYNC] (LOG_DAMAGED), con
        // la misma forma que los de los reportes (auditoría, hallazgo 7).
        val syncDamaged = try {
            val log = SeneSyncStore.readLog(this, SeneSyncStore.LOG_DAMAGED)
            (0 until log.length()).mapNotNull { log.optJSONObject(it) }
        } catch (_: Exception) { emptyList() }
        if (records.isEmpty() && syncDamaged.isEmpty()) {
            addLabel(content, "ESTADO", "No hay productos dañados registrados.", 0xFFDDF4E5.toInt())
        } else {
            records.values.forEach { parts ->
                addLabel(content, parts[1], "Código: " + parts[0] + " · Cantidad: " + parts[2] +
                    "\nFecha: " + parts[3] + "\nMotivo: " + parts[4] + "\nTrabajador: " + parts[5], 0xFFFFE8E5.toInt())
            }
            syncDamaged.forEach { row ->
                val code = row.optString("code")
                val worker = OwnerPayrollStore.profile(this, row.optString("employeeId"))?.name.orEmpty()
                addLabel(content, productNameFor(code), "Código: " + code + " · Cantidad: " + row.optInt("qty", 0) +
                    "\nFecha: " + formatDamagedDate(row.optLong("ts", 0L)) + "\nMotivo: " + row.optString("motive") +
                    (if (worker.isNotBlank()) "\nTrabajador: $worker" else ""), 0xFFFFE8E5.toInt())
            }
        }
        AlertDialog.Builder(this).setTitle("PRODUCTOS DAÑADOS")
            .setView(ScrollView(this).apply { addView(content) })
            .setPositiveButton("CERRAR", null).show()
    }

    /** Movimientos de caja [SYNC] (CA/CC) en orden de llegada, solo datos recibidos. */
    private fun cashLogRecords(): List<org.json.JSONObject> {
        return try {
            val log = SeneSyncStore.readLog(this, SeneSyncStore.LOG_CASH)
            (0 until log.length()).mapNotNull { log.optJSONObject(it) }
        } catch (_: Exception) { emptyList() }
    }

    private fun cashShortDate(ts: Long): String =
        if (ts <= 0L) "" else java.text.SimpleDateFormat("d MMM, HH:mm", Locale("es", "MX"))
            .format(java.util.Date(ts))

    /**
     * El TUR del evento CA/CC es un id interno de VENTAS (UUID): no se
     * muestra nunca. Solo un identificador corto y legible se muestra.
     */
    private fun shiftLabel(shift: String): String? {
        val s = shift.trim()
        if (s.isBlank() || s.length > 12) return null
        if (s.matches(Regex("[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}"))) return null
        return s
    }

    /** Detalle de una apertura (CA) para la tarjeta del tablero. */
    private fun cashOpenSub(record: org.json.JSONObject): String {
        val shift = record.optString("shift").trim()
        val whenText = cashShortDate(record.optLong("ts", 0L))
        val parts = mutableListOf<String>()
        if (whenText.isNotBlank()) parts.add("Desde $whenText")
        shiftLabel(shift)?.let { parts.add("Turno $it") }
        parts.add("Caja inicial " + OwnerPayrollStore.money(record.optLong("initialCents", 0L)))
        return parts.joinToString(" · ")
    }

    /** Detalle de un cierre (CC) para la tarjeta del tablero. */
    private fun cashCloseSub(record: org.json.JSONObject): String {
        val shift = record.optString("shift").trim()
        val whenText = cashShortDate(record.optLong("ts", 0L))
        val parts = mutableListOf<String>()
        if (whenText.isNotBlank()) parts.add(whenText)
        shiftLabel(shift)?.let { parts.add("Turno $it") }
        parts.add("Esperada " + OwnerPayrollStore.money(record.optLong("expectedCents", 0L)))
        if (record.has("countedCents")) {
            parts.add("Contada " + OwnerPayrollStore.money(record.optLong("countedCents", 0L)))
            if (record.has("differenceCents")) {
                val diff = record.optLong("differenceCents", 0L)
                parts.add("Diferencia " + (if (diff > 0) "+" else "") + OwnerPayrollStore.money(diff))
            }
        }
        return parts.joinToString(" · ")
    }

    /** Resumen corto del turno para la opción CAJA. */
    private fun cashOptionDetail(): String {
        val last = cashLogRecords().lastOrNull() ?: return "Sin movimientos de caja"
        val whenText = cashShortDate(last.optLong("ts", 0L))
        return when (last.optString("kind")) {
            "CA" -> "Turno abierto" + if (whenText.isBlank()) "" else " desde $whenText"
            "CC" -> "Turno cerrado" + if (whenText.isBlank()) "" else " · $whenText"
            "PAG" -> "Pago a proveedor" + if (whenText.isBlank()) "" else " · $whenText"
            else -> "Sin movimientos de caja"
        }
    }

    /** Detalle corto de la opción FIN DE SEMANA (2026-12-03). */
    private fun weekendOptionDetail(): String =
        if (Weekend.isSunday(System.currentTimeMillis())) "El resumen de la semana está listo"
        else "El resumen se muestra el domingo"

    /**
     * Abre la caja por fecha (2026-12-03): en el día dado, o en hoy si no
     * se da ninguno. La vista "todo junto" (showCashHistory) se retiró:
     * la caja ahora se ve por día en CashByDateActivity.
     */
    private fun openCashByDate(day: String? = null) {
        val intent = Intent(this, CashByDateActivity::class.java)
        if (!day.isNullOrBlank()) intent.putExtra("day", day)
        startActivity(intent)
    }

    private fun addLabel(parent:LinearLayout,label:String,value:String,accent:Int=SENE_TINT,foreground:Int=GREEN_DARK) {
        val card=LinearLayout(this).apply { orientation=LinearLayout.VERTICAL;setPadding(14,10,14,10)
            background=android.graphics.drawable.GradientDrawable().apply{setColor(accent);cornerRadius=18f} }
        card.addView(TextView(this).apply{text=label.uppercase(Locale.ROOT);textSize=10f;typeface=Typeface.DEFAULT_BOLD;setTextColor(GREEN_DARK)})
        card.addView(TextView(this).apply{text=value;textSize=14f;typeface=Typeface.DEFAULT_BOLD;setTextColor(foreground);setPadding(0,3,0,0)})
        val lp=LinearLayout.LayoutParams(-1,-2);lp.bottomMargin=8;parent.addView(card,lp)
    }

    private fun normalizeReportDate(value: String): String {
        val patterns = listOf("yyyy-MM-dd", "dd/MM/yyyy", "yyyy-MM-dd HH:mm:ss", "dd/MM/yyyy HH:mm:ss")
        for (pattern in patterns) {
            val parsed = try {
                java.text.SimpleDateFormat(pattern, Locale.US).apply { isLenient = false }.parse(value.trim())
            } catch (_: Exception) { null }
            if (parsed != null) return java.text.SimpleDateFormat("yyyy-MM-dd", Locale.US).format(parsed)
        }
        return ""
    }

    private fun reportTimestamp(report: SeneReport): Long {
        val value = report.date.trim() + " " + report.time.trim()
        val patterns = listOf("yyyy-MM-dd HH:mm:ss", "dd/MM/yyyy HH:mm:ss", "yyyy-MM-dd HH:mm", "dd/MM/yyyy HH:mm")
        for (pattern in patterns) {
            val parsed = try {
                java.text.SimpleDateFormat(pattern, Locale.US).apply { isLenient = false }
                    .parse(value)?.time
            } catch (_: Exception) { null }
            if (parsed != null) return parsed
        }
        return 0L
    }

    private fun showSeneInventory() {
        // Inventario por trabajador: se construye únicamente con reportes que ya fueron
        // recibidos, descifrados e importados en la caché local de SeneAdmin.
        val candidates = SeneAdminStore.reports(this)
            .sortedWith(compareByDescending<SeneReport> { reportTimestamp(it) }.thenByDescending { it.number })
            .mapNotNull { report ->
                SharedInventoryManager.inventoryFromReport(report)?.let { report to it }
            }
        val latestByWorker = candidates.groupBy { it.first.workerId }.mapNotNull { (workerId, items) ->
            val latest = items.firstOrNull() ?: return@mapNotNull null
            val reportName = latest.first.body.replace("\r", "").lineSequence()
                .firstOrNull { it.trim().startsWith("TRABAJADOR:", true) }
                ?.substringAfter(":")?.trim().orEmpty()
            val name = OwnerPayrollStore.profile(this, workerId)?.name
                ?: reportName.ifBlank { workerId }
            Triple(name, latest.second, latest.first.date + " " + latest.first.time)
        }.sortedBy { it.first.lowercase(Locale.ROOT) }

        if (latestByWorker.isEmpty()) {
            // Si todavía no llegó un reporte individual, muestra la copia compacta
            // del inventario general recibida del servidor, sin hacer otra consulta.
            showInventory("INVENTARIO_SENE")
            return
        }

        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(14, 12, 14, 12)
            setBackgroundColor(SENE_BG)
        }
        latestByWorker.forEach { (workerName, snapshot, reportDate) ->
            val card = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(14, 12, 14, 12)
                background = android.graphics.drawable.GradientDrawable().apply {
                    setColor(-1)
                    cornerRadius = 18f
                    setStroke(1, SENE_BORDER)
                }
                isClickable = true
                isFocusable = true
                setOnClickListener { showWorkerInventory(workerName, snapshot) }
            }
            addLabel(card, "TRABAJADOR", workerName, SENE_TINT)
            addLabel(card, "ÚLTIMA ACTUALIZACIÓN", reportDate)
            addLabel(card, "PRODUCTOS", snapshot.items.size.toString(), 0xFFDDF4E5.toInt())
            addLabel(card, "EXISTENCIAS TOTALES", snapshot.items.sumOf { it.stock.coerceAtLeast(0).toLong() }.toString(), 0xFFDDF4E5.toInt())
            content.addView(card, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = 10 })
        }
        AlertDialog.Builder(this).setTitle("INVENTARIO SENE · POR TRABAJADOR")
            .setMessage("Selecciona un trabajador para consultar su inventario más reciente guardado en este teléfono.")
            .setView(ScrollView(this).apply { addView(content) })
            .setPositiveButton("CERRAR", null).show()
    }

    private fun showWorkerInventory(workerName: String, snapshot: SharedInventoryManager.Snapshot) {
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(14, 12, 14, 12)
            setBackgroundColor(SENE_BG)
        }
        addLabel(content, "TRABAJADOR", workerName, SENE_TINT)
        addLabel(content, "ÚLTIMA ACTUALIZACIÓN", snapshot.updated, SENE_TINT)
        addLabel(content, "PRODUCTOS REGISTRADOS", snapshot.items.size.toString(), SENE_TINT)
        addLabel(content, "EXISTENCIAS TOTALES", snapshot.items.sumOf { it.stock.coerceAtLeast(0).toLong() }.toString(), 0xFFA5D6A7.toInt())
        // El reporte no trae fotos: se cruzan una sola vez con la copia local.
        val localPhotos = localPhotosByCode()
        snapshot.items.sortedBy { it.name.lowercase(Locale.ROOT) }.forEach { item ->
            val card = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(14, 12, 14, 12)
                background = android.graphics.drawable.GradientDrawable().apply {
                    setColor(-1)
                    cornerRadius = 18f
                }
            }
            addLabel(card, "PRODUCTO", item.name, 0xFFFFE082.toInt())
            addProductPhoto(card, item, localPhotos[item.code.lowercase(Locale.ROOT)].orEmpty())
            addLabel(card, "CÓDIGO", item.code)
            val category = categoryFor(item.code)
            if (category.isNotBlank()) addLabel(card, "CATEGORÍA", category)
            addLabel(card, "PRECIO", OwnerPayrollStore.money(Math.round(item.price * 100.0)))
            addLabel(card, "EXISTENCIA", item.stock.toString(),
                if (item.stock > 0) 0xFFDDF4E5.toInt() else 0xFFFFE8E5.toInt())
            if (item.aisle.isNotBlank()) addLabel(card, "PASILLO", item.aisle)
            if (item.shelf.isNotBlank()) addLabel(card, "ESTANTE", item.shelf)
            content.addView(card, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = 10 })
        }
        AlertDialog.Builder(this).setTitle("INVENTARIO · " + workerName)
            .setView(ScrollView(this).apply { addView(content) })
            .setPositiveButton("CERRAR", null).show()
    }

    private fun showSettings() {
        val pin=EditText(this).apply { hint="PIN de acceso"; setSingleLine(true); inputType=InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_VARIATION_PASSWORD }
        val fingerprint=AccessPinStore.fingerprintEnabled(this)
        val builder=AlertDialog.Builder(this).setTitle("ACCESO A AJUSTES").setMessage("Introduce tu PIN para continuar.")
            .setView(pin).setPositiveButton("ENTRAR",null).setNegativeButton("CANCELAR",null)
        if(fingerprint) builder.setNeutralButton("HUELLA",null)
        val d=builder.create()
        d.setOnShowListener {
            d.getButton(-1).setOnClickListener {
                if(!AccessPinStore.matches(this,pin.text.toString())) { pin.error="PIN incorrecto"; return@setOnClickListener }
                d.dismiss(); showSettingsMenu()
            }
            if(fingerprint) d.getButton(-3).setOnClickListener { authenticateFingerprint { d.dismiss(); showSettingsMenu() } }
        }
        d.show()
    }

    private fun showSettingsMenu() {
        // La vinculación por carpeta compartida ya no se ofrece: la conexión
        // ahora es por QR y los datos pasan solos (auditoría, hallazgo 11).
        val options=arrayOf("Cambiar PIN de acceso","Activar / desactivar huella")
        AlertDialog.Builder(this).setTitle("AJUSTES").setItems(options) { _,which ->
            when(which) { 0->askChangePin(); 1->toggleFingerprint() }
        }.setNegativeButton("CERRAR",null).show()
    }

    private fun askCreatePin(onSaved: () -> Unit = {}) {
        val a=EditText(this).apply { hint="Crea un PIN de 4 a 8 dígitos"; setSingleLine(true); inputType=InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_VARIATION_PASSWORD }
        val b=EditText(this).apply { hint="Confirma tu PIN"; setSingleLine(true); inputType=InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_VARIATION_PASSWORD }
        val box=LinearLayout(this).apply { orientation=LinearLayout.VERTICAL; setPadding(20,8,20,4); addView(a); addView(b) }
        val d=AlertDialog.Builder(this).setTitle("CREA TU PIN DE ACCESO").setMessage("Debes establecer este PIN para continuar. Protege la entrada a AJUSTES.")
            .setView(box).setPositiveButton("GUARDAR PIN",null).create()
        d.setCancelable(false)
        d.setOnShowListener { d.getButton(-1).setOnClickListener {
            val x=a.text.toString()
            if(x.length !in 4..8 || x.any { !it.isDigit() }) { a.error="Usa de 4 a 8 números"; return@setOnClickListener }
            if(x!=b.text.toString()) { b.error="Los PIN no coinciden"; return@setOnClickListener }
            if(!AccessPinStore.save(this,x)) { a.error="No se pudo guardar"; return@setOnClickListener }
            d.dismiss()
            onSaved()
        } }
        d.show()
    }

    private fun askChangePin() {
        val a=EditText(this).apply { hint="Nuevo PIN (4 a 8 dígitos)"; setSingleLine(true); inputType=InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_VARIATION_PASSWORD }
        val b=EditText(this).apply { hint="Confirmar PIN"; setSingleLine(true); inputType=InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_VARIATION_PASSWORD }
        val box=LinearLayout(this).apply { orientation=LinearLayout.VERTICAL; setPadding(20,8,20,4); addView(a); addView(b) }
        val d=AlertDialog.Builder(this).setTitle("CAMBIAR PIN").setView(box).setPositiveButton("GUARDAR",null).setNegativeButton("CANCELAR",null).create()
        d.setOnShowListener { d.getButton(-1).setOnClickListener {
            val x=a.text.toString()
            if(x.length !in 4..8 || x.any { !it.isDigit() }) { a.error="Usa de 4 a 8 números"; return@setOnClickListener }
            if(x!=b.text.toString()) { b.error="Los PIN no coinciden"; return@setOnClickListener }
            if(!AccessPinStore.save(this,x)) { a.error="No se pudo guardar"; return@setOnClickListener }
            d.dismiss(); Toast.makeText(this,"PIN actualizado",Toast.LENGTH_LONG).show()
        } }
        d.show()
    }

    private fun toggleFingerprint() {
        if(AccessPinStore.fingerprintEnabled(this)) { AccessPinStore.setFingerprintEnabled(this,false); info("HUELLA DESACTIVADA","El PIN seguirá protegiendo Ajustes."); return }
        if(BiometricManager.from(this).canAuthenticate(BiometricManager.Authenticators.BIOMETRIC_STRONG)!=BiometricManager.BIOMETRIC_SUCCESS) {
            info("HUELLA NO DISPONIBLE","Registra una huella en los ajustes de seguridad de Android y vuelve a intentarlo."); return
        }
        authenticateFingerprint { AccessPinStore.setFingerprintEnabled(this,true); info("HUELLA ACTIVADA","Ahora puedes usar tu huella o tu PIN para entrar a Ajustes.") }
    }

    private fun authenticateFingerprint(onSuccess:()->Unit) {
        val prompt=BiometricPrompt(this,ContextCompat.getMainExecutor(this),object:BiometricPrompt.AuthenticationCallback() {
            override fun onAuthenticationSucceeded(result:BiometricPrompt.AuthenticationResult) { super.onAuthenticationSucceeded(result); onSuccess() }
            override fun onAuthenticationError(errorCode:Int,errString:CharSequence) { super.onAuthenticationError(errorCode,errString); Toast.makeText(this@MainActivity,errString,Toast.LENGTH_LONG).show() }
        })
        prompt.authenticate(BiometricPrompt.PromptInfo.Builder().setTitle("SENE ADMIN").setSubtitle("Confirma tu identidad para entrar a Ajustes").setNegativeButtonText("CANCELAR").build())
    }

    private fun askOwnerKey() {
        info("CLAVE NO NECESARIA", "La vinculación y los datos nuevos se protegen automáticamente. Los reportes históricos cifrados con el formato anterior no se importan desde este flujo.")
    }


    // ---- Foto de producto (2026-12-27) ----
    // Se muestra solo si existe y decodifica; sin foto la tarjeta queda
    // como siempre. La foto puede venir de VENTAS (campo FOTO) o elegirse
    // aqui mismo: queda guardada solo en este telefono (copia local
    // cifrada) y una foto nueva de VENTAS la reemplaza.

    /** Fotos guardadas en local por codigo, leidas una sola vez por lista. */
    private fun localPhotosByCode(): Map<String, String> {
        return try {
            listOfNotNull(
                InventoryLocalStore.snapshot(this, "INVENTARIO_MAESTRO"),
                InventoryLocalStore.snapshot(this, "INVENTARIO_SENE")
            ).flatMap { it.items }
                .associate { it.code.lowercase(Locale.ROOT) to it.photoBase64 }
        } catch (_: Exception) { emptyMap() }
    }

    private fun addProductPhoto(
        parent: LinearLayout, item: SharedInventoryManager.Item, fallbackPhoto: String = ""
    ) {
        val photo = ProductPhoto.normalize(item.photoBase64)
            ?: ProductPhoto.normalize(fallbackPhoto) ?: return
        val bitmap = decodeProductPhoto(photo) ?: return
        val height = (180 * resources.displayMetrics.density).toInt()
        parent.addView(ImageView(this).apply {
            setImageBitmap(bitmap)
            scaleType = ImageView.ScaleType.FIT_CENTER
            adjustViewBounds = true
            contentDescription = "Foto de " + item.name
            setBackgroundColor(SENE_TINT)
            setPadding(6, 6, 6, 6)
        }, LinearLayout.LayoutParams(-1, height).apply { bottomMargin = 8 })
    }

    /** Decodifica con muestreo: una foto chica en KB pero gigante en pixeles no tumba la pantalla. */
    private fun decodeProductPhoto(base64: String): Bitmap? {
        return try {
            val bytes = Base64.decode(base64, Base64.NO_WRAP)
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
            var sample = 1
            while (maxOf(bounds.outWidth, bounds.outHeight) / sample > 512) sample *= 2
            val options = BitmapFactory.Options().apply { inSampleSize = sample }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)
        } catch (_: Exception) { null }
    }

    private fun showProductPhotoOptions(item: SharedInventoryManager.Item, category: String) {
        if (LicenseGate.isReadOnly(this)) {
            Toast.makeText(this, LicenseGate.READ_ONLY_MESSAGE, Toast.LENGTH_LONG).show()
            return
        }
        val hasPhoto = ProductPhoto.normalize(item.photoBase64) != null
        val options = if (hasPhoto) {
            arrayOf("Cambiar foto desde la galeria", "Quitar foto")
        } else {
            arrayOf("Elegir foto desde la galeria")
        }
        AlertDialog.Builder(this).setTitle(item.name)
            .setItems(options) { _, which ->
                if (which == 0) {
                    pendingPhotoCode = item.code
                    pendingPhotoCategory = category
                    try {
                        productPhotoLauncher.launch("image/*")
                    } catch (_: Exception) {
                        Toast.makeText(this, "No se pudo abrir la galeria.", Toast.LENGTH_LONG).show()
                    }
                } else if (saveProductPhotoLocal(category, item.code, "")) {
                    Toast.makeText(this, "Foto quitada.", Toast.LENGTH_LONG).show()
                } else {
                    Toast.makeText(this, "No se pudo quitar la foto.", Toast.LENGTH_LONG).show()
                }
            }
            .setNegativeButton("CANCELAR", null).show()
    }

    /** Guarda (o quita, con "") la foto en la copia local de esa categoria. */
    private fun saveProductPhotoLocal(category: String, code: String, photoBase64: String): Boolean {
        return try {
            val base = InventoryLocalStore.snapshot(this, category) ?: return false
            val index = base.items.indexOfFirst { it.code.equals(code, true) }
            if (index < 0) return false
            val items = base.items.toMutableList()
            items[index] = items[index].copy(photoBase64 = photoBase64)
            InventoryLocalStore.save(this, base.copy(
                fileName = "FOTO-LOCAL-" + System.currentTimeMillis(),
                updated = SeneSyncProtocol.dateTimeOf(System.currentTimeMillis()),
                items = items
            ))
        } catch (_: Exception) { false }
    }

    private fun savePickedProductPhoto(uri: Uri) {
        val code = pendingPhotoCode
        val category = pendingPhotoCategory
        pendingPhotoCode = ""
        pendingPhotoCategory = ""
        if (code.isBlank() || category.isBlank()) return
        val bitmap = decodePickedPhoto(uri)
        if (bitmap == null) {
            Toast.makeText(this, "No se pudo leer esa imagen.", Toast.LENGTH_LONG).show()
            return
        }
        // Comprimir igual que VENTAS: JPEG chico (<= ~55 KB) para que la
        // copia local no crezca. Si no cabe, se achica y se reintenta.
        var current = bitmap
        var saved = false
        for (attempt in 0 until 6) {
            for (quality in intArrayOf(80, 65, 50, 35)) {
                val out = ByteArrayOutputStream()
                if (!current.compress(Bitmap.CompressFormat.JPEG, quality, out)) continue
                val bytes = out.toByteArray()
                if (bytes.size > 55 * 1024) continue
                val encoded = ProductPhoto.normalize(
                    Base64.encodeToString(bytes, Base64.NO_WRAP)) ?: continue
                saved = saveProductPhotoLocal(category, code, encoded)
                break
            }
            if (saved) break
            if (current.width <= 160 && current.height <= 160) break
            current = Bitmap.createScaledBitmap(
                current,
                maxOf(1, current.width * 3 / 4),
                maxOf(1, current.height * 3 / 4),
                true
            )
        }
        Toast.makeText(
            this,
            if (saved) "Foto guardada. Se ve en Inventario."
            else "No se pudo guardar la foto.",
            Toast.LENGTH_LONG
        ).show()
    }

    /** Lee la imagen elegida muestreada a <=512 px y derecha segun su orientacion. */
    private fun decodePickedPhoto(uri: Uri): Bitmap? {
        return try {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            contentResolver.openInputStream(uri)?.use {
                BitmapFactory.decodeStream(it, null, bounds)
            } ?: return null
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
            var sample = 1
            while (maxOf(bounds.outWidth, bounds.outHeight) / sample > 512) sample *= 2
            val options = BitmapFactory.Options().apply { inSampleSize = sample }
            val bitmap = contentResolver.openInputStream(uri)?.use {
                BitmapFactory.decodeStream(it, null, options)
            } ?: return null
            rotatePickedPhoto(uri, bitmap)
        } catch (_: Exception) { null }
    }

    private fun rotatePickedPhoto(uri: Uri, bitmap: Bitmap): Bitmap {
        if (Build.VERSION.SDK_INT < 24) return bitmap
        return try {
            val orientation = contentResolver.openInputStream(uri)?.use { stream ->
                android.media.ExifInterface(stream).getAttributeInt(
                    android.media.ExifInterface.TAG_ORIENTATION,
                    android.media.ExifInterface.ORIENTATION_NORMAL
                )
            } ?: return bitmap
            val degrees = when (orientation) {
                android.media.ExifInterface.ORIENTATION_ROTATE_90 -> 90f
                android.media.ExifInterface.ORIENTATION_ROTATE_180 -> 180f
                android.media.ExifInterface.ORIENTATION_ROTATE_270 -> 270f
                else -> 0f
            }
            if (degrees == 0f) bitmap else Bitmap.createBitmap(
                bitmap, 0, 0, bitmap.width, bitmap.height,
                Matrix().apply { postRotate(degrees) }, true
            )
        } catch (_: Exception) { bitmap }
    }

    private fun showInventory(category: String) {
        val title = if (category == "INVENTARIO_MAESTRO") "INVENTARIO MAESTRO" else "INVENTARIO SENE"
        // Esta pantalla consulta exclusivamente la caché local que SeneAdmin recibió
        // mediante sincronización. No lee carpetas compartidas ni consulta SERVER-SENE.
        val requested = InventoryLocalStore.snapshot(this, category)
        val latest = if (category == "INVENTARIO_SENE") {
            listOfNotNull(requested, InventoryLocalStore.snapshot(this, "INVENTARIO_MAESTRO"))
                .maxByOrNull { inventoryTimestamp(it.updated) }
        } else requested
        if (latest == null) {
            info(title, "Todavía no hay una copia local recibida. Cuando llegue la próxima sincronización, el inventario quedará guardado aquí para consultarlo sin conexión.")
            return
        }
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(14, 12, 14, 12)
            setBackgroundColor(SENE_BG)
        }
        addLabel(content, "Última actualización", latest.updated, SENE_TINT)
        if (latest.category != category) addLabel(content, "Origen de la copia", "Inventario maestro", SENE_TINT)
        addLabel(content, "Productos registrados", latest.items.size.toString(), SENE_TINT)
        addLabel(content, "Existencias totales", latest.items.sumOf { it.stock.coerceAtLeast(0).toLong() }.toString(), 0xFFA5D6A7.toInt())
        latest.items.sortedBy { it.name.lowercase(Locale.ROOT) }.forEach { item ->
            val card = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(14, 12, 14, 12)
                background = android.graphics.drawable.GradientDrawable().apply {
                    setColor(-1)
                    cornerRadius = 18f
                }
            }
            card.addView(TextView(this).apply {
                text = "PRODUCTO"
                textSize = 10f
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(GREEN_DARK)
                setPadding(8, 4, 8, 4)
                background = android.graphics.drawable.GradientDrawable().apply {
                    setColor(0xFFFFE082.toInt())
                    cornerRadius = 10f
                }
            })
            card.addView(TextView(this).apply {
                text = item.name
                textSize = 16f
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(GREEN_DARK)
                setPadding(0, 0, 0, 7)
            })
            addProductPhoto(card, item)
            addLabel(card, "Código", item.code)
            val category = categoryFor(item.code)
            if (category.isNotBlank()) addLabel(card, "Categoría", category)
            addLabel(card, "Precio", OwnerPayrollStore.money(Math.round(item.price * 100.0)))
            addLabel(card, "Existencia", item.stock.toString(),
                if (item.stock > 0) 0xFFDDF4E5.toInt() else 0xFFFFE8E5.toInt())
            if (item.aisle.isNotBlank()) addLabel(card, "Pasillo", item.aisle)
            if (item.shelf.isNotBlank()) addLabel(card, "Estante", item.shelf)
            if (!LicenseGate.isReadOnly(this)) {
                card.isClickable = true
                card.isFocusable = true
                card.setOnClickListener { showProductPhotoOptions(item, latest.category) }
                card.addView(TextView(this).apply {
                    text = if (item.photoBase64.isBlank()) "Toca para ponerle una foto"
                        else "Toca para cambiar o quitar la foto"
                    textSize = 12f
                    setTextColor(SENE_MUTED)
                    setPadding(4, 2, 4, 4)
                })
            }
            val lp = LinearLayout.LayoutParams(-1, -2)
            lp.bottomMargin = 10
            content.addView(card, lp)
        }
        AlertDialog.Builder(this).setTitle(title)
            .setView(ScrollView(this).apply { addView(content) })
            .setPositiveButton("CERRAR", null).show()
    }

    private fun createProcessingDialog(totalSteps: Int): Pair<AlertDialog, (Int, String) -> Unit> {
        val total = totalSteps.coerceAtLeast(1)
        val panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(24, 22, 24, 20)
            background = android.graphics.drawable.GradientDrawable().apply {
                setColor(android.graphics.Color.WHITE)
                cornerRadius = 24f
                setStroke(1, SENE_BORDER)
            }
        }
        panel.addView(TextView(this).apply {
            text = "SENE ADMIN"
            textSize = 11f
            letterSpacing = 0.12f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(GREEN_MAIN)
        })
        panel.addView(TextView(this).apply {
            text = "Organizando tu información"
            textSize = 19f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(GREEN_DARK)
            setPadding(0, 5, 0, 4)
        })
        panel.addView(TextView(this).apply {
            text = "Estamos trabajando. No cierres la aplicación."
            textSize = 13f
            setTextColor(0xFF64748B.toInt())
            setPadding(0, 0, 0, 18)
        })
        val bar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 1000
            progress = 0
            progressTintList = android.content.res.ColorStateList.valueOf(GREEN_MAIN)
            progressBackgroundTintList = android.content.res.ColorStateList.valueOf(SENE_BORDER)
        }
        panel.addView(bar, LinearLayout.LayoutParams(-1, (10 * resources.displayMetrics.density).toInt()))
        val status = TextView(this).apply {
            text = "Preparando..."
            textSize = 13f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(SENE_TEXT)
            setPadding(0, 14, 0, 3)
        }
        panel.addView(status)
        val counter = TextView(this).apply {
            text = "0 de $total pasos"
            textSize = 12f
            setTextColor(SENE_MUTED)
        }
        panel.addView(counter)
        val dialog = AlertDialog.Builder(this)
            .setView(panel)
            .setCancelable(false)
            .create()
        dialog.show()
        dialog.window?.setBackgroundDrawable(android.graphics.drawable.ColorDrawable(android.graphics.Color.TRANSPARENT))
        dialog.window?.setLayout((resources.displayMetrics.widthPixels * 0.88f).toInt(), -2)
        val update: (Int, String) -> Unit = { completed, message ->
            val safe = completed.coerceIn(0, total)
            bar.progress = (safe * 1000) / total
            status.text = message
            counter.text = "$safe de $total pasos"
        }
        return dialog to update
    }

    private fun showReports() {
        val reports = SeneAdminStore.reports(this)
        val profiles = (OwnerPayrollStore.profiles(this).map { it.id to it.name } +
            reports.map { it.workerId to (OwnerPayrollStore.profile(this, it.workerId)?.name ?: it.workerId) })
            .distinctBy { it.first }.sortedBy { it.second.lowercase(Locale.ROOT) }
        if (profiles.isEmpty()) { info("REPORTES", "Todavía no hay reportes recibidos."); return }
        val list = LinearLayout(this).apply { orientation=LinearLayout.VERTICAL; setPadding(14,12,14,12); setBackgroundColor(SENE_BG) }
        profiles.forEach { (workerId,name) ->
            val card = LinearLayout(this).apply {
                orientation=LinearLayout.VERTICAL; setPadding(16,14,16,14); elevation=2f
                background=android.graphics.drawable.GradientDrawable().apply { setColor(-1); cornerRadius=18f }
            }
            card.addView(TextView(this).apply { text=name; textSize=16f; typeface=Typeface.DEFAULT_BOLD; setTextColor(GREEN_DARK) })
            card.addView(TextView(this).apply { text="Ventas, caja y actividad importante"; textSize=12f; setTextColor(0xFF64748B.toInt()); setPadding(0,4,0,0) })
            val lp=LinearLayout.LayoutParams(-1,-2); lp.bottomMargin=9; list.addView(card,lp)
            card.setOnClickListener { showWorkerReports(workerId,name) }
        }
        AlertDialog.Builder(this).setTitle("REPORTES").setView(ScrollView(this).apply { addView(list) })
            .setPositiveButton("CERRAR",null).show()
    }

    private fun showWorkerReports(workerId:String,name:String) {
        val reports = SeneAdminStore.reports(this).filter { it.workerId == workerId }
            .sortedWith(compareBy<SeneReport> { it.date }.thenBy { it.time }.thenBy { it.number })
            .asReversed()
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(14, 12, 14, 12)
            setBackgroundColor(SENE_BG)
        }
        if (reports.isEmpty()) {
            addLabel(content, "REPORTES", "Todavía no hay reportes para este trabajador.")
        } else {
            // Resumen de existencias del día y del día anterior, usando únicamente
            // inventarios incluidos en reportes ya recibidos y guardados localmente.
            val today = java.text.SimpleDateFormat("yyyy-MM-dd", Locale.US).format(java.util.Date())
            val yesterdayCalendar = java.util.Calendar.getInstance().apply { add(java.util.Calendar.DAY_OF_YEAR, -1) }
            val yesterday = java.text.SimpleDateFormat("yyyy-MM-dd", Locale.US).format(yesterdayCalendar.time)
            fun inventoryFor(date: String): SharedInventoryManager.Snapshot? =
                reports.asSequence()
                    .filter { normalizeReportDate(it.date) == date }
                    .sortedByDescending { reportTimestamp(it) }
                    .mapNotNull { SharedInventoryManager.inventoryFromReport(it) }
                    .firstOrNull()

            val todayInventory = inventoryFor(today)
            val yesterdayInventory = inventoryFor(yesterday)
            addLabel(
                content,
                "INVENTARIO DE HOY",
                todayInventory?.let { "Tienes ${it.items.size} productos en total. Puedes consultar cuáles son en la sección Inventario." }
                    ?: "Aún no hay registro de inventario de hoy.",
                0xFFDDF4E5.toInt()
            )
            addLabel(
                content,
                "INVENTARIO DE AYER",
                yesterdayInventory?.let { "Ayer tenías ${it.items.size} productos en total." }
                    ?: "Ayer no hay un registro de inventario disponible.",
                SENE_TINT
            )
            // Un solo resumen por fecha; se omiten únicamente eventos técnicos de sincronización.
            val businessReports = reports.filterNot { report ->
                val type = report.type.uppercase(Locale.ROOT)
                type.contains("SYNC") || type == "[AT_SYNC]" || type == "[IN_SYNC]" || type == "[SYNC]"
            }
            businessReports.groupBy { normalizeReportDate(it.date) }
                .filterKeys { it.isNotBlank() }
                .toSortedMap(compareByDescending<String> { it })
                .values.forEach { dayReports ->
                    val ordered = dayReports.sortedBy { reportTimestamp(it) }
                    ReportPresentation.addCard(this, content, ordered)
                }
        }
        AlertDialog.Builder(this).setTitle("REPORTES · " + name)
            .setView(ScrollView(this).apply { addView(content) })
            .setPositiveButton("CERRAR", null).show()
    }

    private fun showWorkerAdministration() {
        val profiles=OwnerPayrollStore.profiles(this).sortedBy{it.name.lowercase(Locale.ROOT)}
        if(profiles.isEmpty()){
            info("ADMINISTRAR TRABAJADORES","No hay perfiles de trabajadores registrados.")
            return
        }
        AlertDialog.Builder(this).setTitle("ADMINISTRAR TRABAJADORES")
            .setItems(profiles.map{it.name}.toTypedArray()){_,which->
                val selected=profiles[which]
                AlertDialog.Builder(this).setTitle("ELIMINAR PERFIL")
                    .setMessage("¿Deseas eliminar el perfil de "+selected.name+"? También se eliminarán sus datos de nómina, movimientos y asistencia guardados en SENE ADMIN. Los reportes importados se conservarán.")
                    .setPositiveButton("ELIMINAR"){_,_->
                        if(OwnerPayrollStore.deleteProfile(this,selected.id)){
                            // Baja de trabajador (2026-12-02): se avisa a
                            // SENE VENTAS con un evento BT por la bandeja
                            // de salida (igual que el TR inverso). El
                            // borrado local ya quedó.
                            val queuedDelete = try { SeneSyncReceiver.queueWorkerDelete(this, selected.id) } catch (_: Exception) { false }
                            if (queuedDelete) {
                                Thread { try { SeneSyncReceiver.flushAdminOutbox(this, force = true) } catch (_: Exception) { } }.start()
                            }
                            Toast.makeText(this,"Perfil eliminado",Toast.LENGTH_LONG).show()
                        }else{
                            info("NO SE PUDO ELIMINAR","No se pudo completar la eliminación del perfil.")
                        }
                    }
                    .setNegativeButton("CANCELAR",null).show()
            }.setNegativeButton("CERRAR",null).show()
    }

    private fun info(title: String, message: String) {
        AlertDialog.Builder(this).setTitle(title).setMessage(message).setPositiveButton("ACEPTAR", null).show()
    }
}
