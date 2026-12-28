package com.sene.admin

import android.app.Activity
import android.app.AlertDialog
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import java.util.Locale

class PayrollActivity : Activity() {
    private lateinit var root: LinearLayout
    private var profileDialog: AlertDialog? = null
    // F-24: el diálogo de perfil se abre una sola vez. Al entrar con profile_id,
    // onCreate lo abre y el callback del sync lo vuelve a pedir al terminar. Si
    // ya hay uno abierto, se cierra antes de abrir el nuevo: nunca quedan dos
    // apilados y al cerrar el de arriba no aparece otro detrás.
    // Ahorro (A2): juntar decisiones. Cada autorizacion o rechazo ya no dispara
    // su propia sincronizacion: se espera 30 s desde la ultima decision y se
    // mandan todas las pendientes en una sola llamada. La decision ya quedo
    // guardada en local, asi que si se cierra la pantalla antes, se envia en
    // la proxima apertura o en el ciclo automatico.
    private val decisionSyncHandler = Handler(Looper.getMainLooper())
    private val decisionSyncRunnable = Runnable { AdminPayrollRequestSync.sync(this, true) }
    private fun scheduleDecisionSync() {
        decisionSyncHandler.removeCallbacks(decisionSyncRunnable)
        decisionSyncHandler.postDelayed(decisionSyncRunnable, 30_000L)
    }
    override fun onDestroy() {
        decisionSyncHandler.removeCallbacks(decisionSyncRunnable)
        super.onDestroy()
    }
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val profileId = intent.getStringExtra("profile_id")
        // La sincronización trabaja en segundo plano. No basta con abrir la pantalla
        // inmediatamente: al terminar hay que volver a leer asistencia y nómina local.
        // Respeta la ventana automática de 15 minutos; no fuerza una consulta al abrir cada perfil.
        AdminPayrollRequestSync.sync(this, false) {
            if (!isFinishing && !isDestroyed) {
                if (!profileId.isNullOrBlank() && OwnerPayrollStore.profile(this, profileId) != null) {
                    showProfile(profileId)
                } else if (!openPayrollDirect()) {
                    render()
                    if (intent.getBooleanExtra("show_requests", false)) showRequests()
                }
            }
        }
        if (profileId.isNullOrBlank()) {
            if (!openPayrollDirect()) {
                render()
                if(intent.getBooleanExtra("show_requests",false)) window.decorView.post { showRequests() }
            }
        } else if (OwnerPayrollStore.profile(this, profileId) != null) {
            // Detrás del diálogo queda la lista real de trabajadores, no un
            // letrero vacío: al cerrar el perfil se vuelve a la lista
            // (2026-12-01: al cerrar quedaba la pantalla en blanco con solo
            // "Perfil del trabajador").
            render()
            showProfile(profileId)
        } else render()
    }

    /**
     * Nómina directa: cuando el tablero pide "Nómina" y hay un solo
     * trabajador, abre su nómina sin pasar por la lista. Con varios
     * trabajadores, o sin el extra "open_payroll", devuelve false y el
     * llamador abre la lista normal (auditoría, hallazgo 17).
     */
    private fun openPayrollDirect(): Boolean {
        if (!intent.getBooleanExtra("open_payroll", false)) return false
        val profiles = try { OwnerPayrollStore.profiles(this) } catch (_: Exception) { emptyList() }
        if (profiles.size != 1) return false
        render()
        showProfile(profiles.first().id)
        return true
    }

    private fun render() {
        fun dp(value: Int) = (value * resources.displayMetrics.density + 0.5f).toInt()
        root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(18), dp(18), dp(28))
            setBackgroundColor(SENE_BG)
        }
        val hero = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(21), dp(21), dp(21), dp(21))
            background = android.graphics.drawable.GradientDrawable(
                android.graphics.drawable.GradientDrawable.Orientation.TL_BR,
                intArrayOf(GREEN_DARK, GREEN_MID, 0xFF27875B.toInt())
            ).apply { cornerRadius = dp(24).toFloat() }
            elevation = dp(4).toFloat()
        }
        hero.addView(TextView(this).apply {
            text = "SENE / ADMIN"; textSize = 11f; letterSpacing = .14f
            typeface = android.graphics.Typeface.DEFAULT_BOLD; setTextColor(0xFFEAF6EF.toInt())
        })
        hero.addView(TextView(this).apply {
            text = "PERSONAL Y NÓMINA"; textSize = 25f
            typeface = android.graphics.Typeface.create("sans-serif", android.graphics.Typeface.BOLD)
            setTextColor(-1); setPadding(0, dp(7), 0, dp(5))
        })
        hero.addView(TextView(this).apply {
            text = "Asistencia, sueldo, descuentos y pagos de cada trabajador."
            textSize = 12f; setTextColor(0xFFEAF6EF.toInt())
        })
        root.addView(hero, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(17) })
        root.addView(TextView(this).apply {
            text = "TRABAJADORES REGISTRADOS"; textSize = 12f; letterSpacing = .1f
            typeface = android.graphics.Typeface.DEFAULT_BOLD; setTextColor(SENE_MUTED)
            setPadding(dp(2), 0, 0, dp(10))
        })
        // Botón visible para editar datos (2026-12-05): lo de modificar
        // estaba muy oculto (solo en Asistencias → detalle → MODIFICAR
        // PERFIL). Al entrar a Trabajadores se ve este botón: elige un
        // trabajador y abre su MODIFICAR PERFIL directo.
        root.addView(Button(this).apply {
            text = "Selecciona un trabajador para editar sus datos"
            setTextColor(-1)
            background = android.graphics.drawable.GradientDrawable().apply {
                setColor(GREEN_DARK); cornerRadius = dp(14).toFloat()
                setStroke(dp(1), GREEN_DARK)
            }
            setOnClickListener { pickWorkerToEdit() }
        }, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(12) })
        val profiles = OwnerPayrollStore.profiles(this).sortedBy { it.name.lowercase(Locale.ROOT) }
        if (profiles.isEmpty()) {
            val empty = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL; setPadding(dp(18), dp(18), dp(18), dp(18))
                background = android.graphics.drawable.GradientDrawable().apply {
                    setColor(-1); cornerRadius = dp(18).toFloat()
                    setStroke(dp(1), SENE_BORDER)
                }
            }
            empty.addView(TextView(this).apply {
                text = "Aún no hay trabajadores"; textSize = 17f
                typeface = android.graphics.Typeface.DEFAULT_BOLD; setTextColor(GREEN_DARK)
            })
            empty.addView(TextView(this).apply {
                text = "Los perfiles aparecerán al recibir reportes de inicio de turno desde SENE VENTAS."
                textSize = 13f; setTextColor(SENE_MUTED); setPadding(0, dp(5), 0, 0)
            })
            root.addView(empty)
        }
        profiles.forEach { p ->
            val subtitle = "Sueldo semanal: ${OwnerPayrollStore.money(p.weeklySalaryCents)} · Pago: ${p.payDay.ifBlank { "Sin configurar" }}" +
                if (OwnerPayrollStore.isPayDay(p)) " · HOY: Revisa SENE VENTAS antes de pagar" else ""
            addCard(p.name, subtitle) { showWorkerMenu(p.id) }
        }
        setContentView(ScrollView(this).apply {
            isFillViewport = true; clipToPadding = false
            addView(root)
        })
    }
    // Elegir un trabajador para editar sus datos (2026-12-05): abre
    // Asistencias directo en su MODIFICAR PERFIL (extra open_config).
    private fun pickWorkerToEdit() {
        val profiles = OwnerPayrollStore.profiles(this).sortedBy { it.name.lowercase(Locale.ROOT) }
        if (profiles.isEmpty()) {
            Toast.makeText(this, "Aún no hay trabajadores registrados.", Toast.LENGTH_LONG).show()
            return
        }
        val names = profiles.map { it.name }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle("Editar datos del trabajador")
            .setItems(names) { _, which ->
                val id = profiles[which].id
                startActivity(android.content.Intent(this, AttendanceActivity::class.java).apply {
                    putExtra("employee_id", id)
                    putExtra("open_config", true)
                })
            }
            .setNegativeButton("CANCELAR", null)
            .show()
    }

    private fun showWorkerMenu(id:String) {
        val profile=OwnerPayrollStore.profile(this,id)?:return
        AlertDialog.Builder(this)
            .setTitle(profile.name)
            .setItems(arrayOf("Consultar nómina y asistencia","Ver reportes","Ver solicitudes")) { _,which ->
                when(which) {
                    0 -> showProfile(id)
                    1 -> showReportsForWorker(id)
                    2 -> showRequests(id)
                }
            }.show()
    }

    private fun requireOwnerPin(onAuthorized:()->Unit) {
        if(!AccessPinStore.hasPin(this)) {
            AlertDialog.Builder(this).setTitle("PIN NO CONFIGURADO")
                .setMessage("Primero configura el PIN privado de SeneAdmin.")
                .setPositiveButton("ACEPTAR",null).show()
            return
        }
        val pin=EditText(this).apply {
            hint="PIN de SeneAdmin"
            inputType=InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_VARIATION_PASSWORD
        }
        val dialog=AlertDialog.Builder(this).setTitle("CONFIRMAR AL PATRÓN")
            .setMessage("Ingresa tu PIN para confirmar esta decisión.")
            .setView(pin).setPositiveButton("AUTORIZAR",null).setNegativeButton("CANCELAR",null).create()
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                if(!AccessPinStore.matches(this,pin.text.toString())) {
                    pin.error="PIN incorrecto"
                    return@setOnClickListener
                }
                dialog.dismiss()
                onAuthorized()
            }
        }
        dialog.show()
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

    private fun showRequests(profileId: String? = null) {
        // Consulta solo datos guardados en el teléfono. Si se abre desde un perfil,
        // nunca mezcla solicitudes de otros trabajadores.
        val all = OwnerPayrollStore.requests(this, profileId)
            .filter { it.type == "PRESTAMO" || it.type == "CONSUMO" }
        val reports = SeneAdminStore.reports(this)
            .filter { profileId.isNullOrBlank() || it.workerId == profileId }
            .sortedWith(compareBy<SeneReport> { it.date }.thenBy { it.time }.thenBy { it.number })
        fun dp(value:Int)=(value*resources.displayMetrics.density+0.5f).toInt()
        val content=LinearLayout(this).apply {
            orientation=LinearLayout.VERTICAL
            setPadding(dp(14),dp(12),dp(14),dp(18))
            setBackgroundColor(SENE_BG)
        }
        var visibleItems = 0
        fun section(label:String) {
            content.addView(TextView(this).apply {
                text=label; textSize=12f; typeface=android.graphics.Typeface.DEFAULT_BOLD
                setTextColor(SENE_MUTED); setPadding(dp(3),dp(10),0,dp(8))
            })
        }
        fun infoCard(title:String, workerId:String, detail:String, accent:Int=SENE_TINT) {
            val worker=OwnerPayrollStore.profile(this,workerId)?.name ?: workerId.ifBlank { "Trabajador" }
            val card=LinearLayout(this).apply {
                orientation=LinearLayout.VERTICAL;setPadding(dp(15),dp(13),dp(15),dp(13))
                background=android.graphics.drawable.GradientDrawable().apply {
                    setColor(-1);cornerRadius=dp(17).toFloat();setStroke(dp(1),SENE_BORDER)
                }
            }
            card.addView(TextView(this).apply {
                text="$title · $worker";textSize=15f;typeface=android.graphics.Typeface.DEFAULT_BOLD
                setTextColor(GREEN_DARK)
            })
            card.addView(TextView(this).apply {
                text=detail;textSize=13f;setTextColor(SENE_MUTED)
                background=android.graphics.drawable.GradientDrawable().apply { setColor(accent);cornerRadius=dp(10).toFloat() }
                setPadding(dp(9),dp(8),dp(9),dp(8))
            })
            content.addView(card,LinearLayout.LayoutParams(-1,-2).apply{bottomMargin=dp(9)})
            visibleItems++
        }

        if(all.isNotEmpty()) section("PRÉSTAMOS Y CONSUMOS")
        all.forEach { request ->
            val worker=OwnerPayrollStore.profile(this,request.profileId)?.name ?: request.profileId
            val kind=if(request.type=="PRESTAMO")"PRÉSTAMO" else "CONSUMO"
            val state=when {
                request.status=="APPROVED" -> "AUTORIZADA"
                request.status=="REJECTED" -> "RECHAZADA"
                request.ownerDecision=="APPROVE" -> "APROBACIÓN PENDIENTE DE ENVÍO"
                request.ownerDecision=="REJECT" -> "RECHAZO PENDIENTE DE ENVÍO"
                else -> "PENDIENTE DE AUTORIZACIÓN"
            }
            val requestTint=when(request.status) {
                "APPROVED" -> 0xFFDDF4E5.toInt()
                "REJECTED" -> 0xFFFFE4E1.toInt()
                else -> SENE_TINT
            }
            val requestText=when(request.status) {
                "APPROVED" -> 0xFF176344.toInt()
                "REJECTED" -> 0xFFB3261E.toInt()
                else -> GREEN_DARK
            }
            val card=LinearLayout(this).apply {
                orientation=LinearLayout.VERTICAL;setPadding(dp(15),dp(13),dp(15),dp(13))
                background=android.graphics.drawable.GradientDrawable().apply {
                    setColor(requestTint);cornerRadius=dp(17).toFloat();setStroke(dp(1),requestText)
                }
            }
            card.addView(TextView(this).apply {
                text="$kind · $worker";textSize=16f;typeface=android.graphics.Typeface.DEFAULT_BOLD
                setTextColor(GREEN_DARK)
            })
            val details=buildString {
                append("Fecha: ").append(request.date).append("\n")
                if(request.type=="PRESTAMO") append("Importe: ").append(OwnerPayrollStore.money(request.amountCents)).append("\n")
                if(request.description.isNotBlank())append("Detalle: ").append(request.description).append("\n")
                if(request.productCode.isNotBlank())append("Producto: ").append(request.productCode).append(" · Cantidad: ").append(request.quantity).append("\n")
                append("Estado: ").append(state)
                if(request.decidedBy.isNotBlank())append("\nAutorizó: ").append(request.decidedBy)
                if(request.rejectionReason.isNotBlank())append("\nMotivo de rechazo: ").append(request.rejectionReason)
            }
            card.addView(TextView(this).apply {
                text=details;textSize=13f;setTextColor(requestText);setPadding(0,dp(7),0,dp(7))
            })
            if(request.status=="PENDING"&&request.ownerDecision.isBlank()) {
                val actions=LinearLayout(this).apply{orientation=LinearLayout.HORIZONTAL}
                actions.addView(Button(this@PayrollActivity).apply {
                    text="AUTORIZAR";isAllCaps=false
                    setOnClickListener {
                        AlertDialog.Builder(this@PayrollActivity)
                            .setTitle("AUTORIZAR $kind")
                            .setMessage(if(request.type=="PRESTAMO") "Al autorizar, el dinero se le entrega al trabajador y el préstamo se descuenta en la nómina. Se avisa a SENE VENTAS. Si ya no cabe en la mitad de lo que lleva ganado hasta ahora, queda pendiente. Si la caja no alcanza o todavía no llegó el dato de caja, tampoco se autoriza y queda pendiente. Si la semana del préstamo ya se pagó, tampoco se autoriza hasta el siguiente ciclo y queda pendiente." else if(request.type=="CONSUMO") "Al autorizar, el consumo se descuenta en la nómina y se baja del inventario. Se avisa a SENE VENTAS. Si ya no cabe en la mitad de lo que lleva ganado hasta ahora, queda pendiente. Si la semana del consumo ya se pagó, tampoco se autoriza hasta el siguiente ciclo y queda pendiente. Un consumo es producto, no dinero de caja: la caja no se revisa." else "La autorización se enviará al servidor. El descuento de nómina y, en consumos, el movimiento de inventario solo se aplicarán cuando el servidor confirme la decisión.")
                            .setPositiveButton("CONFIRMAR") { _, _ ->
                                requireOwnerPin {
                                    if(request.type=="PRESTAMO"||request.type=="CONSUMO") {
                                        // Préstamo o consumo por sync: la decisión es local
                                        // (órdenes del dueño 2026-12-02 00:37 CST préstamo,
                                        // 2026-12-02 11:09 CST consumo). Al autorizar ya queda
                                        // descontado (y en consumos se baja del inventario);
                                        // el aviso a VENTAS sale por la bandeja. En el
                                        // préstamo VENTAS entrega el dinero al recibirlo
                                        // (corrección del dueño 2026-12-02 00:48 CST: el
                                        // dinero no sale de caja al pedirlo, solo al
                                        // autorizar). El consumo no toca la caja.
                                        val isLoan=request.type=="PRESTAMO"
                                        when(OwnerPayrollStore.decideLocalRequest(this@PayrollActivity,request.id,true)) {
                                            OwnerPayrollStore.LocalRequestDecision.APPROVED -> {
                                                val queued=if(isLoan) SeneSyncReceiver.queueLoanDecision(this@PayrollActivity,request,true)
                                                    else SeneSyncReceiver.queueConsumptionDecision(this@PayrollActivity,request,true)
                                                Thread { try { SeneSyncReceiver.flushAdminOutbox(this@PayrollActivity, force=true) } catch (_: Exception) { } }.start()
                                                val okMsg=if(isLoan) "Préstamo autorizado. El dinero se entrega ahora y ya se descuenta en la nómina. Se avisó a SENE VENTAS."
                                                    else "Consumo autorizado. Ya se descuenta en la nómina y se baja del inventario. Se avisó a SENE VENTAS."
                                                if(queued) {
                                                    Toast.makeText(this@PayrollActivity,okMsg,Toast.LENGTH_LONG).show()
                                                } else {
                                                    // A7: la decisión no se pudo avisar a VENTAS:
                                                    // se deshace (vuelve a PENDIENTE, sin descuento)
                                                    // para que el patrón la pueda decidir de nuevo.
                                                    // Si no se pudo deshacer, queda autorizada y
                                                    // el reintento automático la volverá a avisar.
                                                    val reverted=OwnerPayrollStore.revertLocalDecision(this@PayrollActivity,request.id)
                                                    val msg=if(reverted) "No se pudo avisar a SENE VENTAS. La solicitud quedó pendiente, inténtalo de nuevo."
                                                        else "Se autorizó en la nómina pero no se pudo avisar a SENE VENTAS. Se reintentará solo."
                                                    Toast.makeText(this@PayrollActivity,msg,Toast.LENGTH_LONG).show()
                                                }
                                            }
                                            OwnerPayrollStore.LocalRequestDecision.LICENSE_READ_ONLY ->
                                                Toast.makeText(this@PayrollActivity,LicenseGate.READ_ONLY_MESSAGE,Toast.LENGTH_LONG).show()
                                            OwnerPayrollStore.LocalRequestDecision.CANNOT_NOTIFY ->
                                                Toast.makeText(this@PayrollActivity,"No se puede autorizar todavía: esta solicitud no trae el dato para avisar a SENE VENTAS o SeneAdmin no está vinculado. Queda pendiente.",Toast.LENGTH_LONG).show()
                                            OwnerPayrollStore.LocalRequestDecision.INVENTORY_FAILED ->
                                                Toast.makeText(this@PayrollActivity,"No se pudo actualizar el inventario en este teléfono. Queda pendiente: inténtalo de nuevo.",Toast.LENGTH_LONG).show()
                                            OwnerPayrollStore.LocalRequestDecision.CAP_EXCEEDED ->
                                                Toast.makeText(this@PayrollActivity,"No cabe en la mitad de lo que lleva ganado hasta ahora. Queda pendiente: se puede autorizar después.",Toast.LENGTH_LONG).show()
                                            OwnerPayrollStore.LocalRequestDecision.CASH_SHORT -> {
                                                // Caja insuficiente (decisión del dueño 2026-12-02
                                                // 00:56 CST): no se autoriza y queda PENDIENTE.
                                                // Se muestra el saldo guardado y de cuándo es,
                                                // para que el patrón sepa cuánto falta. Solo
                                                // pasa en préstamos: un consumo no revisa la caja.
                                                val cash=OwnerPayrollStore.lastCashBalance(this@PayrollActivity)
                                                val detail=if(cash!=null)" En caja hay ${OwnerPayrollStore.money(cash.cents)} (dato del ${SeneSyncProtocol.dateTimeOf(cash.tsMillis)})." else ""
                                                Toast.makeText(this@PayrollActivity,"La caja no alcanza para este préstamo.$detail No se puede autorizar hasta que haya caja. Queda pendiente.",Toast.LENGTH_LONG).show()
                                            }
                                            OwnerPayrollStore.LocalRequestDecision.CASH_UNKNOWN ->
                                                Toast.makeText(this@PayrollActivity,"Todavía no llegó el dato de caja de SENE VENTAS. No se puede autorizar todavía. Queda pendiente.",Toast.LENGTH_LONG).show()
                                            OwnerPayrollStore.LocalRequestDecision.WEEK_PAID ->
                                                Toast.makeText(this@PayrollActivity,if(isLoan) "La semana de este préstamo ya se pagó. No se puede autorizar hasta el siguiente ciclo. Queda pendiente." else "La semana de este consumo ya se pagó. No se puede autorizar hasta el siguiente ciclo. Queda pendiente.",Toast.LENGTH_LONG).show()
                                            else ->
                                                Toast.makeText(this@PayrollActivity,"No se pudo autorizar. Inténtalo de nuevo.",Toast.LENGTH_LONG).show()
                                        }
                                    } else if(OwnerPayrollStore.queueRequestDecision(this@PayrollActivity,request.id,true)) {
                                        Toast.makeText(this@PayrollActivity,"Autorización guardada. Se enviará al servidor en unos segundos, junto con otras decisiones pendientes.",Toast.LENGTH_LONG).show()
                                        scheduleDecisionSync()
                                    }
                                    showRequests(profileId)
                                }
                            }.setNegativeButton("CANCELAR",null).show()
                    }
                },LinearLayout.LayoutParams(0,-2,1f))
                actions.addView(Button(this@PayrollActivity).apply {
                    text="RECHAZAR";isAllCaps=false
                    setOnClickListener {
                        val reason=EditText(this@PayrollActivity).apply{hint="Motivo (opcional)"}
                        AlertDialog.Builder(this@PayrollActivity).setTitle("RECHAZAR $kind").setView(reason)
                            .setPositiveButton("CONFIRMAR") { _, _ ->
                                requireOwnerPin {
                                    if(request.type=="PRESTAMO"||request.type=="CONSUMO") {
                                        // Préstamo o consumo por sync: el rechazo es local y
                                        // no descuenta nada (órdenes del dueño 2026-12-02
                                        // 00:37 CST préstamo, 2026-12-02 11:09 CST consumo).
                                        // En un consumo tampoco se baja nada del inventario.
                                        // El aviso a VENTAS sale por la bandeja de salida.
                                        val isLoan=request.type=="PRESTAMO"
                                        when(OwnerPayrollStore.decideLocalRequest(this@PayrollActivity,request.id,false,reason.text.toString())) {
                                            OwnerPayrollStore.LocalRequestDecision.REJECTED -> {
                                                val queued=if(isLoan) SeneSyncReceiver.queueLoanDecision(this@PayrollActivity,request,false,reason.text.toString())
                                                    else SeneSyncReceiver.queueConsumptionDecision(this@PayrollActivity,request,false,reason.text.toString())
                                                Thread { try { SeneSyncReceiver.flushAdminOutbox(this@PayrollActivity, force=true) } catch (_: Exception) { } }.start()
                                                val okMsg=if(isLoan) "Préstamo rechazado. No sale dinero de caja ni se descuenta nada. Se avisó a SENE VENTAS."
                                                    else "Consumo rechazado. No se descuenta nada ni se baja del inventario. Se avisó a SENE VENTAS."
                                                if(queued) {
                                                    Toast.makeText(this@PayrollActivity,okMsg,Toast.LENGTH_LONG).show()
                                                } else {
                                                    // A7: el rechazo no se pudo avisar a VENTAS:
                                                    // vuelve a PENDIENTE para decidirlo de nuevo.
                                                    // Si no se pudo deshacer, el reintento
                                                    // automático lo volverá a avisar.
                                                    val reverted=OwnerPayrollStore.revertLocalDecision(this@PayrollActivity,request.id)
                                                    val msg=if(reverted) "No se pudo avisar a SENE VENTAS. La solicitud quedó pendiente, inténtalo de nuevo."
                                                        else "Se rechazó pero no se pudo avisar a SENE VENTAS. Se reintentará solo."
                                                    Toast.makeText(this@PayrollActivity,msg,Toast.LENGTH_LONG).show()
                                                }
                                            }
                                            OwnerPayrollStore.LocalRequestDecision.LICENSE_READ_ONLY ->
                                                Toast.makeText(this@PayrollActivity,LicenseGate.READ_ONLY_MESSAGE,Toast.LENGTH_LONG).show()
                                            OwnerPayrollStore.LocalRequestDecision.CANNOT_NOTIFY ->
                                                Toast.makeText(this@PayrollActivity,"No se puede rechazar todavía: esta solicitud no trae el dato para avisar a SENE VENTAS o SeneAdmin no está vinculado. Queda pendiente.",Toast.LENGTH_LONG).show()
                                            else ->
                                                Toast.makeText(this@PayrollActivity,"No se pudo rechazar. Inténtalo de nuevo.",Toast.LENGTH_LONG).show()
                                        }
                                    } else if(OwnerPayrollStore.queueRequestDecision(this@PayrollActivity,request.id,false,reason.text.toString())) {
                                        Toast.makeText(this@PayrollActivity,"Rechazo guardado. Se enviará al servidor en unos segundos, junto con otras decisiones pendientes.",Toast.LENGTH_LONG).show()
                                        scheduleDecisionSync()
                                    }
                                    showRequests(profileId)
                                }
                            }.setNegativeButton("CANCELAR",null).show()
                    }
                },LinearLayout.LayoutParams(0,-2,1f))
                card.addView(actions)
            }
            content.addView(card,LinearLayout.LayoutParams(-1,-2).apply{bottomMargin=dp(10)})
            visibleItems++
        }

        val damaged = mutableListOf<Triple<String,String,List<String>>>()
        reports.forEach { report ->
            val lines=report.body.replace("\r","").lines()
            val marker=lines.indexOfLast { it.trim().equals("PRODUCTOS_DANADOS_SENE_V1",true) }
            if(marker<0)return@forEach
            for(raw in lines.drop(marker+1)) {
                val line=raw.trim()
                if(line.isBlank()||line.startsWith("ETIQUETA:",true)||line.startsWith("Guarde este reporte",true))break
                if(line.startsWith("CODIGO",true)||line.startsWith("CÓDIGO",true))continue
                val parts=line.split("|").map{it.trim()}
                if(parts.size>=6)damaged.add(Triple(report.workerId,report.date+" "+report.time,parts))
            }
        }
        // Dañados que llegaron por el canal nuevo [SYNC] (LOG_DAMAGED), con
        // la misma forma que los de los reportes (auditoría, hallazgo 7).
        val syncDamaged = try {
            val log = SeneSyncStore.readLog(this, SeneSyncStore.LOG_DAMAGED)
            (0 until log.length()).mapNotNull { log.optJSONObject(it) }
        } catch (_: Exception) { emptyList() }
        if (damaged.isNotEmpty() || syncDamaged.isNotEmpty()) section("PRODUCTOS DAÑADOS")
        damaged.forEach { (workerId,date,parts) ->
            infoCard("PRODUCTO DAÑADO",workerId,
                "Producto: ${parts[1]}\nCódigo: ${parts[0]}\nCantidad: ${parts[2]}\nFecha: ${parts[3].ifBlank{date}}\nMotivo: ${parts[4]}",0xFFFFE8E5.toInt())
        }
        syncDamaged.forEach { row ->
            val code = row.optString("code")
            val productName = try {
                (InventoryLocalStore.snapshot(this, "INVENTARIO_MAESTRO")
                    ?: InventoryLocalStore.snapshot(this, "INVENTARIO_SENE"))
                    ?.items?.firstOrNull { it.code == code }?.name?.takeIf { it.isNotBlank() } ?: code
            } catch (_: Exception) { code }
            val date = row.optLong("ts", 0L).let { ts ->
                if (ts > 0L) java.text.SimpleDateFormat("dd/MM/yyyy HH:mm", Locale("es", "MX")).format(java.util.Date(ts))
                else "Sin fecha"
            }
            infoCard("PRODUCTO DAÑADO", row.optString("employeeId"),
                "Producto: $productName\nCódigo: $code\nCantidad: ${row.optInt("qty", 0)}\nFecha: $date\nMotivo: ${row.optString("motive")}", 0xFFFFE8E5.toInt())
        }

        val latestByWorker=reports.groupBy { it.workerId }.mapNotNull { (_,items) ->
            items.sortedWith(compareByDescending<SeneReport>{reportTimestamp(it)}.thenByDescending{it.number})
                .firstOrNull { SharedInventoryManager.inventoryFromReport(it) != null }
        }
        val outOfStock=latestByWorker.flatMap { report ->
            val snapshot=SharedInventoryManager.inventoryFromReport(report) ?: return@flatMap emptyList()
            snapshot.items.filter { it.stock<=0 }.map { item -> Triple(report.workerId,report.date+" "+report.time,item) }
        }
        if(outOfStock.isNotEmpty()) section("PRODUCTOS SIN STOCK")
        outOfStock.forEach { (workerId,date,item) ->
            infoCard("PRODUCTO SIN STOCK",workerId,
                "Producto: ${item.name}\nCódigo: ${item.code}\nExistencia: ${item.stock}\nInventario del: $date",0xFFFFE8E5.toInt())
        }

        if(visibleItems==0) {
            content.addView(TextView(this).apply {
                text=if(profileId.isNullOrBlank())
                    "No hay solicitudes de trabajadores guardadas todavía. Solo aparecerán préstamos, consumos, productos dañados y productos sin stock recibidos."
                else
                    "Este trabajador todavía no tiene solicitudes ni registros de productos dañados o sin stock."
                textSize=14f;setTextColor(SENE_MUTED);setPadding(dp(12),dp(16),dp(12),dp(16))
            })
        }
        val title=if(profileId.isNullOrBlank())"SOLICITUDES DE TRABAJADORES"
            else "SOLICITUDES · "+(OwnerPayrollStore.profile(this,profileId)?.name ?: profileId)
        AlertDialog.Builder(this).setTitle(title)
            .setView(ScrollView(this).apply{addView(content)})
            .setPositiveButton("CERRAR",null).show()
    }

    private fun addCard(title: String, subtitle: String, action: () -> Unit) {
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = android.view.Gravity.CENTER_VERTICAL
            setPadding(15, 14, 15, 14)
            background = android.graphics.drawable.GradientDrawable().apply {
                setColor(-1); cornerRadius = 19f; setStroke(1, SENE_BORDER)
            }
            elevation = 2f; isClickable = true; isFocusable = true
            setOnClickListener { action() }
        }
        val icon = TextView(this).apply {
            text = "♙"; textSize = 22f; gravity = android.view.Gravity.CENTER
            setTextColor(GREEN_DARK)
            background = android.graphics.drawable.GradientDrawable().apply {
                setColor(SENE_TINT); cornerRadius = 15f
            }
        }
        box.addView(icon, LinearLayout.LayoutParams(48, 48))
        val labels = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; setPadding(12, 0, 5, 0)
        }
        labels.addView(TextView(this).apply {
            text = title; textSize = 15f
            typeface = android.graphics.Typeface.DEFAULT_BOLD; setTextColor(GREEN_DARK)
        })
        labels.addView(TextView(this).apply {
            text = subtitle; textSize = 12f; setTextColor(0xFF64748B.toInt())
            setPadding(0, 4, 0, 0)
        })
        box.addView(labels, LinearLayout.LayoutParams(0, -2, 1f))
        box.addView(TextView(this).apply {
            text = "›"; textSize = 27f; setTextColor(GREEN_MAIN)
        })
        val lp = LinearLayout.LayoutParams(-1, -2)
        lp.bottomMargin = 10
        root.addView(box, lp)
    }
    private fun field(hint: String, number: Boolean = false) = EditText(this).apply {
        this.hint = hint; setSingleLine(true); textSize = 15f
        if (number) inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL
    }
    private fun addProfile() {
        val name=field("Nombre del trabajador"); val id=field("ID único del trabajador"); val phone=field("Teléfono")
        val salary=field("Sueldo semanal",true); val day=field("Día de pago (ej. Viernes)")
        val days=field("Días laborales (ej. Lunes, Martes, Miércoles)")
        val hours=field("Horas por jornada",true)
        val box=LinearLayout(this).apply { orientation=1;setPadding(20,8,20,4);listOf(name,id,phone,salary,day,days,hours).forEach{addView(it)} }
        AlertDialog.Builder(this).setTitle("NUEVO PERFIL").setMessage("Completa todos los datos obligatorios. Las horas de jornada no se asignan automáticamente.")
            .setView(ScrollView(this).apply{addView(box)}).setPositiveButton("GUARDAR",null).setNegativeButton("CANCELAR",null).create().also{d->
                d.setOnShowListener{d.getButton(-1).setOnClickListener{
                    val workerId=id.text.toString().trim();val workerName=name.text.toString().trim()
                    val cleanPhone=phone.text.toString().filter{it.isDigit()}
                    val amount=parseSalaryFieldCents(salary.text.toString())
                    val workHours=hours.text.toString().trim().toIntOrNull()
                    val payDay=day.text.toString().trim()
                    val workDays=days.text.toString().trim()
                    var valid=true
                    if(workerId.isBlank()){id.error="ID requerido";valid=false}
                    if(workerName.isBlank()){name.error="Nombre requerido";valid=false}
                    if(cleanPhone.length !in 10..15){phone.error="Teléfono obligatorio, con 10 a 15 dígitos";valid=false}
                    if(amount==null||amount<=0L){salary.error="Sueldo semanal inválido";valid=false}
                    if(payDay.isBlank()){day.error="Día de pago obligatorio";valid=false}
                    if(workDays.isBlank()){days.error="Días laborales obligatorios";valid=false}
                    if(workHours==null||workHours !in 1..24){hours.error="Indica entre 1 y 24 horas";valid=false}
                    if(!valid)return@setOnClickListener
                    // La fecha de creación se guarda al registrar: sin ella,
                    // los días anteriores al perfil se mostrarían como falta.
                    // Si el ID ya existía, se conserva su fecha original.
                    val createdAt=OwnerPayrollStore.profile(this,workerId)?.createdAt?.takeIf{it.isNotBlank()}
                        ?:java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss",Locale.US).format(java.util.Date())
                    val ok=OwnerPayrollStore.upsertProfile(this,OwnerPayrollStore.Profile(workerId,workerName,cleanPhone,amount!!,payDay,workDays,workHours!!,createdAt))
                    if(!ok){Toast.makeText(this,"No se pudo guardar el perfil",Toast.LENGTH_LONG).show();return@setOnClickListener}
                    d.dismiss();render()
                }}
                d.show()
            }
    }
    // La fecha de creación se guarda de dos formas: como milisegundos
    // (perfiles viejos, ej. 1796184775735) o como "yyyy-MM-dd HH:mm:ss".
    // Aquí solo se muestra bonita: "1 de diciembre de 2026, 22:12".
    // El valor guardado no cambia.
    private fun prettyCreatedAt(raw: String): String {
        val value = raw.trim()
        if (value.isBlank()) return "Sin registro"
        return try {
            if (value.all { it.isDigit() }) {
                val millis = value.toLongOrNull() ?: return "Sin registro"
                if (millis <= 0L) return "Sin registro"
                java.text.SimpleDateFormat("d 'de' MMMM 'de' yyyy, HH:mm", Locale("es", "MX"))
                    .format(java.util.Date(millis))
            } else {
                val parsed = java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US)
                    .parse(value) ?: return value
                java.text.SimpleDateFormat("d 'de' MMMM 'de' yyyy, HH:mm", Locale("es", "MX"))
                    .format(parsed)
            }
        } catch (_: Exception) { value }
    }
    private fun showProfile(id: String) {
        val p = OwnerPayrollStore.profile(this, id) ?: return
        // F-24: si el diálogo de perfil ya está abierto, se cierra antes de
        // abrir el nuevo. Así el segundo llamado (callback del sync, o guardar
        // un movimiento) no apila otro encima: siempre hay uno solo, con los
        // datos recién leídos.
        profileDialog?.takeIf { it.isShowing }?.dismiss()
        profileDialog = null
        // Si la nómina no se pudo armar, se guarda el motivo real para
        // mostrarlo en vez del letrero engañoso "Falta configurar el sueldo
        // semanal" (auditoría, hallazgo 1).
        var payError: String? = null
        val pay = try {
            OwnerPayrollStore.createOrGetPayroll(this, id)
        } catch (e: Exception) {
            payError = e.message?.takeIf { it.isNotBlank() }
            null
        }
        val entries = OwnerPayrollStore.entries(this, id)
        val allPayrolls = OwnerPayrollStore.payrolls(this, id).sortedByDescending { it.createdAt }
        val box = LinearLayout(this).apply { orientation = 1; setPadding(16, 12, 16, 12); setBackgroundColor(SENE_BG) }
        fun tag(label:String,value:String,accent:Int?=null) {
            val normalized=label.uppercase(Locale.ROOT)
            val expense=listOf("FALTA","SALIDA ANTICIPADA","PRÉSTAMO","CONSUMO","DESCUENTO").any{normalized.contains(it)}
            val income=listOf("SUELDO BASE","TOTAL NETO").any{normalized.contains(it)}
            val tint=accent ?: if(expense)0xFFFFE8E5.toInt() else if(income)0xFFDDF4E5.toInt() else SENE_TINT
            val foreground=if(expense)0xFF9C2F25.toInt() else if(income)0xFF176344.toInt() else GREEN_DARK
            val chip=LinearLayout(this).apply { orientation=1; setPadding(14,10,14,10); background=android.graphics.drawable.GradientDrawable().apply { setColor(tint); cornerRadius=18f } }
            chip.addView(TextView(this).apply { text=label.uppercase(Locale.ROOT); textSize=10f; setTextColor(SENE_MUTED); typeface=android.graphics.Typeface.DEFAULT_BOLD })
            chip.addView(TextView(this).apply { text=value; textSize=15f; setTextColor(foreground); typeface=android.graphics.Typeface.DEFAULT_BOLD; setPadding(0,3,0,0) })
            val lp=LinearLayout.LayoutParams(-1,-2); lp.bottomMargin=8; box.addView(chip,lp)
        }
        tag("TRABAJADOR",p.name,SENE_TINT)
        if(p.createdAt.isNotBlank())tag("FECHA Y HORA DE CREACIÓN DEL PERFIL",prettyCreatedAt(p.createdAt))
        if(p.firstShiftAt.isNotBlank())tag("FECHA Y HORA DEL PRIMER INICIO DE TURNO",p.firstShiftAt)
        tag("TELÉFONO",p.phone.ifBlank{"No indicado"})
        tag("DÍA DE PAGO",p.payDay.ifBlank{"Sin configurar"})
        tag("SUELDO SEMANAL",OwnerPayrollStore.money(p.weeklySalaryCents))
        run {
            val attendanceByDay = OwnerPayrollStore.weekAttendance(this, p).associateBy { day ->
                day.day.lowercase(Locale("es", "MX"))
                    .replace("á", "a").replace("é", "e").replace("í", "i")
                    .replace("ó", "o").replace("ú", "u")
            }
            fun dayColor(status: String): Int = when (status) {
                "WORKED", "ADMIN_CLOSED" -> 0xFF168044.toInt()
                // A1: permiso y vacaciones aprobados no son falta.
                "PERMISO", "VACACIONES" -> 0xFF176344.toInt()
                "NOT_WORKED" -> 0xFFD32F2F.toInt()
                "WORKING", "EARLY_EXIT" -> 0xFFEF8C00.toInt()
                else -> 0xFF000000.toInt()
            }
            val chip = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(14, 10, 14, 10)
                background = android.graphics.drawable.GradientDrawable().apply {
                    setColor(SENE_TINT)
                    cornerRadius = 18f
                }
            }
            chip.addView(TextView(this).apply {
                text = "DÍAS LABORALES"
                textSize = 10f
                setTextColor(SENE_MUTED)
                typeface = android.graphics.Typeface.DEFAULT_BOLD
            })
            val rawDays = p.workDays.ifBlank { "Sin configurar" }
            val styledDays = android.text.SpannableString(rawDays)
            val dayPattern = Regex("domingo|lunes|martes|miércoles|miercoles|jueves|viernes|sábado|sabado", RegexOption.IGNORE_CASE)
            dayPattern.findAll(rawDays).forEach { match ->
                val key = match.value.lowercase(Locale("es", "MX"))
                    .replace("á", "a").replace("é", "e").replace("í", "i")
                    .replace("ó", "o").replace("ú", "u")
                val color = dayColor(attendanceByDay[key]?.status.orEmpty())
                styledDays.setSpan(
                    android.text.style.ForegroundColorSpan(color),
                    match.range.first,
                    match.range.last + 1,
                    android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
                )
            }
            chip.addView(TextView(this).apply {
                text = styledDays
                textSize = 15f
                setTextColor(0xFF000000.toInt())
                typeface = android.graphics.Typeface.DEFAULT_BOLD
                setPadding(0, 3, 0, 0)
            })
            val chipParams = LinearLayout.LayoutParams(-1, -2)
            chipParams.bottomMargin = 8
            box.addView(chip, chipParams)
        }
        tag("HORAS DE JORNADA", when {
            p.hours == 1 -> "1 hora"
            p.hours in 2..24 -> p.hours.toString() + " horas"
            else -> "Por definir"
        })
        OwnerPayrollStore.attendanceSummary(this,id)?.let { summary ->
            tag("ÚLTIMO PERÍODO",summary.period)
            tag("DÍAS TRABAJADOS / FALTAS",summary.workedDays.toString()+" trabajados · "+summary.absences+" faltas")
            tag("TURNO",summary.started.ifBlank{"—"}+" · Finalizó: "+summary.closed.ifBlank{"Por definir"})
            if(summary.closingType.isNotBlank())tag("TIPO DE CIERRE",when(summary.closingType){"EARLY_EXIT"->"CIERRE DE TURNO ANTICIPADO";"ADMIN_FORCED","ADMINISTRATIVE"->"CIERRE ADMINISTRATIVO";else->summary.closingType})
            if(summary.closingReason.isNotBlank())tag("MOTIVO",summary.closingReason)
        }
        if (pay != null) {
            fun metricTile(label: String, value: String, expense: Boolean = false): LinearLayout {
                val bg = if (expense) 0xFFFFE8E5.toInt() else 0xFFDDF4E5.toInt()
                val fg = if (expense) 0xFF9C2F25.toInt() else 0xFF176344.toInt()
                return LinearLayout(this).apply {
                    orientation = LinearLayout.VERTICAL
                    setPadding(14, 11, 14, 11)
                    background = android.graphics.drawable.GradientDrawable().apply {
                        setColor(bg)
                        cornerRadius = 14f
                    }
                    addView(TextView(this@PayrollActivity).apply {
                        text = label
                        textSize = 10f
                        typeface = android.graphics.Typeface.DEFAULT_BOLD
                        setTextColor(fg)
                    })
                    addView(TextView(this@PayrollActivity).apply {
                        text = value
                        textSize = 18f
                        typeface = android.graphics.Typeface.DEFAULT_BOLD
                        setTextColor(fg)
                        setPadding(0, 4, 0, 0)
                    })
                }
            }
            fun metricRow(left: LinearLayout, right: LinearLayout) {
                val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
                row.addView(left, LinearLayout.LayoutParams(0, -2, 1f).apply { rightMargin = 7 })
                row.addView(right, LinearLayout.LayoutParams(0, -2, 1f).apply { leftMargin = 7 })
                box.addView(row, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = 8 })
            }
            metricRow(
                metricTile("SUELDO BASE", OwnerPayrollStore.money(pay.grossCents)),
                metricTile("TOTAL NETO", OwnerPayrollStore.money(pay.netCents))
            )
            metricRow(
                metricTile("FALTAS", OwnerPayrollStore.money(pay.absenceCents), true),
                metricTile("CIERRES ANTICIPADOS", OwnerPayrollStore.money(pay.earlyExitCents), true)
            )
            metricRow(
                metricTile("PRÉSTAMOS", OwnerPayrollStore.money(pay.loanCents), true),
                metricTile("CONSUMOS", OwnerPayrollStore.money(pay.consumptionCents), true)
            )
            tag("ESTADO DE NÓMINA", pay.status,
                if (pay.status == "PAGADA") 0xFFDDF4E5.toInt() else 0xFFFFF1D6.toInt())
        } else tag("NÓMINA", payError ?: "No se pudo armar la nómina de este trabajador")
        val attendanceTitle=TextView(this).apply { text="ASISTENCIA DE LA SEMANA"; textSize=14f; typeface=android.graphics.Typeface.DEFAULT_BOLD; setTextColor(GREEN_DARK); setPadding(2,12,2,8) }
        box.addView(attendanceTitle)
        OwnerPayrollStore.weekAttendance(this,p).forEach { day ->
            val (bg,accent,statusText)=when(day.status) {
                "WORKED" -> Triple(0xFFDDF4E5.toInt(),0xFF176344.toInt(),"Jornada completada")
                "EARLY_EXIT" -> Triple(0xFFFFE8D6.toInt(),0xFF9C4A16.toInt(),"Cierre anticipado")
                "ADMIN_CLOSED" -> Triple(SENE_TINT,GREEN_DARK,"Cierre administrativo")
                "WORKING" -> Triple(0xFFFFF1D6.toInt(),0xFF8A5A08.toInt(),"En curso")
                "NOT_WORKED" -> Triple(0xFFFFE4E6.toInt(),0xFF9C2F35.toInt(),"No asistió")
                // A1: permiso y vacaciones aprobados no son falta.
                "PERMISO" -> Triple(SENE_TINT,GREEN_DARK,"Permiso")
                "VACACIONES" -> Triple(SENE_TINT,GREEN_DARK,"Vacaciones")
                "NO_RECORD" -> Triple(SENE_BORDER,SENE_MUTED,"Aún no tenía registro")
                else -> Triple(SENE_BORDER,SENE_MUTED,"Día no iniciado")
            }
            val card=LinearLayout(this).apply {
                orientation=LinearLayout.VERTICAL
                setPadding(14,11,14,11)
                background=android.graphics.drawable.GradientDrawable().apply { setColor(bg); cornerRadius=16f }
            }
            val header=LinearLayout(this).apply { orientation=LinearLayout.HORIZONTAL; gravity=android.view.Gravity.CENTER_VERTICAL }
            val dayNameColor = when (day.status) {
                "WORKED", "ADMIN_CLOSED" -> 0xFF168044.toInt()
                "PERMISO", "VACACIONES" -> 0xFF168044.toInt()
                "NOT_WORKED" -> 0xFFD32F2F.toInt()
                "WORKING", "EARLY_EXIT" -> 0xFFEF8C00.toInt()
                "NO_RECORD" -> 0xFF000000.toInt()
                else -> 0xFF000000.toInt()
            }
            header.addView(TextView(this).apply {
                text=day.day
                textSize=13f; typeface=android.graphics.Typeface.DEFAULT_BOLD
                setTextColor(dayNameColor)
            })
            header.addView(TextView(this).apply {
                text=" · "+day.date
                textSize=13f; typeface=android.graphics.Typeface.DEFAULT_BOLD
                setTextColor(SENE_TEXT)
            },LinearLayout.LayoutParams(0,-2,1f))
            header.addView(TextView(this).apply {
                text=statusText.uppercase(Locale.ROOT); textSize=10f
                typeface=android.graphics.Typeface.DEFAULT_BOLD; setTextColor(accent)
            })
            card.addView(header)
            if(day.shifts.isNotEmpty()) {
                day.shifts.forEach { shift ->
                    card.addView(TextView(this).apply {
                        text=when(shift.number){1->"PRIMER TURNO";2->"SEGUNDO TURNO";else->"TURNO "+shift.number}
                        textSize=11f;typeface=android.graphics.Typeface.DEFAULT_BOLD
                        setTextColor(GREEN_DARK);setPadding(0,8,0,1)
                    })
                    card.addView(TextView(this).apply {
                        text="Entrada: "+shift.started
                        textSize=13f;setTextColor(SENE_TEXT);setPadding(0,2,0,0)
                    })
                    card.addView(TextView(this).apply {
                        text=if(shift.closedAt<=0L)"Salida: En curso" else "Salida: "+shift.closed
                        textSize=13f;setTextColor(if(shift.closedAt<=0L)0xFF8A5A08.toInt() else SENE_MUTED)
                        setPadding(0,2,0,0)
                    })
                }
            } else {
                if(day.started.isNotBlank()) card.addView(TextView(this).apply {
                    text="Entrada: "+day.started;textSize=13f;setTextColor(SENE_TEXT);setPadding(0,6,0,0)
                })
                val exitText=when {
                    day.status=="WORKING" -> "Salida: En curso"
                    day.closed.isNotBlank() -> "Salida: "+day.closed
                    day.started.isNotBlank() -> "Salida: Sin registro"
                    else -> ""
                }
                if(exitText.isNotBlank()) card.addView(TextView(this).apply {
                    text=exitText;textSize=13f;setTextColor(if(day.status=="WORKING")accent else SENE_MUTED);setPadding(0,3,0,0)
                })
            }
            val lp=LinearLayout.LayoutParams(-1,-2); lp.bottomMargin=7; box.addView(card,lp)
        }

        val movementTitle=TextView(this).apply { text="MOVIMIENTOS REGISTRADOS"; textSize=14f; typeface=android.graphics.Typeface.DEFAULT_BOLD; setTextColor(GREEN_DARK); setPadding(2,14,2,8) }
        box.addView(movementTitle)
        // Una FALTA vacía ($0.00 y 0 días sin registro) no se muestra:
        // syncUnrecordedAbsences escribe una por semana aunque no falte
        // ningún día, y la lista se llenaba de semanas en $0.00. Los datos
        // guardados no se tocan y el cálculo de nómina sigue leyéndolos.
        val visibleEntries=entries.filterNot{it.type=="FALTA"&&it.amountCents==0L&&it.description.trim().endsWith(": 0")}
        if(visibleEntries.isEmpty())tag("MOVIMIENTOS","Todavía no hay movimientos.")
        visibleEntries.sortedByDescending { it.date }.forEach { tag(it.type+" · "+it.date,OwnerPayrollStore.money(it.amountCents)+" · "+it.description) }
        val historyTitle=TextView(this).apply { text="HISTORIAL DE NÓMINA"; textSize=14f; typeface=android.graphics.Typeface.DEFAULT_BOLD; setTextColor(GREEN_DARK); setPadding(2,14,2,8) }
        box.addView(historyTitle)
        if(allPayrolls.isEmpty())tag("HISTORIAL","Todavía no hay nóminas.")
        allPayrolls.forEach { tag(it.period+" · "+it.status, "Neto "+OwnerPayrollStore.money(it.netCents)) }
        lateinit var dialog: AlertDialog
        fun option(label: String, action: () -> Unit) {
            box.addView(Button(this).apply {
                text = label; isAllCaps = false
                setOnClickListener { dialog.dismiss(); action() }
            })
        }
        option("CONSULTAR / PAGAR NÓMINA") { payroll(p) }
        dialog = AlertDialog.Builder(this).setTitle("TRABAJADOR · " + p.name)
            .setView(ScrollView(this).apply { addView(box) })
            .setPositiveButton("CERRAR", null).create()
        dialog.setOnDismissListener { if (profileDialog === dialog) profileDialog = null }
        profileDialog = dialog
        dialog.show()
    }

    private fun showReportsForWorker(id: String) {
        val reports = SeneAdminStore.reports(this).filter { it.workerId == id }
            .sortedWith(compareBy<SeneReport> { it.date }.thenBy { it.time }.thenBy { it.number })
            .asReversed()
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(14, 12, 14, 12)
            setBackgroundColor(SENE_BG)
        }
        if (reports.isEmpty()) {
            content.addView(TextView(this).apply {
                text = "Todavía no hay reportes recibidos para este trabajador."
                textSize = 14f
                setTextColor(SENE_MUTED)
                setPadding(8, 16, 8, 16)
            })
        } else {
            // Resume solo el último inventario real de cada día. No se calculan
            // cantidades a partir de reportes que no incluyan un inventario válido.
            fun dayKey(raw: String): String {
                val patterns = listOf("yyyy-MM-dd", "dd/MM/yyyy", "yyyy-MM-dd HH:mm:ss", "dd/MM/yyyy HH:mm:ss")
                for (pattern in patterns) {
                    val parsed = try {
                        java.text.SimpleDateFormat(pattern, Locale.US).apply { isLenient = false }.parse(raw.trim())
                    } catch (_: Exception) { null }
                    if (parsed != null) return java.text.SimpleDateFormat("yyyy-MM-dd", Locale.US).format(parsed)
                }
                return ""
            }
            val inventoryByDay = reports.mapNotNull { report ->
                val snapshot = SharedInventoryManager.inventoryFromReport(report) ?: return@mapNotNull null
                val day = dayKey(report.date)
                if (day.isBlank()) null else Triple(day, report, snapshot)
            }.groupBy { it.first }.mapValues { (_, entries) ->
                entries.maxByOrNull { report ->
                    val stamp = reportTimestampForInventory(report.second)
                    stamp
                }!!
            }
            val today = java.text.SimpleDateFormat("yyyy-MM-dd", Locale.US).format(java.util.Date())
            val yesterdayCalendar = java.util.Calendar.getInstance().apply {
                add(java.util.Calendar.DAY_OF_YEAR, -1)
            }
            val yesterday = java.text.SimpleDateFormat("yyyy-MM-dd", Locale.US).format(yesterdayCalendar.time)

            fun inventoryLabel(title: String, day: String, todayLabel: Boolean) {
                val snapshot = inventoryByDay[day]?.third
                val bg = if (todayLabel) 0xFFDDF4E5.toInt() else SENE_TINT
                val fg = if (todayLabel) 0xFF176344.toInt() else GREEN_DARK
                val card = LinearLayout(this).apply {
                    orientation = LinearLayout.VERTICAL
                    setPadding(14, 11, 14, 11)
                    background = android.graphics.drawable.GradientDrawable().apply {
                        setColor(bg)
                        cornerRadius = 16f
                    }
                }
                card.addView(TextView(this).apply {
                    text = title
                    textSize = 10f
                    typeface = android.graphics.Typeface.DEFAULT_BOLD
                    setTextColor(fg)
                })
                val total = snapshot?.items?.sumOf { it.stock.coerceAtLeast(0).toLong() }
                card.addView(TextView(this).apply {
                    text = when {
                        total == null && todayLabel -> "No hay registro de inventario de hoy."
                        total == null -> "No hay registro de inventario de ayer."
                        todayLabel -> "Tienes $total productos el día de hoy en total. Puedes consultar cuáles son en la sección Inventario."
                        else -> "Ayer tenías $total productos en total."
                    }
                    textSize = 13f
                    typeface = android.graphics.Typeface.DEFAULT_BOLD
                    setTextColor(SENE_TEXT)
                    setPadding(0, 5, 0, 0)
                })
                content.addView(card, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = 8 })
            }
            inventoryLabel("INVENTARIO DE HOY", today, true)
            inventoryLabel("INVENTARIO DE AYER", yesterday, false)

            // Un solo resumen por fecha. Los paquetes de transporte no son reportes para el patrón.
            val businessReports = reports.filterNot { report ->
                val type = report.type.uppercase(Locale.ROOT)
                type.contains("SYNC") || type == "[AT_SYNC]" || type == "[IN_SYNC]" || type == "[SYNC]"
            }
            val dailyReports = businessReports.groupBy { dayKey(it.date) }
                .filterKeys { it.isNotBlank() }
                .toSortedMap(compareByDescending<String> { it })
            dailyReports.values.forEach { dayReports ->
                val ordered = dayReports.sortedBy { reportTimestampForInventory(it) }
                ReportPresentation.addCard(this, content, ordered)
            }
        }
        AlertDialog.Builder(this).setTitle("REPORTES DEL TRABAJADOR")
            .setView(ScrollView(this).apply { addView(content) })
            .setPositiveButton("CERRAR", null).show()
    }

    private fun reportTimestampForInventory(report: SeneReport): Long {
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

    private fun payroll(p:OwnerPayrollStore.Profile){
        try{
            // La nómina que se debe: la pendiente más vieja, no la semana
            // en curso (decisión del dueño 2026-12-06). Si la semana
            // pasada quedó pendiente, es esa la que se paga aunque ya
            // estemos en la semana nueva; la semana nueva no la borra
            // ni la pone en ceros. Solo si no hay ninguna pendiente se
            // arma la de la semana en curso. El pago ya no está atado
            // al día de pago: se puede confirmar cualquier día, solo
            // cuando el patrón realmente entrega el dinero.
            // Forma de pagar (decisión del dueño 2026-12-06 01:42 CST):
            // solo dice "Revisa que SENE VENTAS coincida" y dos
            // opciones: REVISAR y PAGAR. Sin escribir cantidades.
            // A2/A3: primero se reconstruyen las semanas cerradas
            // pendientes (hasta 8 atrás, igual que VENTAS); luego la
            // más vieja se RECALCULA con los datos de su semana antes
            // de mostrarla o pagarla: nunca se paga el neto guardado
            // tal cual (un registro creado a mitad de semana pagaría
            // un neto parcial).
            OwnerPayrollStore.reconstructClosedPendingPayrolls(this,p.id)
            val stored=OwnerPayrollStore.oldestPendingPayroll(this,p.id)
            val pay=if(stored!=null) OwnerPayrollStore.createOrGetPayrollForPeriod(this,p.id,stored.period)
                else OwnerPayrollStore.createOrGetPayroll(this,p.id)
            // M4 (auditoría 2026-12-07): la semana en curso todavía no
            // cerró: pagarla ahora la dejaría PAGADA para siempre con un
            // neto parcial y los días que falten ya no se pagarían. El
            // botón PAGAR solo sale cuando la semana ya cerró (su día de
            // pago ya pasó); VENTAS hace lo mismo (su botón solo sale
            // con semana cerrada pendiente). El día de pago mismo aún
            // no está cerrado: el periodo se compara con hoy.
            val hoy=java.text.SimpleDateFormat("yyyy-MM-dd",Locale.US).format(java.util.Date())
            val cerrada=OwnerPayrollStore.payrollPayableOn(pay.period,hoy)
            val avisoAbierta=if(cerrada)"" else "\n\nEsta semana todavía no termina (cierra el ${pay.period}). El botón PAGAR sale cuando la semana ya cerró: si se pagara ahora, los días que falten ya no se pagarían."
            val message="PERÍODO: ${pay.period}\nTRABAJADOR: ${p.name}\nTOTAL NETO: ${OwnerPayrollStore.money(pay.netCents)}\nESTADO: ${pay.status}\n\nRevisa que SENE VENTAS coincida."+avisoAbierta
            if(pay.status=="PAGADA"){AlertDialog.Builder(this).setTitle("NÓMINA PAGADA").setMessage(message+"\nFecha/hora: ${pay.paidAt}\nCantidad entregada: ${OwnerPayrollStore.money(pay.deliveredCents)}").setPositiveButton("CERRAR",null).show();return}
            val dialog=AlertDialog.Builder(this).setTitle("NÓMINA PENDIENTE").setMessage(message)
                .setPositiveButton("REVISAR"){_,_->reviewPayroll(p,pay)}
            if(cerrada)dialog.setNeutralButton("PAGAR"){_,_->payPayroll(p,pay)}
            dialog.show()
        }catch(e:Exception){AlertDialog.Builder(this).setTitle("NÓMINA").setMessage(e.message?: "No se pudo generar la nómina").setPositiveButton("ACEPTAR",null).show()}
    }
    private fun reviewPayroll(p:OwnerPayrollStore.Profile,pay:OwnerPayrollStore.Payroll){
        val message="TRABAJADOR: ${p.name}\nPERÍODO: ${pay.period}\nSUELDO BASE (PROPORCIONAL DESDE EL INICIO EFECTIVO): ${OwnerPayrollStore.money(pay.grossCents)}\nLos días anteriores al registro o al primer inicio de turno no generan sueldo ni faltas. Solo cuentan los días laborales configurados desde el inicio efectivo.\nFALTAS, RETARDOS Y SALIDAS ANTICIPADAS: ya van en el sueldo por tiempo trabajado, sin descuento extra\nPRÉSTAMOS: ${OwnerPayrollStore.money(pay.loanCents)}\nCONSUMOS: ${OwnerPayrollStore.money(pay.consumptionCents)}\nTOTAL NETO: ${OwnerPayrollStore.money(pay.netCents)}\nESTADO: ${pay.status}\n\nCompara con SENE VENTAS > SOY PATRÓN > NÓMINA: trabajador, período, sueldo base, faltas, préstamos, consumos y TOTAL NETO."
        // M4 (auditoría 2026-12-07): sin PAGAR mientras la semana siga
        // abierta (ver payroll()): pagarla ahora la congelaría con un
        // neto parcial.
        val hoy=java.text.SimpleDateFormat("yyyy-MM-dd",Locale.US).format(java.util.Date())
        val cerrada=OwnerPayrollStore.payrollPayableOn(pay.period,hoy)
        val dialog=AlertDialog.Builder(this).setTitle("REVISAR NÓMINA").setMessage(message+if(cerrada)"" else "\n\nEsta semana todavía no termina (cierra el ${pay.period}): el botón PAGAR sale cuando la semana ya cerró.")
        if(cerrada)dialog.setPositiveButton("PAGAR"){_,_->payPayroll(p,pay)}
        dialog.setNegativeButton("CERRAR",null).show()
    }
    private fun payPayroll(p:OwnerPayrollStore.Profile,pay:OwnerPayrollStore.Payroll){
        // 2026-12-27: semana ya pagada (aquí o en VENTAS por NP) no
        // se vuelve a pagar.
        if(pay.status=="PAGADA"){Toast.makeText(this,"Esta nómina ya está pagada.",Toast.LENGTH_LONG).show();return}
        // A3: se recalcula antes de mostrar el diálogo, con los datos
        // de esa semana (lo que se vio en REVISAR puede haber cambiado).
        val fresh=try{OwnerPayrollStore.createOrGetPayrollForPeriod(this,p.id,pay.period)}catch(_:Exception){pay}
        // M4 (auditoría 2026-12-07): no se marca PAGADA una semana que
        // aún no cerró, aunque se llegue aquí por otro camino: el
        // periodo queda congelado con el neto parcial y los días que
        // falten ya no se pagarían.
        val hoy=java.text.SimpleDateFormat("yyyy-MM-dd",Locale.US).format(java.util.Date())
        if(!OwnerPayrollStore.payrollPayableOn(fresh.period,hoy)){AlertDialog.Builder(this).setTitle("NO SE PUEDE PAGAR TODAVÍA").setMessage("Esta semana todavía no termina (cierra el ${fresh.period}). Si la pagas ahora, los días que falten ya no se pagarían. Espera a que cierre la semana e inténtalo de nuevo.").setPositiveButton("ENTENDIDO",null).show();return}
        AlertDialog.Builder(this).setTitle("PAGAR NÓMINA")
            .setMessage("¿Confirmas el pago de ${OwnerPayrollStore.money(fresh.netCents)} a ${p.name}?\n\nPERÍODO: ${fresh.period}\n\nLa nómina quedará marcada PAGADA con la fecha, hora y cantidad entregada.")
            .setPositiveButton("CONFIRMAR"){_,_->
                // A3: se recalcula otra vez en el momento de pagar.
                val toPay=try{OwnerPayrollStore.createOrGetPayrollForPeriod(this,p.id,pay.period)}catch(e:Exception){
                    Toast.makeText(this,"No se pudo recalcular la nómina: "+(e.message?:"error"),Toast.LENGTH_LONG).show();return@setPositiveButton}
                // M22: no se paga mientras haya una autorización de
                // esta semana que SeneAdmin todavía no le entregó a
                // VENTAS: se le descontaría al trabajador un préstamo
                // que nunca recibió.
                if(OwnerPayrollStore.hasUnconfirmedApprovedDecisions(this,p.id,toPay.period)){
                    AlertDialog.Builder(this).setTitle("NO SE PUEDE PAGAR TODAVÍA")
                        .setMessage("Hay una autorización (préstamo o consumo) de esta semana que SENE VENTAS todavía no recibió. Si pagas ahora, se le descontaría al trabajador un dinero que nunca recibió. Espera a que llegue el aviso a SENE VENTAS e inténtalo de nuevo.")
                        .setPositiveButton("ENTENDIDO",null).show();return@setPositiveButton}
                if(toPay.status=="PAGADA"){Toast.makeText(this,"Esta nómina ya está pagada. No se pagó otra vez.",Toast.LENGTH_LONG).show();render();return@setPositiveButton}
                if(LicenseGate.isReadOnly(this)){Toast.makeText(this,LicenseGate.READ_ONLY_MESSAGE,Toast.LENGTH_LONG).show();return@setPositiveButton}
                if(!OwnerPayrollStore.markPaid(this,toPay.id,toPay.netCents)){Toast.makeText(this,"No se pudo marcar como pagada",Toast.LENGTH_LONG).show();return@setPositiveButton}
                // M14: se avisa el pago a SENE VENTAS para que limpie
                // su pendiente de esa semana. Si no se puede encolar
                // ahora, queda en la bandeja y sale en el próximo ciclo.
                val queuedNp=SeneSyncReceiver.queuePayrollPayment(this,p.id,toPay.period,toPay.netCents)
                Thread { try { SeneSyncReceiver.flushAdminOutbox(this, force=true) } catch (_: Exception) { } }.start()
                Toast.makeText(this,if(queuedNp)"Nómina marcada PAGADA" else "Nómina marcada PAGADA. El aviso a SENE VENTAS se enviará en cuanto haya conexión.",Toast.LENGTH_LONG).show();render()}
            .setNegativeButton("CANCELAR",null).show()
    }
    /**
     * B12: SOLO para el campo "Sueldo semanal" del formulario de
     * NUEVO PERFIL. El pago de nómina NUNCA usa cantidades
     * tecleadas: se paga el neto calculado directo (REVISAR y PAGAR).
     * No usar esta función para ningún pago ni descuento.
     */
    private fun parseSalaryFieldCents(raw:String):Long? {
        var value=raw.trim().replace("$","")
        if(value.isBlank())return null
        val comma=value.lastIndexOf(',')
        val dot=value.lastIndexOf('.')
        value=when {
            comma>=0 && dot>=0 && comma>dot -> value.replace(".","").replace(',','.')
            comma>=0 && dot>=0 -> value.replace(",","")
            comma>=0 -> if(value.length-comma-1 in 1..2)value.replace(',','.') else return null
            dot>=0 -> if(value.length-dot-1>2)return null else value
            else -> value
        }
        return value.toDoubleOrNull()?.takeIf{it>=0}?.let{Math.round(it*100.0)}
    }
}
