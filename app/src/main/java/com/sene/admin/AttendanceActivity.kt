package com.sene.admin

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.graphics.Typeface
import android.os.Bundle
import android.text.InputType
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Locale

/**
 * Pantalla de asistencias (módulo ordenado por el dueño 2026-11-30).
 *
 * Una sola Activity con modos internos; UI programática como
 * MainActivity/PayrollActivity (sin XML de layouts), paleta verde existente.
 *
 * Modos:
 * - PIN: campo de PIN (4-8 dígitos). PIN del patrón -> panel; PIN de
 *   trabajador -> registro de entrada/salida de ese trabajador; otro PIN ->
 *   "PIN incorrecto" (sin decir de quién era).
 * - PANEL (patrón, modo por defecto al abrir desde el tablero): totales del
 *   día, filtros y lista de trabajadores con su estado de ese día.
 * - DETAIL: historial del mes + resumen mensual de un trabajador
 *   (referencia del dueño: encabezado con puesto y sueldo, selector de
 *   mes, tabla por día con dos turnos y total del día, leyenda de estados
 *   e impacto en nómina).
 *   El trabajador con su PIN solo ve SU historial ([AttendanceCore.canView]).
 * - REGISTER: estado actual del trabajador y botón ENTRADA o SALIDA según
 *   tenga turno abierto (hora real System.currentTimeMillis(), nunca a mano).
 * - CONFIG: perfil del trabajador: sueldo, días laborales, día de pago,
 *   horario y PIN (solo patrón).
 * - EXCEPTION: permiso/vacaciones (solo patrón).
 * - CORRECT: corregir un turno (solo patrón; motivo obligatorio).
 * - CORRECTIONS: historial de correcciones.
 * - REPORT: un día por tarjeta (AttendanceStore.buildReport) +
 *   Compartir con el texto de AttendanceStore.buildReportText.
 *
 * Todo con datos reales de la tienda; "Sin datos" cuando no hay; nunca se
 * inventan horas ni estados. Un turno abierto muestra "EN CURSO".
 */
class AttendanceActivity : Activity() {

    private enum class Mode { PIN, PANEL, DETAIL, REGISTER, CONFIG, EXCEPTION, CORRECT, CORRECTIONS, REPORT }

    private lateinit var root: LinearLayout
    private var mode = Mode.PANEL
    private var isPatron = true
    private var workerId: String? = null // trabajador autenticado con su PIN (null si es patrón)
    private var panelDate = AttendanceStore.today()
    private var filterWorkerId: String? = null // null = aún no elige; "" = todos
    private var filterStatus = "Todos"
    private var detailWorkerId = ""
    private var detailMonth = "" // mes del detalle, "yyyy-MM"
    private var correctShiftId = ""
    private var correctDate = ""
    private var exceptionType = AttendanceCore.EXCEPTION_PERMISO // tipo de la pantalla de permiso/vacaciones
    private var reportText = ""
    private var reportData: List<AttendanceStore.ReportWorker> = emptyList()
    private var reportStart = ""
    private var reportEnd = ""
    private var reportWorkerId = ""

    private fun dp(value: Int) = (value * resources.displayMetrics.density + 0.5f).toInt()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        try {
            val extraWorker = intent.getStringExtra("employee_id").orEmpty()
            if (extraWorker.isNotBlank() && OwnerPayrollStore.profile(this, extraWorker) != null) {
                detailWorkerId = extraWorker
                // Editar datos directo (2026-12-05): desde Trabajadores se
                // abre MODIFICAR PERFIL sin pasar por el detalle.
                mode = if (intent.getBooleanExtra("open_config", false)) Mode.CONFIG else Mode.DETAIL
            }
        } catch (_: Exception) {
            // Sin detalle: se abre el modo por defecto.
        }
        render()
    }

    // ---- Datos ----

    private fun profiles() =
        OwnerPayrollStore.profiles(this).sortedBy { it.name.lowercase(Locale.ROOT) }

    private fun profileName(id: String): String =
        // B17: un perfil sin nombre no muestra el id crudo en la
        // cabecera (un id corto se veía como nombre).
        OwnerPayrollStore.profile(this, id)?.name?.trim()?.takeIf { it.isNotEmpty() } ?: "Sin datos"

    /** Días laborales del perfil como nombres de día del núcleo (lunes..domingo, sin acentos).
     * Igual que AttendanceStore.parseWorkDays: sin días configurados el conjunto
     * queda vacío y el día se muestra como Descanso (nunca como Falta). */
    private fun workDaysSet(profile: OwnerPayrollStore.Profile): Set<String> {
        return profile.workDays.split(Regex("[,;|]"))
            .map { it.trim().lowercase(Locale("es", "MX")) }
            .map { it.replace("é", "e").replace("á", "a").replace("í", "i").replace("ó", "o").replace("ú", "u") }
            .filter { it.isNotBlank() }.toSet()
    }

    private fun isScheduled(profile: OwnerPayrollStore.Profile, date: String): Boolean =
        AttendanceCore.dayOfWeekName(date) in workDaysSet(profile)

    private fun dayStatus(profile: OwnerPayrollStore.Profile, day: AttendanceCore.DayRecord?): String {
        // La jornada esperada es la del horario configurado, igual que
        // en el reporte: con solo profile.hours el panel y el reporte
        // discrepaban en INCOMPLETO (auditoría 2026-12-07 L-4).
        val sched = try { AttendanceStore.schedule(this, profile.id) } catch (_: Exception) { null }
        val expected = AttendanceStore.expectedMillisPerDay(sched, profile.hours)
        return AttendanceCore.dayStatus(day, panelDate, AttendanceStore.today(), isScheduled(profile, panelDate), expected,
            AttendanceStore.effectiveStartDate(this, profile.id, profile))
    }

    private fun prevDay(date: String): String {
        return try {
            val parsed = SimpleDateFormat("yyyy-MM-dd", Locale.US).parse(date) ?: return date
            val cal = Calendar.getInstance().apply { time = parsed; add(Calendar.DAY_OF_YEAR, -1) }
            SimpleDateFormat("yyyy-MM-dd", Locale.US).format(cal.time)
        } catch (_: Exception) { date }
    }

    private fun addDays(date: String, days: Int): String {
        return try {
            val parsed = SimpleDateFormat("yyyy-MM-dd", Locale.US).parse(date) ?: return date
            val cal = Calendar.getInstance().apply { time = parsed; add(Calendar.DAY_OF_YEAR, days) }
            SimpleDateFormat("yyyy-MM-dd", Locale.US).format(cal.time)
        } catch (_: Exception) { date }
    }

    private fun prettyDate(date: String): String {
        return try {
            val parsed = SimpleDateFormat("yyyy-MM-dd", Locale.US).parse(date) ?: return date
            val dayName = AttendanceCore.dayOfWeekName(date)
            val pretty = SimpleDateFormat("d 'de' MMMM 'de' yyyy", Locale("es", "MX")).format(parsed)
            "$dayName, $pretty"
        } catch (_: Exception) { date }
    }

    /** Centavos a pesos con 2 decimales para el campo de sueldo (250000 -> "2500.00"). */
    private fun moneyPlain(cents: Long): String =
        "${cents / 100}.${"%02d".format(cents % 100)}"

    /** Nombre de día de la semana válido (domingo..sábado). */
    private fun validDayName(name: String): Boolean = when (name.trim().lowercase(Locale("es", "MX"))) {
        "domingo", "lunes", "martes", "miércoles", "miercoles", "jueves", "viernes", "sábado", "sabado" -> true
        else -> false
    }

    /** Días laborales válidos: vacíos (sin días) o solo días de la semana separados por coma. */
    private fun validWorkDays(raw: String): Boolean {
        if (raw.isBlank()) return true
        return raw.split(Regex("[,;|]")).all { part ->
            part.isBlank() || validDayName(OwnerPayrollStore.normalizeDayName(part))
        }
    }

    /** Fecha de inicio válida: aaaa-mm-dd con fecha real (2026-12-01). */
    private fun validStartDate(raw: String): Boolean {
        if (!Regex("^\\d{4}-\\d{2}-\\d{2}$").matches(raw.trim())) return false
        return try {
            SimpleDateFormat("yyyy-MM-dd", Locale.US).apply { isLenient = false }.parse(raw.trim()) != null
        } catch (_: Exception) { false }
    }

    private fun hoursText(millis: Long): String {
        val totalMin = millis / 60000L
        return "${totalMin / 60} h ${totalMin % 60} min"
    }

    private fun fmtHourMin(ts: Long): String =
        if (ts <= 0L) "" else AttendanceCore.hourMinute(ts)

    // ---- Render general ----

    private fun render() {
        try {
            renderInner()
        } catch (e: Exception) {
            renderError(e)
        }
    }

    private fun renderInner() {
        root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(18), dp(18), dp(28))
            setBackgroundColor(SENE_BG)
        }
        hero()
        when (mode) {
            Mode.PIN -> renderPin()
            Mode.PANEL -> renderPanel()
            Mode.DETAIL -> renderDetail()
            Mode.REGISTER -> renderRegister()
            Mode.CONFIG -> renderConfig()
            Mode.EXCEPTION -> renderException()
            Mode.CORRECT -> renderCorrect()
            Mode.CORRECTIONS -> renderCorrections()
            Mode.REPORT -> renderReport()
        }
        setContentView(ScrollView(this).apply {
            isFillViewport = true; clipToPadding = false; addView(root)
        })
    }

    /** Pantalla de error: Asistencias nunca debe cerrar la app en silencio.
     * Si algo falla al dibujar, se muestra el error en texto para poder
     * reportarlo, con un botón para volver. No se llama a hero() aquí a
     * propósito: si el fallo estuvo en el encabezado, no se puede reutilizar. */
    private fun renderError(e: Exception) {
        try {
            root = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(18), dp(18), dp(18), dp(28))
                setBackgroundColor(SENE_BG)
            }
            root.addView(TextView(this).apply {
                text = "SENE / ADMIN"; textSize = 11f; letterSpacing = .14f
                typeface = Typeface.DEFAULT_BOLD; setTextColor(SENE_MUTED)
            })
            root.addView(TextView(this).apply {
                text = "ASISTENCIAS"; textSize = 25f
                typeface = Typeface.create("sans-serif", Typeface.BOLD)
                setTextColor(GREEN_DARK); setPadding(0, dp(7), 0, dp(5))
            })
            val card = card()
            cardTitle(card, "No se pudo abrir Asistencias")
            cardLine(card, "Error: " + (e.message ?: e.javaClass.simpleName))
            cardLine(card, "Toma una captura de esta pantalla y mándasela al patrón.")
            button("VOLVER") { finish() }
            setContentView(ScrollView(this).apply {
                isFillViewport = true; clipToPadding = false; addView(root)
            })
        } catch (_: Exception) {
            finish()
        }
    }

    private fun hero(): LinearLayout {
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
            typeface = Typeface.DEFAULT_BOLD; setTextColor(0xFFEAF6EF.toInt())
        })
        hero.addView(TextView(this).apply {
            text = "ASISTENCIAS"; textSize = 25f
            typeface = Typeface.create("sans-serif", Typeface.BOLD)
            setTextColor(-1); setPadding(0, dp(7), 0, dp(5))
        })
        hero.addView(TextView(this).apply {
            text = when (mode) {
                Mode.PIN -> "Introduce tu PIN para registrar entrada o salida."
                Mode.PANEL -> "Panel del patrón: quién entró, quién falta y turnos sin cerrar."
                Mode.DETAIL -> "Historial mensual y resumen del trabajador."
                Mode.REGISTER -> "Registra tu entrada o salida con la hora actual."
                Mode.CONFIG -> "Perfil del trabajador."
                Mode.EXCEPTION -> if (exceptionType == AttendanceCore.EXCEPTION_VACACIONES) "Vacaciones por ley." else "Permiso."
                Mode.CORRECT -> "Corregir un turno registrado."
                Mode.CORRECTIONS -> "Historial de correcciones."
                Mode.REPORT -> "Reporte de asistencias."
            }
            textSize = 12f; setTextColor(0xFFEAF6EF.toInt())
        })
        root.addView(hero, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(17) })
        return hero
    }

    private fun sectionTitle(text: String) {
        root.addView(TextView(this).apply {
            this.text = text; textSize = 12f; letterSpacing = .1f
            typeface = Typeface.DEFAULT_BOLD; setTextColor(SENE_MUTED)
            setPadding(dp(2), 0, 0, dp(10))
        })
    }

    private fun card(): LinearLayout {
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(14), dp(16), dp(14))
            background = android.graphics.drawable.GradientDrawable().apply {
                setColor(-1); cornerRadius = dp(18).toFloat()
                setStroke(dp(1), SENE_BORDER)
            }
            elevation = dp(2).toFloat()
        }
        root.addView(card, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(10) })
        return card
    }

    private fun cardTitle(card: LinearLayout, text: String, size: Float = 15f) {
        card.addView(TextView(this).apply {
            this.text = text; textSize = size
            typeface = Typeface.DEFAULT_BOLD; setTextColor(GREEN_DARK)
        })
    }

    private fun cardLine(card: LinearLayout, text: String, bold: Boolean = false) {
        card.addView(TextView(this).apply {
            this.text = text; textSize = 13f
            if (bold) typeface = Typeface.DEFAULT_BOLD
            setTextColor(SENE_TEXT); setPadding(0, dp(4), 0, 0)
        })
    }

    private fun button(text: String, primary: Boolean = false, action: () -> Unit): Button {
        val btn = Button(this).apply {
            this.text = text
            setTextColor(if (primary) -1 else GREEN_DARK)
            background = android.graphics.drawable.GradientDrawable().apply {
                setColor(if (primary) GREEN_DARK else -1)
                cornerRadius = dp(14).toFloat()
                setStroke(dp(1), if (primary) GREEN_DARK else SENE_BORDER)
            }
            setOnClickListener { action() }
        }
        root.addView(btn, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(8) })
        return btn
    }

    private fun smallButton(card: LinearLayout, text: String, action: () -> Unit) {
        card.addView(Button(this).apply {
            this.text = text; setTextColor(GREEN_DARK)
            background = android.graphics.drawable.GradientDrawable().apply {
                setColor(-1); cornerRadius = dp(12).toFloat()
                setStroke(dp(1), SENE_BORDER)
            }
            setOnClickListener { action() }
        }, LinearLayout.LayoutParams(-2, -2).apply { topMargin = dp(8) })
    }

    private fun field(hint: String, inputType: Int, initial: String = ""): EditText {
        val edit = EditText(this).apply {
            this.hint = hint; setText(initial); setSingleLine(true)
            this.inputType = inputType
        }
        root.addView(edit, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(8) })
        return edit
    }

    // Etiqueta visible sobre el campo (2026-12-05): el hint no se ve cuando
    // el campo ya trae valor, y no se sabía qué era cada espacio. La
    // etiqueta siempre se ve; el hint queda como respaldo.
    private fun fieldLabel(text: String) {
        root.addView(TextView(this).apply {
            this.text = text; textSize = 12f
            typeface = Typeface.DEFAULT_BOLD; setTextColor(SENE_MUTED)
            setPadding(dp(2), dp(6), 0, dp(2))
        })
    }

    private fun labeledField(label: String, hint: String, inputType: Int, initial: String = ""): EditText {
        fieldLabel(label)
        return field(hint, inputType, initial)
    }

    private fun emptyCard(text: String, detail: String = "") {
        val card = card()
        cardTitle(card, text)
        if (detail.isNotBlank()) cardLine(card, detail)
    }

    private fun toast(msg: String) = Toast.makeText(this, msg, Toast.LENGTH_LONG).show()

    private fun backButton(label: String = "VOLVER", toPanel: Boolean = true) {
        button(label) {
            mode = if (toPanel && isPatron) Mode.PANEL else Mode.PIN
            if (!isPatron) mode = Mode.REGISTER
            render()
        }
    }

    // ---- Modo PIN ----

    private fun renderPin() {
        sectionTitle("REGISTRAR ENTRADA / SALIDA")
        val pinField = field(
            "PIN (4 a 8 dígitos)",
            InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_VARIATION_PASSWORD
        )
        button("VALIDAR PIN", primary = true) {
            val pin = pinField.text.toString().trim()
            if (pin.length !in 4..8 || pin.any { !it.isDigit() }) {
                toast("El PIN tiene de 4 a 8 dígitos.")
                return@button
            }
            if (AccessPinStore.matches(this, pin)) {
                isPatron = true; workerId = null
                mode = Mode.PANEL; panelDate = AttendanceStore.today()
                render()
                return@button
            }
            val worker = try { AttendanceStore.verifyWorkerPin(this, pin) } catch (_: Exception) { null }
            if (!worker.isNullOrBlank()) {
                // Trabajador desactivado por el patrón (decisión del dueño
                // 2026-12-02): el PIN es correcto pero no puede iniciar
                // turno hasta que lo reactiven. La verificación del PIN
                // no cambia: solo se revisa el estado después de validar.
                val workerProfile = try { OwnerPayrollStore.profile(this, worker) } catch (_: Exception) { null }
                if (workerProfile != null && !workerProfile.active) {
                    toast("Este trabajador está desactivado. Pídele al patrón que lo reactive.")
                    return@button
                }
                isPatron = false; workerId = worker
                mode = Mode.REGISTER
                render()
                return@button
            }
            toast("PIN incorrecto")
        }
        button("VOLVER AL PANEL") {
            if (isPatron) { mode = Mode.PANEL; render() } else finish()
        }
    }

    // ---- Panel del patrón ----

    private fun renderPanel() {
        sectionTitle("DÍA")
        val navRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        fun navButton(label: String, action: () -> Unit) {
            navRow.addView(Button(this).apply {
                text = label; setTextColor(GREEN_DARK)
                background = android.graphics.drawable.GradientDrawable().apply {
                    setColor(-1); cornerRadius = dp(12).toFloat()
                    setStroke(dp(1), SENE_BORDER)
                }
                setOnClickListener { action() }
            }, LinearLayout.LayoutParams(0, -2, 1f).apply { leftMargin = dp(4); rightMargin = dp(4) })
        }
        navButton("‹") { panelDate = prevDay(panelDate); render() }
        navButton("HOY") { panelDate = AttendanceStore.today(); render() }
        navButton("›") { panelDate = AttendanceCore.nextDay(panelDate).ifBlank { panelDate }; render() }
        root.addView(navRow, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(8) })
        root.addView(TextView(this).apply {
            text = prettyDate(panelDate); textSize = 15f
            typeface = Typeface.DEFAULT_BOLD; setTextColor(GREEN_DARK)
            gravity = android.view.Gravity.CENTER
            setPadding(0, dp(2), 0, dp(10))
        })

        val all = profiles()
        if (all.isEmpty()) {
            emptyCard("Sin datos", "Aún no hay trabajadores registrados.")
        } else {
            val daysByWorker = LinkedHashMap<String, AttendanceCore.DayRecord?>()
            val workDaysByWorker = LinkedHashMap<String, Set<String>>()
            for (p in all) {
                daysByWorker[p.id] = try { AttendanceStore.loadDay(this, p.id, panelDate) } catch (_: Exception) { null }
                workDaysByWorker[p.id] = workDaysSet(p)
            }
            val totalsCard = card()
            cardTitle(totalsCard, "TOTALES DEL DÍA")
            try {
                val totals = try {
                    AttendanceStore.panelTotals(this, panelDate)
                } catch (_: Exception) {
                    // Respaldo sin la evidencia del primer día guardado:
                    // solo la fecha de creación y el primer turno del perfil.
                    val createdByWorker = all.associate {
                        it.id to AttendanceCore.effectiveStartDate(it.createdAt, it.firstShiftAt)
                    }
                    AttendanceCore.panelTotals(daysByWorker, panelDate, AttendanceStore.today(), workDaysByWorker, createdByWorker)
                }
                cardLine(totalsCard, "Trabajadores: ${totals.totalWorkers} · Entraron: ${totals.entered} · No entraron: ${totals.notEntered}")
                cardLine(totalsCard, "Retardos: ${totals.late} · En curso: ${totals.inProgress} · Salieron: ${totals.exited}")
                cardLine(totalsCard, "Faltas: ${totals.absences} · Turnos sin cerrar: ${totals.unclosedShifts} · Inconsistencias: ${totals.inconsistencies}")
            } catch (_: Exception) {
                cardLine(totalsCard, "Sin datos")
                cardLine(totalsCard, "No se pudieron calcular los totales de hoy.")
            }

            sectionTitle("FILTROS")
            // Cambio 1 (2026-12-01): el filtro ya no muestra a todos por
            // defecto; pide elegir un trabajador.
            val filterLabel = when (val id = filterWorkerId) {
                null -> "Elige un trabajador"
                "" -> "Trabajador: Todos"
                else -> "Trabajador: ${profileName(id)}"
            }
            button(filterLabel) {
                val names = listOf("Todos") + all.map { it.name }
                val ids = listOf("") + all.map { it.id }
                val checked = filterWorkerId?.let { ids.indexOf(it) } ?: -1
                AlertDialog.Builder(this)
                    .setTitle("Filtrar por trabajador")
                    .setSingleChoiceItems(names.toTypedArray(), checked) { dialog, which ->
                        filterWorkerId = ids[which]; dialog.dismiss(); render()
                    }
                    .setNegativeButton("CANCELAR", null).show()
            }
            // Cambio 2 (2026-12-01): con un trabajador elegido, el botón
            // de estado muestra SU estado de ese día (EN CURSO o FALTÓ) y
            // abre su detalle; sin trabajador elegido sigue siendo el
            // filtro de estado de siempre.
            val chosenWorker = filterWorkerId?.takeIf { it.isNotBlank() }?.let { id -> all.firstOrNull { it.id == id } }
            if (chosenWorker != null) {
                val status = workerStatusLabel(chosenWorker, daysByWorker[chosenWorker.id])
                button("Estado: $status") { detailWorkerId = chosenWorker.id; mode = Mode.DETAIL; render() }
            } else {
                val statusOptions = arrayOf("Todos", "En curso", "Retardo", "Falta", "Sin registro", "Salido")
                button("Estado: $filterStatus") {
                    val checked = statusOptions.indexOf(filterStatus).coerceAtLeast(0)
                    AlertDialog.Builder(this)
                        .setTitle("Filtrar por estado")
                        .setSingleChoiceItems(statusOptions, checked) { dialog, which ->
                            filterStatus = statusOptions[which]; dialog.dismiss(); render()
                        }
                        .setNegativeButton("CANCELAR", null).show()
                }
            }

            sectionTitle("TRABAJADORES")
            // Cambio 1 (2026-12-01): sin trabajador elegido no se muestra
            // la lista; se pide elegir uno.
            if (filterWorkerId == null) {
                emptyCard("Elige un trabajador", "Toca el filtro de arriba y elige un trabajador para ver su estado.")
            }
            var shown = 0
            for (p in all) {
                val chosen = filterWorkerId ?: break
                if (chosen.isNotBlank() && p.id != chosen) continue
                val day = daysByWorker[p.id]
                val passes = try { passesStatusFilter(p, day) } catch (_: Exception) { true }
                if (!passes) continue
                shown++
                try {
                    // Las líneas se calculan ANTES de crear la tarjeta: si algo
                    // falla, no queda una tarjeta vacía en pantalla.
                    val line = dayLine(p, day)
                    val extra = dayDetailLine(day)
                    val card = card()
                    card.isClickable = true; card.isFocusable = true
                    card.setOnClickListener { detailWorkerId = p.id; mode = Mode.DETAIL; render() }
                    cardTitle(card, p.name)
                    cardLine(card, line, bold = true)
                    if (extra.isNotBlank()) cardLine(card, extra)
                    cardLine(card, "Toca para ver el detalle")
                } catch (_: Exception) {
                    val badCard = card()
                    cardTitle(badCard, "No se pudo cargar a ${p.name}")
                    cardLine(badCard, "Intenta de nuevo más tarde.")
                }
            }
            if (shown == 0 && filterWorkerId != null) emptyCard("Sin datos", "Ningún trabajador coincide con el filtro.")
        }

        // Cambio 3 (2026-12-01): el botón de registrar entrada/salida ya
        // no está en el panel del patrón. Las entradas y salidas se
        // registran solo con el PIN del trabajador o llegan por los
        // eventos de SENE VENTAS; el patrón no las registra a mano.
        // (El registro por PIN — Mode.PIN y Mode.REGISTER — sigue en el
        // código, pero ya no tiene entrada desde este panel.)
        // Cambio 4 (2026-12-01): el reporte es la semana completa que
        // corresponde, del trabajador seleccionado en el panel. Sin
        // trabajador elegido no se abre el reporte.
        button("REPORTE") {
            val chosen = filterWorkerId?.takeIf { it.isNotBlank() }
            if (chosen == null) {
                toast("Elige un trabajador para ver su reporte.")
            } else {
                startReport(chosen, panelDate)
            }
        }
    }

    private fun passesStatusFilter(profile: OwnerPayrollStore.Profile, day: AttendanceCore.DayRecord?): Boolean {
        val shifts = day?.shifts.orEmpty()
        return when (filterStatus) {
            "En curso" -> shifts.any { it.status == AttendanceCore.SHIFT_EN_CURSO }
            "Retardo" -> shifts.any { it.late }
            "Falta" -> dayStatus(profile, day) == AttendanceCore.DAY_FALTA
            "Sin registro" -> dayStatus(profile, day) == AttendanceCore.DAY_SIN_REGISTRO
            "Salido" -> shifts.any { it.outTs > 0L } && shifts.none { it.status == AttendanceCore.SHIFT_EN_CURSO }
            else -> true
        }
    }

    /** Estado del trabajador elegido para el botón de estado (cambio 2,
     * 2026-12-01): EN CURSO si tiene turno abierto, FALTÓ si es falta;
     * si no, la misma línea del día (Salió HH:mm, Permiso, Descanso...). */
    private fun workerStatusLabel(profile: OwnerPayrollStore.Profile, day: AttendanceCore.DayRecord?): String {
        if (dayStatus(profile, day) == AttendanceCore.DAY_FALTA) return "FALTÓ"
        if (day?.shifts?.any { it.status == AttendanceCore.SHIFT_EN_CURSO } == true) return "EN CURSO"
        return dayLine(profile, day)
    }

    /** Línea principal del trabajador para el día (nombre + estado). */
    private fun dayLine(profile: OwnerPayrollStore.Profile, day: AttendanceCore.DayRecord?): String {
        val status = dayStatus(profile, day)
        val shifts = day?.shifts.orEmpty()
        if (day != null && day.exception == AttendanceCore.EXCEPTION_PERMISO) return "Permiso" + motiveSuffix(day.exceptionMotive) + goceSuffix(day)
        if (day != null && day.exception == AttendanceCore.EXCEPTION_VACACIONES) return "Vacaciones" + motiveSuffix(day.exceptionMotive) + goceSuffix(day)
        if (status == AttendanceCore.DAY_DESCANSO) return "Descanso"
        if (shifts.isEmpty()) {
            return when (status) {
                AttendanceCore.DAY_FALTA -> "FALTA"
                AttendanceCore.DAY_SIN_REGISTRO -> "Sin registro"
                AttendanceCore.DAY_FUTURO -> "Sin registro"
                else -> "Sin registro"
            }
        }
        val open = shifts.firstOrNull { it.status == AttendanceCore.SHIFT_EN_CURSO }
        val firstIn = shifts.filter { it.inTs > 0L }.minByOrNull { it.inTs }
        val lastOut = shifts.filter { it.outTs > 0L }.maxByOrNull { it.outTs }
        val lateShift = shifts.firstOrNull { it.late }
        return when {
            open != null && firstIn != null ->
                "EN CURSO desde ${AttendanceCore.hourMinute(firstIn.inTs)}" +
                    if (lateShift != null) " · Retardo ${lateShift.lateMinutes} min" else ""
            lastOut != null && firstIn != null ->
                if (shifts.size > 1) "Salió ${AttendanceCore.hourMinute(lastOut.outTs)} · ${shifts.size} turnos"
                else "Salió ${AttendanceCore.hourMinute(lastOut.outTs)}"
            firstIn != null -> "Entró ${AttendanceCore.hourMinute(firstIn.inTs)}" +
                if (lateShift != null) " · Retardo ${lateShift.lateMinutes} min" else ""
            lastOut != null -> "Salió ${AttendanceCore.hourMinute(lastOut.outTs)} (sin entrada)"
            else -> "Sin registro"
        }
    }

    private fun dayDetailLine(day: AttendanceCore.DayRecord?): String {
        val shifts = day?.shifts.orEmpty()
        if (shifts.isEmpty()) return ""
        val parts = mutableListOf<String>()
        if (shifts.any { it.inconsistent }) parts.add("Inconsistencia por resolver")
        if (shifts.any { it.status == AttendanceCore.SHIFT_SALIDA_SIN_ENTRADA }) parts.add("Salida sin entrada")
        if (shifts.any { it.corrected }) parts.add("Corregido")
        return parts.joinToString(" · ")
    }

    // ---- Detalle del trabajador ----

    /** Estado corto de un turno para la tabla (leyenda de la referencia). */
    private fun shortStatus(status: String): String = when (status) {
        AttendanceCore.SHIFT_COMPLETADA -> "Completada"
        AttendanceCore.SHIFT_EN_CURSO -> "En curso"
        AttendanceCore.SHIFT_SALIDA_ANTICIPADA -> "Cierre anticipado"
        AttendanceCore.SHIFT_CERRADA_POR_PATRON -> "Completada"
        AttendanceCore.SHIFT_SALIDA_SIN_ENTRADA -> "Sin registro"
        else -> AttendanceCore.statusLabel(status)
    }

    /** "2026-11" -> "Noviembre 2026". */
    private fun monthLabel(month: String): String {
        return try {
            val parsed = SimpleDateFormat("yyyy-MM", Locale.US).parse(month) ?: return month
            SimpleDateFormat("MMMM yyyy", Locale("es", "MX")).format(parsed)
                .replaceFirstChar { it.uppercaseChar() }
        } catch (_: Exception) { month }
    }

    /** Mueve el mes "yyyy-MM" delta meses. */
    private fun shiftMonth(month: String, delta: Int): String {
        return try {
            val parsed = SimpleDateFormat("yyyy-MM", Locale.US).parse(month) ?: return month
            val cal = Calendar.getInstance().apply { time = parsed; add(Calendar.MONTH, delta) }
            SimpleDateFormat("yyyy-MM", Locale.US).format(cal.time)
        } catch (_: Exception) { month }
    }

    /** Primer y último día del mes "yyyy-MM". */
    private fun monthRange(month: String): Pair<String, String> {
        val start = "$month-01"
        return start to prevDay("${shiftMonth(month, 1)}-01")
    }

    /** Fecha de ingreso legible ("2026-11-30" -> "30/11/2026"). */
    private fun prettyIngreso(raw: String): String {
        val value = raw.trim()
        if (value.isBlank()) return "Sin datos"
        return try {
            val parsed = SimpleDateFormat("yyyy-MM-dd", Locale.US).parse(value.substring(0, 10))
                ?: return value
            SimpleDateFormat("dd/MM/yyyy", Locale.US).format(parsed)
        } catch (_: Exception) { value }
    }

    private fun renderDetail() {
        val targetId = detailWorkerId
        if (!AttendanceCore.canView(isPatron, workerId, targetId)) {
            toast("Solo puedes ver tu propio historial.")
            mode = if (isPatron) Mode.PANEL else Mode.REGISTER
            render()
            return
        }
        val profile = OwnerPayrollStore.profile(this, targetId)
        if (profile == null) {
            emptyCard("Sin datos", "El trabajador ya no existe.")
            backButton()
            return
        }
        if (detailMonth.isBlank()) detailMonth = AttendanceStore.today().substring(0, 7)
        val (monthStart, monthEnd) = monthRange(detailMonth)

        sectionTitle("TRABAJADOR")
        val headCard = card()
        cardTitle(headCard, profile.name)
        val empLabel = if (profile.id.length <= 6) "#${profile.id} · " else ""
        cardLine(headCard, empLabel + profile.puesto.ifBlank { "Sin puesto" }, bold = true)
        cardLine(headCard, "Sueldo: ${OwnerPayrollStore.money(profile.weeklySalaryCents)} semanal · ✓ Activa")
        cardLine(headCard, "Ingreso: ${prettyIngreso(profile.createdAt)} · Días: ${profile.workDays.ifBlank { "Sin datos" }} · Jornada: ${if (profile.hours > 0) "${profile.hours} h" else "Sin datos"}")
        val schedule = try { AttendanceStore.schedule(this, targetId) } catch (_: Exception) { null }
        cardLine(headCard, if (schedule != null)
            "Horario: ${schedule.entryHour} – ${schedule.exitHour}" +
                if (schedule.toleranceMin > 0) " · Tolerancia ${schedule.toleranceMin} min" else ""
        else "Horario: Sin horario configurado")

        // Selector de mes (referencia del dueño).
        sectionTitle("MES: ${monthLabel(detailMonth)}")
        val monthRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        fun monthNavButton(label: String, action: () -> Unit) {
            monthRow.addView(Button(this).apply {
                text = label; setTextColor(GREEN_DARK)
                background = android.graphics.drawable.GradientDrawable().apply {
                    setColor(-1); cornerRadius = dp(12).toFloat()
                    setStroke(dp(1), SENE_BORDER)
                }
                setOnClickListener { action() }
            }, LinearLayout.LayoutParams(0, -2, 1f).apply { leftMargin = dp(4); rightMargin = dp(4) })
        }
        monthNavButton("‹") { detailMonth = shiftMonth(detailMonth, -1); render() }
        monthNavButton("ESTE MES") { detailMonth = AttendanceStore.today().substring(0, 7); render() }
        monthNavButton("›") { detailMonth = shiftMonth(detailMonth, 1); render() }
        root.addView(monthRow, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(8) })

        button("VER HISTORIAL") { startReport(targetId) }
        button("NÓMINA") {
            startActivity(Intent(this, PayrollActivity::class.java).apply {
                putExtra("profile_id", targetId)
            })
        }

        // Resumen del mes (referencia del dueño).
        val summary = try { AttendanceStore.monthSummary(this, targetId, monthStart, monthEnd) } catch (_: Exception) { null }
        sectionTitle("RESUMEN DEL MES")
        val sumCard = card()
        if (summary == null) {
            cardLine(sumCard, "Sin datos")
        } else {
            cardLine(sumCard, "Días asistidos: ${summary.workedDays}")
            cardLine(sumCard, "Horas trabajadas: ${hoursText(summary.hoursMillis)}")
            cardLine(sumCard, "Horas adicionales: ${hoursText(summary.overtimeMillis)}")
            cardLine(sumCard, "Faltas: ${summary.absenceCount}")
            cardLine(sumCard, "Cierres anticipados: ${summary.earlyExitDays}")
            if (summary.lateCount > 0) cardLine(sumCard, "Retardos: ${summary.lateCount}")
            if (summary.permissionDays > 0 || summary.vacationDays > 0) {
                cardLine(sumCard, "Permisos: ${summary.permissionDays} · Vacaciones: ${summary.vacationDays}")
            }
        }

        // Tabla por día con dos turnos y total del día (referencia del dueño).
        sectionTitle("ASISTENCIAS · ${monthLabel(detailMonth).uppercase(Locale.ROOT)}")
        val days = try { AttendanceStore.loadDays(this, targetId) } catch (_: Exception) { emptyMap<String, AttendanceCore.DayRecord>() }
        var shown = 0
        var date = monthEnd
        while (date >= monthStart && date.isNotBlank()) {
            val day = days[date]
            if (day != null && (day.shifts.isNotEmpty() || day.exception.isNotBlank())) {
                shown++
                val card = card()
                cardTitle(card, prettyDate(date), size = 14f)
                if (day.exception == AttendanceCore.EXCEPTION_PERMISO) cardLine(card, "Permiso" + motiveSuffix(day.exceptionMotive) + goceSuffix(day), bold = true)
                if (day.exception == AttendanceCore.EXCEPTION_VACACIONES) cardLine(card, "Vacaciones" + motiveSuffix(day.exceptionMotive) + goceSuffix(day), bold = true)
                val shifts = day.shifts
                for ((index, shift) in shifts.withIndex()) {
                    val inHour = AttendanceCore.displayInHour(shift)
                    val outHour = AttendanceCore.displayOutHour(shift)
                    val time = if (shift.inTs > 0L && shift.outTs > 0L) hoursText(shift.outTs - shift.inTs) else "—"
                    var line = "${AttendanceCore.shiftDisplayLabel(index, shifts.size)} · $inHour – $outHour · $time · ${shortStatus(shift.status)}"
                    if (shift.late) line += " · Retardo ${shift.lateMinutes} min"
                    if (shift.corrected) line += " · Corregido"
                    if (shift.inconsistent) line += " · Inconsistencia"
                    cardLine(card, line)
                    if (isPatron) {
                        smallButton(card, "CORREGIR ESTE TURNO") {
                            correctShiftId = shift.id; correctDate = date
                            mode = Mode.CORRECT; render()
                        }
                    }
                }
                val total = AttendanceCore.workedMillis(day)
                val partial = shifts.any { it.status == AttendanceCore.SHIFT_EN_CURSO }
                cardLine(card, "Total del día: ${hoursText(total)}" + if (partial) " (parcial)" else "", bold = true)
            }
            date = prevDay(date)
        }
        if (shown == 0) emptyCard("Sin datos", "Sin registros en ${monthLabel(detailMonth)}.")

        // Leyenda de estados (referencia del dueño).
        sectionTitle("LEYENDA DE ESTADOS")
        val legendCard = card()
        cardLine(legendCard, "✓ Completada")
        cardLine(legendCard, "◷ En curso")
        cardLine(legendCard, "! Cierre anticipado")
        cardLine(legendCard, "– Sin registro")

        // Impacto en nómina (reglas de la referencia del dueño).
        sectionTitle("IMPACTO EN NÓMINA")
        val impactCard = card()
        cardLine(impactCard, "✓ Horas adicionales se pagan al mismo valor por hora.")
        cardLine(impactCard, "✓ Un cierre anticipado genera solo una deducción diaria.")
        cardLine(impactCard, "✓ Un segundo turno puede compensar horas faltantes.")
        cardLine(impactCard, "✓ Una nómina ya pagada no se recalcula.")

        if (isPatron) {
            button("MODIFICAR PERFIL") { mode = Mode.CONFIG; render() }
            // Cambio 7 (2026-12-01): permisos y vacaciones en dos botones separados.
            button("VACACIONES") { exceptionType = AttendanceCore.EXCEPTION_VACACIONES; mode = Mode.EXCEPTION; render() }
            button("PERMISOS") { exceptionType = AttendanceCore.EXCEPTION_PERMISO; mode = Mode.EXCEPTION; render() }
            button("VER CORRECCIONES") { mode = Mode.CORRECTIONS; render() }
            button("VOLVER AL PANEL") { mode = Mode.PANEL; render() }
        } else {
            button("VOLVER") { mode = Mode.REGISTER; render() }
        }
    }

    private fun motiveSuffix(motive: String): String =
        if (motive.isBlank()) "" else " · $motive"

    /** " · con goce de sueldo" o " · sin goce de sueldo" para un día aprobado. */
    private fun goceSuffix(day: AttendanceCore.DayRecord): String =
        if (day.exception.isBlank()) "" else if (day.exceptionPaid) " · con goce de sueldo" else " · sin goce de sueldo"

    // M6 (2026-12-07): el reporte usa la semana de nómina (domingo→sábado),
    // no la semana lunes→domingo. Cierra el día de pago del trabajador
    // (misma fórmula que la nómina: Weekend.periodForDate) y empieza
    // 6 días antes. Fecha inválida: la fecha misma, para no dejar el
    // reporte vacío.
    private fun payrollWeek(date: String, payDay: Int): Pair<String, String> {
        val periodEnd = Weekend.periodForDate(date, payDay)
        return if (periodEnd.isBlank()) date to date
        else addDays(periodEnd, -6) to periodEnd
    }

    // ---- Registrar entrada/salida (trabajador con su PIN) ----

    private fun renderRegister() {
        val id = workerId
        if (id.isNullOrBlank()) {
            emptyCard("Sin datos", "No hay trabajador autenticado.")
            button("VOLVER") { mode = Mode.PIN; render() }
            return
        }
        val name = profileName(id)
        sectionTitle("REGISTRAR ENTRADA / SALIDA")
        val today = AttendanceStore.today()
        val day = try { AttendanceStore.loadDay(this, id, today) } catch (_: Exception) { null }
        val open = day?.shifts?.firstOrNull { it.status == AttendanceCore.SHIFT_EN_CURSO }
        val statusCard = card()
        cardTitle(statusCard, name)
        if (open != null) {
            cardLine(statusCard, "EN CURSO desde ${AttendanceCore.hourMinute(open.inTs)}", bold = true)
            cardLine(statusCard, "Tu turno sigue abierto. Registra tu salida con la hora actual.")
        } else {
            val lastClosed = day?.shifts?.filter { it.outTs > 0L }?.maxByOrNull { it.outTs }
            if (lastClosed != null) {
                cardLine(statusCard, "Saliste a las ${AttendanceCore.hourMinute(lastClosed.outTs)}.", bold = true)
            } else if (day?.shifts?.isNotEmpty() == true) {
                cardLine(statusCard, "Sin turno abierto hoy.", bold = true)
            } else {
                cardLine(statusCard, "Aún no registras entrada hoy.", bold = true)
            }
            cardLine(statusCard, "La hora se toma automáticamente al tocar el botón.")
        }
        // Bloqueo por vacaciones/permisos (orden del dueño 2026-12-01):
        // con permiso o vacaciones hoy, el trabajador no puede iniciar turno.
        if (day?.exception == AttendanceCore.EXCEPTION_PERMISO) cardLine(statusCard, "Hoy tienes permiso registrado: no puedes iniciar turno.")
        if (day?.exception == AttendanceCore.EXCEPTION_VACACIONES) cardLine(statusCard, "Hoy tienes vacaciones registradas: no puedes iniciar turno.")

        if (open != null) {
            button("REGISTRAR SALIDA", primary = true) {
                val now = System.currentTimeMillis()
                val result = try { AttendanceStore.clockOut(this, id, now) } catch (e: Exception) { toast("No se pudo registrar: ${e.message}"); return@button }
                when (result) {
                    is AttendanceCore.OutResult.Closed ->
                        toast("Salida registrada a las ${AttendanceCore.hourMinute(result.shift.outTs)}.")
                    is AttendanceCore.OutResult.Orphan ->
                        toast("Se registró una salida sin entrada. El patrón debe revisarla.")
                }
                render()
            }
        } else {
            // Corrección del dueño 2026-12-02: el botón REGISTRAR ENTRADA
            // sigue visible en día con permiso o vacaciones. Al tocarlo, el
            // núcleo bloquea (InResult.Blocked) y ahí se muestra la leyenda.
            button("REGISTRAR ENTRADA", primary = true) {
                val now = System.currentTimeMillis()
                val result = try { AttendanceStore.clockIn(this, id, now) } catch (e: Exception) { toast("No se pudo registrar: ${e.message}"); return@button }
                when (result) {
                    is AttendanceCore.InResult.Created ->
                        toast("Entrada registrada a las ${AttendanceCore.hourMinute(result.shift.inTs)}.")
                    is AttendanceCore.InResult.AlreadyOpen -> showOpenShiftConflict(id, result.openShift)
                    is AttendanceCore.InResult.Blocked ->
                        showBlockedByException(result.exception)
                }
                render()
            }
        }
        button("VER MI HISTORIAL") { detailWorkerId = id; mode = Mode.DETAIL; render() }
        button("TERMINAR") { finish() }
    }

    /**
     * Leyenda al querer iniciar turno en día con permiso o vacaciones
     * (corrección del dueño 2026-12-02): el botón sigue visible y la
     * leyenda se muestra al tocarlo. El turno no se inicia.
     */
    private fun showBlockedByException(exception: String) {
        val message = if (exception == AttendanceCore.EXCEPTION_VACACIONES)
            "Hoy tienes vacaciones registradas: no puedes iniciar turno."
        else
            "Hoy tienes permiso registrado: no puedes iniciar turno."
        AlertDialog.Builder(this)
            .setTitle("NO PUEDES INICIAR TURNO")
            .setMessage(message)
            .setPositiveButton("ENTENDIDO", null)
            .show()
    }

    /** Ya hay un turno abierto y se pide ENTRADA: inconsistencia a resolver primero. */
    private fun showOpenShiftConflict(employeeId: String, openShift: AttendanceCore.ShiftRecord) {
        AlertDialog.Builder(this)
            .setTitle("TURNO SIN CERRAR")
            .setMessage(
                "Ya tienes un turno abierto desde las ${AttendanceCore.hourMinute(openShift.inTs)} " +
                    "y no se cerró. Para registrar una nueva entrada primero hay que cerrar ese turno."
            )
            .setPositiveButton("CERRAR TURNO ANTERIOR Y ENTRAR") { _, _ ->
                askPreviousShiftExitTime(employeeId, openShift)
            }
            .setNegativeButton("CANCELAR", null)
            .show()
    }

    /**
     * B17: el turno anterior NO se cierra con la hora de la nueva
     * entrada (eso inflaba sus horas hasta el reingreso). Se pregunta
     * la hora real de salida: debe ser después de la entrada de ese
     * turno y no puede ser una hora futura. La salida se registra en
     * el día en que empezó ese turno (también cierra turnos de ayer,
     * que antes no se podían cerrar desde aquí).
     */
    private fun askPreviousShiftExitTime(employeeId: String, openShift: AttendanceCore.ShiftRecord) {
        val exitField = EditText(this).apply {
            hint = "Hora de salida (HH:mm, por ejemplo 17:00)"
            inputType = InputType.TYPE_CLASS_DATETIME
            setSingleLine(true)
        }
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(12), dp(20), dp(4))
            addView(TextView(this@AttendanceActivity).apply {
                text = "¿A qué hora salió del turno anterior? (Entró a las ${AttendanceCore.hourMinute(openShift.inTs)}.) Si salió después de medianoche, escribe esa hora y se toma del día siguiente."
                textSize = 14f; setTextColor(SENE_TEXT)
            })
            addView(exitField)
        }
        AlertDialog.Builder(this)
            .setTitle("HORA DE SALIDA DEL TURNO ANTERIOR")
            .setView(box)
            .setPositiveButton("CERRAR TURNO Y ENTRAR") { _, _ ->
                val exitText = exitField.text.toString().trim()
                if (!AttendanceCore.validHour(exitText)) {
                    toast("La hora de salida debe ser HH:mm válida (por ejemplo 17:00).")
                    return@setPositiveButton
                }
                val openDay = AttendanceCore.dayOf(openShift.inTs)
                // Si la hora tecleada es <= la entrada, es del día
                // siguiente (turno nocturno que cruzó la medianoche;
                // auditoría 2026-12-07 M10).
                var exitTs = AttendanceCore.tsOf(openDay, exitText)
                if (exitTs <= openShift.inTs) exitTs += 24L * 60L * 60L * 1000L
                val now = System.currentTimeMillis()
                if (exitTs <= openShift.inTs) {
                    toast("La hora de salida debe ser después de la entrada del turno anterior.")
                    return@setPositiveButton
                }
                if (exitTs > now) {
                    toast("Esa hora todavía no llega.")
                    return@setPositiveButton
                }
                val closed = try {
                    AttendanceStore.resolveOpenShift(this, employeeId, openDay, exitTs, "Cierre al registrar nueva entrada (turno anterior sin cerrar)")
                } catch (_: Exception) { false }
                if (!closed) {
                    toast("No se pudo cerrar el turno anterior. Pídele al patrón que lo revise.")
                    return@setPositiveButton
                }
                val result = try { AttendanceStore.clockIn(this, employeeId, now) } catch (_: Exception) { null }
                if (result is AttendanceCore.InResult.Created) {
                    toast("Turno anterior cerrado. Entrada registrada a las ${AttendanceCore.hourMinute(result.shift.inTs)}.")
                } else {
                    toast("Turno anterior cerrado. Vuelve a registrar tu entrada.")
                }
                render()
            }
            .setNegativeButton("CANCELAR", null)
            .show()
    }

    // ---- Configurar horario y PIN (solo patrón) ----

    private fun renderConfig() {
        if (!isPatron) { toast("Solo el patrón puede modificar el perfil."); mode = Mode.REGISTER; render(); return }
        val targetId = detailWorkerId
        val profile = OwnerPayrollStore.profile(this, targetId)
        if (profile == null) { emptyCard("Sin datos", "El trabajador ya no existe."); backButton(); return }
        // Cambio 5 (2026-12-01): "Configurar horario y PIN" pasa a decir
        // "Modificar perfil" y se agregan sueldo, días laborales y día de
        // pago (se conservan horario y PIN).
        sectionTitle("MODIFICAR PERFIL · ${profile.name}")
        val current = try { AttendanceStore.schedule(this, targetId) } catch (_: Exception) { null }
        val info = card()
        if (current == null) {
            cardLine(info, "Horario actual: Sin horario configurado.")
        } else {
            cardLine(info, "Horario actual: ${current.entryHour} – ${current.exitHour} · Tolerancia ${current.toleranceMin} min")
        }
        val hasPin = try { AttendanceStore.hasWorkerPin(this, targetId) } catch (_: Exception) { false }
        cardLine(info, if (hasPin) "El trabajador ya tiene PIN." else "El trabajador aún no tiene PIN.")
        cardLine(info, if (profile.active) "Estado: Activo." else "Estado: Desactivado (no puede iniciar turno).")
        cardLine(info, "Día de descanso: los días que no son laborales (se calcula solo).")
        val salaryField = labeledField("Sueldo semanal", "Sueldo semanal (pesos)", InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL, moneyPlain(profile.weeklySalaryCents))
        val workDaysField = labeledField("Días de trabajo", "Días laborales (separados por coma)", InputType.TYPE_CLASS_TEXT, profile.workDays)
        val payDayField = labeledField("Día de pago", "Día de pago (por ejemplo sábado)", InputType.TYPE_CLASS_TEXT, profile.payDay)
        val entryField = labeledField("Hora de entrada", "Hora de entrada (HH:mm)", InputType.TYPE_CLASS_DATETIME, current?.entryHour ?: "08:00")
        val exitField = labeledField("Hora de salida", "Hora de salida (HH:mm)", InputType.TYPE_CLASS_DATETIME, current?.exitHour ?: "17:00")
        val toleranceField = labeledField("Tolerancia en minutos", "Tolerancia en minutos", InputType.TYPE_CLASS_NUMBER, (current?.toleranceMin ?: 0).toString())
        // Teléfono obligatorio (decisión del dueño 2026-12-02): en el
        // registro ya se pedía; aquí no existía el campo y el perfil
        // podía quedar sin teléfono. Misma regla: 10 a 15 dígitos.
        val phoneField = labeledField("Teléfono", "Teléfono (obligatorio, 10 a 15 dígitos)", InputType.TYPE_CLASS_PHONE, profile.phone)
        // Fecha de inicio (decisión del dueño 2026-12-02): es la fecha
        // de creación del perfil; antes se ponía sola al registrar y no
        // se podía corregir. Se guarda con la hora que ya tenía.
        val startDatePrefill = profile.createdAt.trim().take(10).takeIf { validStartDate(it) } ?: AttendanceStore.today()
        val startDateField = labeledField("Fecha de inicio", "Fecha de inicio (aaaa-mm-dd)", InputType.TYPE_CLASS_DATETIME, startDatePrefill)
        // PIN del trabajador: se pide UNA vez (decisión del dueño
        // 2026-12-02). Antes se pedía dos veces (nuevo + repetirlo).
        val pinField = labeledField("PIN nuevo del trabajador", "PIN nuevo del trabajador (4-8 dígitos, vacío = no cambiar)", InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_VARIATION_PASSWORD)
        button("GUARDAR PERFIL", primary = true) {
            val salary = SeneSyncProtocol.moneyToCents(salaryField.text.toString().trim())
            if (salary == null || salary < 0L) {
                toast("El sueldo debe ser un monto válido (por ejemplo 2500.00)."); return@button
            }
            val workDays = workDaysField.text.toString().trim()
            if (!validWorkDays(workDays)) {
                toast("Los días laborales deben ser días de la semana separados por coma (por ejemplo lunes,martes,miércoles,jueves,viernes)."); return@button
            }
            val payDay = OwnerPayrollStore.normalizeDayName(payDayField.text.toString().trim())
            if (!validDayName(payDay)) {
                toast("El día de pago debe ser un día de la semana (por ejemplo sábado)."); return@button
            }
            val entry = entryField.text.toString().trim()
            val exit = exitField.text.toString().trim()
            if (!AttendanceCore.validHour(entry) || !AttendanceCore.validHour(exit)) {
                toast("La hora debe ser HH:mm válida (por ejemplo 08:00)."); return@button
            }
            // Horario nocturno (auditoría 2026-12-07 M8): la salida
            // puede ser menor o igual que la entrada (22:00–06:00, la
            // salida es del día siguiente). Solo se rechaza que sean
            // la misma hora (jornada de cero horas).
            if (AttendanceCore.hourToMinutes(exit) == AttendanceCore.hourToMinutes(entry)) {
                toast("La hora de salida no puede ser igual a la hora de entrada."); return@button
            }
            val tolerance = toleranceField.text.toString().trim().toIntOrNull()
            if (tolerance == null || tolerance !in 0..120) {
                toast("La tolerancia debe ser un número de 0 a 120 minutos."); return@button
            }
            val cleanPhone = phoneField.text.toString().filter { it.isDigit() }
            if (cleanPhone.length !in 10..15) {
                toast("El teléfono es obligatorio, con 10 a 15 dígitos."); return@button
            }
            val startDate = startDateField.text.toString().trim()
            if (!validStartDate(startDate)) {
                toast("La fecha de inicio debe ser aaaa-mm-dd (por ejemplo 2026-12-01)."); return@button
            }
            val existingTime = profile.createdAt.trim().let {
                if (it.length > 10 && it[10] == ' ') it.substring(11).takeIf { time -> time.isNotBlank() } else null
            } ?: "00:00:00"
            val newCreatedAt = "$startDate $existingTime"
            val pin1 = pinField.text.toString().trim()
            if (pin1.isNotEmpty() && (pin1.length !in 4..8 || pin1.any { !it.isDigit() })) {
                toast("El PIN tiene de 4 a 8 dígitos."); return@button
            }
            val updated = profile.copy(
                weeklySalaryCents = salary,
                payDay = payDay,
                workDays = workDays,
                phone = cleanPhone,
                createdAt = newCreatedAt
            )
            val savedProfile = try { OwnerPayrollStore.upsertProfile(this, updated) } catch (_: Exception) { false }
            if (!savedProfile) { toast("No se pudo guardar el perfil."); return@button }
            val schedule = AttendanceCore.Schedule(targetId, entry, exit, tolerance)
            val savedSchedule = try {
                AttendanceStore.saveSchedule(this, schedule)
            } catch (_: Exception) { false }
            if (!savedSchedule) { toast("Perfil guardado, pero el horario no se pudo guardar."); render(); return@button }
            if (pin1.isNotEmpty()) {
                val savedPin = try { AttendanceStore.setWorkerPin(this, targetId, pin1) } catch (_: Exception) { false }
                if (!savedPin) { toast("Perfil y horario guardados, pero el PIN no se pudo guardar."); render(); return@button }
            }
            // Cambio 6: el cambio se manda a SENE VENTAS (bandeja de
            // salida). El PIN también viaja (corrección del dueño
            // 2026-12-01 23:09 CST): si se escribió uno nuevo, se manda
            // como sal+hash de VENTAS (PSL/PPH), nunca en claro; si quedó
            // vacío, VENTAS conserva su PIN.
            val queued = try { SeneSyncReceiver.queueProfileUpdate(this, updated, schedule, newPin = pin1.takeIf { it.isNotEmpty() }) } catch (_: Exception) { false }
            if (queued) {
                Thread { try { SeneSyncReceiver.flushAdminOutbox(this, force = true) } catch (_: Exception) { } }.start()
            }
            toast("Perfil guardado.")
            mode = Mode.DETAIL; render()
        }
        // Desactivar / reactivar (decisión del dueño 2026-12-02): no
        // existía. El trabajador desactivado no puede iniciar turno
        // con su PIN; sus datos y su historial se conservan. El cambio
        // también se manda a SENE VENTAS en el TR (campo ACT).
        button(if (profile.active) "DESACTIVAR TRABAJADOR" else "REACTIVAR TRABAJADOR") {
            val deactivating = profile.active
            AlertDialog.Builder(this)
                .setTitle(if (deactivating) "DESACTIVAR TRABAJADOR" else "REACTIVAR TRABAJADOR")
                .setMessage(
                    if (deactivating) "¿Desactivar a ${profile.name}? Ya no podrá iniciar turno con su PIN hasta que lo reactives. Sus datos y su historial se conservan."
                    else "¿Reactivar a ${profile.name}? Volverá a poder iniciar turno con su PIN."
                )
                .setPositiveButton(if (deactivating) "DESACTIVAR" else "REACTIVAR") { _, _ ->
                    val toggled = profile.copy(active = !profile.active)
                    val savedToggle = try { OwnerPayrollStore.upsertProfile(this, toggled) } catch (_: Exception) { false }
                    if (!savedToggle) { toast("No se pudo guardar el cambio."); return@setPositiveButton }
                    val currentSchedule = try { AttendanceStore.schedule(this, targetId) } catch (_: Exception) { null }
                    val queuedToggle = try { SeneSyncReceiver.queueProfileUpdate(this, toggled, currentSchedule) } catch (_: Exception) { false }
                    if (queuedToggle) {
                        Thread { try { SeneSyncReceiver.flushAdminOutbox(this, force = true) } catch (_: Exception) { } }.start()
                    }
                    toast(if (toggled.active) "Trabajador reactivado." else "Trabajador desactivado.")
                    render()
                }
                .setNegativeButton("CANCELAR", null)
                .show()
        }
        // Borrar trabajador (decisión del dueño 2026-12-02): ya existía
        // en "ADMINISTRAR TRABAJADORES" de la pantalla principal, pero
        // no en este formulario. Misma acción y mismo aviso.
        button("BORRAR TRABAJADOR") {
            AlertDialog.Builder(this)
                .setTitle("BORRAR TRABAJADOR")
                .setMessage("¿Deseas eliminar el perfil de ${profile.name}? También se eliminarán sus datos de nómina, movimientos y asistencia guardados en SENE ADMIN. Los reportes importados se conservarán.")
                .setPositiveButton("ELIMINAR") { _, _ ->
                    if (OwnerPayrollStore.deleteProfile(this, targetId)) {
                        // Baja de trabajador (2026-12-02): se avisa a SENE
                        // VENTAS con un evento BT por la bandeja de salida
                        // (igual que el TR inverso). El borrado local ya
                        // quedó; si el aviso no se pudo encolar, VENTAS
                        // conserva el perfil hasta el siguiente aviso.
                        val queuedDelete = try { SeneSyncReceiver.queueWorkerDelete(this, targetId) } catch (_: Exception) { false }
                        if (queuedDelete) {
                            Thread { try { SeneSyncReceiver.flushAdminOutbox(this, force = true) } catch (_: Exception) { } }.start()
                        }
                        Toast.makeText(this, "Perfil eliminado", Toast.LENGTH_LONG).show()
                        mode = Mode.PANEL; render()
                    } else {
                        toast("No se pudo eliminar el perfil.")
                    }
                }
                .setNegativeButton("CANCELAR", null)
                .show()
        }
        button("VOLVER AL DETALLE") { mode = Mode.DETAIL; render() }
    }

    // ---- Permiso / Vacaciones (solo patrón) ----

    private fun renderException() {
        if (!isPatron) { toast("Solo el patrón puede registrar permisos."); mode = Mode.REGISTER; render(); return }
        val targetId = detailWorkerId
        val profile = OwnerPayrollStore.profile(this, targetId)
        if (profile == null) { emptyCard("Sin datos", "El trabajador ya no existe."); backButton(); return }
        // Cambio 7 (2026-12-01): permisos y vacaciones van separados; el
        // tipo ya viene del botón que se tocó (VACACIONES o PERMISOS) y
        // aquí ya no se elige. En vacaciones se muestra el cálculo por ley.
        val isVacation = exceptionType == AttendanceCore.EXCEPTION_VACACIONES
        val typeName = if (isVacation) "VACACIONES" else "PERMISO"
        sectionTitle("$typeName · ${profile.name}")
        if (isVacation) {
            val today = AttendanceStore.today()
            val years = AttendanceCore.yearsOfService(profile.createdAt, today)
            val entitled = AttendanceCore.vacationDaysForYears(years)
            val year = today.substring(0, 4)
            val taken = try {
                AttendanceCore.vacationDaysTaken(AttendanceStore.loadDays(this, targetId), year)
            } catch (_: Exception) { 0 }
            val calcCard = card()
            cardTitle(calcCard, "Vacaciones por ley")
            if (AttendanceCore.isoDate(profile.createdAt).isBlank()) {
                cardLine(calcCard, "Fecha de ingreso sin datos: no se pueden calcular sus vacaciones por ley.")
            } else if (years < 1) {
                cardLine(calcCard, "Aún no cumple un año: por ley todavía no le corresponden vacaciones.")
            } else {
                cardLine(calcCard, "Años trabajados: $years")
                cardLine(calcCard, "Le corresponden: $entitled días al año")
                cardLine(calcCard, "Tomados en $year: $taken días")
                cardLine(calcCard, "Restan: ${(entitled - taken).coerceAtLeast(0)} días", bold = true)
            }
        }
        val dateField = field("Fecha (aaaa-mm-dd)", InputType.TYPE_CLASS_DATETIME, panelDate)
        val motiveField = field("Motivo", InputType.TYPE_CLASS_TEXT)
        val existingDate = dateField.text.toString().trim()
        val existing = try { AttendanceStore.loadDay(this, targetId, existingDate) } catch (_: Exception) { null }
        val info = card()
        if (existing != null && existing.exception.isNotBlank()) {
            cardTitle(info, "Excepción existente")
            val label = if (existing.exception == AttendanceCore.EXCEPTION_PERMISO) "Permiso" else "Vacaciones"
            cardLine(info, "$label el $existingDate" + motiveSuffix(existing.exceptionMotive) + goceSuffix(existing))
            // Leyenda del bloqueo (orden del dueño 2026-12-01): se muestra
            // ANTES de decidir quitar la excepción.
            cardLine(info, "Mientras esté registrado, el trabajador no puede iniciar turno ese día.")
            smallButton(info, "QUITAR EXCEPCIÓN") {
                // B13/M8: semana pagada o licencia no vigente no se toca.
                if (LicenseGate.isReadOnly(this)) { toast(LicenseGate.READ_ONLY_MESSAGE); return@smallButton }
                if (try { AttendanceStore.isPayrollPaidForDate(this, targetId, existingDate) } catch (_: Exception) { false }) {
                    toast("La nómina de esa semana ya está pagada: no se puede cambiar el permiso."); return@smallButton
                }
                val wasVacation = existing.exception == AttendanceCore.EXCEPTION_VACACIONES
                val ok = try { AttendanceStore.clearException(this, targetId, existingDate) } catch (_: Exception) { false }
                if (ok) {
                    // Cambio 6 + B11: viaja la lista actualizada y el
                    // aviso del día quitado (QPER/QVAC), también si ya
                    // pasó, para que VENTAS lo quite y coincidan.
                    try {
                        SeneSyncReceiver.queueTimeOffUpdate(this, targetId, existingDate)
                        SeneSyncReceiver.queueTimeOffRemoval(this, targetId, existingDate, wasVacation)
                        Thread { try { SeneSyncReceiver.flushAdminOutbox(this, force = true) } catch (_: Exception) { } }.start()
                    } catch (_: Exception) { }
                }
                toast(if (ok) "Excepción quitada." else "No se pudo quitar la excepción.")
                render()
            }
        } else {
            cardLine(info, "Sin excepción registrada para esa fecha.")
        }
        // Leyenda del bloqueo (orden del dueño 2026-12-01): se muestra
        // ANTES de decidir guardar o cancelar, para que el patrón lo sepa
        // antes de aprobar las vacaciones o el permiso.
        val warnCard = card()
        cardTitle(warnCard, "Aviso")
        cardLine(warnCard, "Durante estos días el trabajador no podrá iniciar turno.", bold = true)
        button(if (isVacation) "GUARDAR VACACIONES" else "GUARDAR PERMISO", primary = true) {
            val date = dateField.text.toString().trim()
            // B15: fecha real (2026-02-31 no se guarda).
            if (!AttendanceCore.validDate(date)) {
                toast("La fecha debe ser una fecha real aaaa-mm-dd (por ejemplo 2026-11-30)."); return@button
            }
            if (LicenseGate.isReadOnly(this)) { toast(LicenseGate.READ_ONLY_MESSAGE); return@button }
            // B13: permiso de semana ya pagada bloqueado, como corregir turno.
            if (try { AttendanceStore.isPayrollPaidForDate(this, targetId, date) } catch (_: Exception) { false }) {
                toast("La nómina de esa semana ya está pagada: no se puede cambiar el permiso."); return@button
            }
            val motive = motiveField.text.toString().trim()
            // Orden del dueño 2026-12-06: al aprobar se pregunta si
            // va con goce de sueldo o no; la nómina respeta la elección.
            AlertDialog.Builder(this)
                .setTitle("¿CON GOCE DE SUELDO?")
                .setMessage(
                    if (isVacation) "¿Estas vacaciones se pagan en la nómina?"
                    else "¿Este permiso se paga en la nómina?"
                )
                .setPositiveButton("SÍ, CON GOCE") { _, _ -> guardarExcepcion(date, motive, true) }
                .setNegativeButton("NO, SIN GOCE") { _, _ -> guardarExcepcion(date, motive, false) }
                .show()
        }
        button("VOLVER AL DETALLE") { mode = Mode.DETAIL; render() }
    }

    /** Guarda el permiso o vacación ya con su goce elegido y lo manda a SENE VENTAS. */
    private fun guardarExcepcion(date: String, motive: String, paid: Boolean) {
        val targetId = detailWorkerId
        val ok = try {
            AttendanceStore.setException(this, targetId, date, exceptionType, motive, "patron", paid)
        } catch (_: Exception) { false }
        if (!ok) { toast("No se pudo guardar."); return }
        // Cambio 6 + vacaciones/permisos: el día aprobado también
        // viaja a SENE VENTAS (TR con la lista VAC/PER actualizada,
        // con su goce, VAG/PEG) para que no deje iniciar turno ese día.
        // 2026-12-27: el día aprobado viaja aunque ya haya pasado
        // (includeDate) y si no se puede encolar queda pendiente
        // visible, no se pierde en silencio.
        val queuedTimeOff = try {
            SeneSyncReceiver.queueTimeOffUpdate(this, targetId, date)
        } catch (_: Exception) { false }
        if (queuedTimeOff) {
            Thread { try { SeneSyncReceiver.flushAdminOutbox(this, force = true) } catch (_: Exception) { } }.start()
            toast("Guardado.")
        } else {
            toast("Guardado aquí. El aviso a SENE VENTAS queda pendiente.")
        }
        mode = Mode.DETAIL; render()
    }

    // ---- Corregir turno (solo patrón) ----

    private fun renderCorrect() {
        if (!isPatron) { toast("Solo el patrón puede corregir turnos."); mode = Mode.REGISTER; render(); return }
        val targetId = detailWorkerId
        val day = try { AttendanceStore.loadDay(this, targetId, correctDate) } catch (_: Exception) { null }
        val shift = day?.shifts?.firstOrNull { it.id == correctShiftId }
        sectionTitle("CORREGIR TURNO · ${profileName(targetId)} · $correctDate")
        if (shift == null) {
            emptyCard("Sin datos", "El turno ya no existe.")
            button("VOLVER AL DETALLE") { mode = Mode.DETAIL; render() }
            return
        }
        val info = card()
        cardLine(info, "Actual: ${AttendanceCore.displayInHour(shift)} – ${AttendanceCore.displayOutHour(shift)} · ${AttendanceCore.statusLabel(shift.status)}")
        if (shift.corrected) cardLine(info, "Este turno ya fue corregido antes; el original queda en el historial de correcciones.")
        val inField = field("Nueva hora de entrada (HH:mm)", InputType.TYPE_CLASS_DATETIME, fmtHourMin(shift.inTs))
        val outField = field("Nueva hora de salida (HH:mm, vacío = sigue en curso)", InputType.TYPE_CLASS_DATETIME, fmtHourMin(shift.outTs))
        val motiveField = field("Motivo (obligatorio)", InputType.TYPE_CLASS_TEXT, shift.motive)
        button("GUARDAR CORRECCIÓN", primary = true) {
            val newIn = inField.text.toString().trim()
            val newOut = outField.text.toString().trim()
            if (!AttendanceCore.validHour(newIn)) {
                toast("La hora de entrada debe ser HH:mm válida."); return@button
            }
            if (newOut.isNotEmpty() && !AttendanceCore.validHour(newOut)) {
                toast("La hora de salida debe ser HH:mm válida o quedar vacía."); return@button
            }
            val motive = motiveField.text.toString().trim()
            if (motive.isBlank()) { toast("El motivo es obligatorio."); return@button }
            if (LicenseGate.isReadOnly(this)) { toast(LicenseGate.READ_ONLY_MESSAGE); return@button }
            val newInTs = AttendanceCore.tsOf(correctDate, newIn)
            // B14: 22:00-02:00 es nocturno (salida del día siguiente).
            val newOutTs = AttendanceCore.correctedOutTs(correctDate, newIn, newOut)
            if (newOutTs < 0L) {
                toast("La salida debe ser distinta de la entrada (si es menor, se toma del día siguiente)."); return@button
            }
            val result = try {
                AttendanceStore.applyCorrection(this, targetId, correctDate, correctShiftId, newInTs, newOutTs, motive, "patron")
            } catch (e: Exception) { toast("No se pudo corregir: ${e.message}"); return@button }
            when (result) {
                is AttendanceCore.CorrectionResult.Applied -> {
                    // M23: la corrección viaja a VENTAS (AE con COR=1)
                    // para que su salida anticipada y neto coincidan.
                    val queued = try {
                        SeneSyncReceiver.queueShiftCorrection(
                            this, targetId, correctDate, correctShiftId,
                            newInTs, newOutTs, motive
                        )
                    } catch (_: Exception) { false }
                    if (queued) {
                        Thread { try { SeneSyncReceiver.flushAdminOutbox(this, force = true) } catch (_: Exception) { } }.start()
                        toast("Corrección aplicada. Se avisó a SENE VENTAS.")
                    } else {
                        toast("Corrección aplicada aquí. El aviso a SENE VENTAS queda pendiente.")
                    }
                }
                is AttendanceCore.CorrectionResult.BlockedByPaidPayroll ->
                    toast("La nómina de ese periodo ya está pagada: la corrección quedó registrada pero la nómina no se tocó.")
                is AttendanceCore.CorrectionResult.NotFound -> toast("El turno ya no existe.")
            }
            mode = Mode.DETAIL; render()
        }
        button("VOLVER AL DETALLE") { mode = Mode.DETAIL; render() }
    }

    // ---- Historial de correcciones ----

    private fun renderCorrections() {
        val targetId = if (isPatron) detailWorkerId else workerId.orEmpty()
        if (!AttendanceCore.canView(isPatron, workerId, targetId)) {
            toast("Solo puedes ver tus propias correcciones.")
            mode = if (isPatron) Mode.PANEL else Mode.REGISTER; render(); return
        }
        sectionTitle("CORRECCIONES · ${profileName(targetId)}")
        val list = try { AttendanceStore.corrections(this, targetId) } catch (_: Exception) { emptyList<AttendanceCore.Correction>() }
        if (list.isEmpty()) {
            emptyCard("Sin datos", "No hay correcciones registradas.")
        } else {
            for (c in list.sortedByDescending { it.atMillis }) {
                val card = card()
                cardTitle(card, "${c.date} · ${profileName(c.employeeId)}", size = 14f)
                val origIn = fmtHourMin(c.originalInTs)
                val origOut = if (c.originalOutTs > 0L) fmtHourMin(c.originalOutTs) else AttendanceCore.DISPLAY_EN_CURSO
                val newIn = fmtHourMin(c.correctedInTs)
                val newOut = if (c.correctedOutTs > 0L) fmtHourMin(c.correctedOutTs) else AttendanceCore.DISPLAY_EN_CURSO
                cardLine(card, "Antes: $origIn – $origOut · Después: $newIn – $newOut")
                cardLine(card, "Motivo: ${c.motive.ifBlank { "Sin datos" }} · Por: ${c.by.ifBlank { "Sin datos" }}")
                cardLine(card, if (c.applied) "Aplicada." else "Registrada sin aplicar (nómina pagada).")
            }
        }
        if (isPatron) button("VOLVER AL DETALLE") { mode = Mode.DETAIL; render() }
        else button("VOLVER") { mode = Mode.REGISTER; render() }
    }

    // ---- Reporte ----

    private fun startReport(workerId: String, baseDate: String = AttendanceStore.today()) {
        // M6 (2026-12-07): semana de nómina (domingo→sábado) del
        // trabajador, no lunes→domingo. Día de pago del perfil; sin
        // perfil o sin día válido, sábado (día de pago de SENE).
        val payDay = Weekend.payDayNumber(OwnerPayrollStore.profile(this, workerId)?.payDay ?: "")
        val (start, end) = payrollWeek(baseDate, payDay)
        reportStart = start
        reportEnd = end
        reportWorkerId = workerId
        refreshReportText()
        mode = Mode.REPORT
        render()
    }

    private fun refreshReportText() {
        reportText = try {
            AttendanceStore.buildReportText(this, reportWorkerId.ifBlank { null }, reportStart, reportEnd)
        } catch (_: Exception) { "" }
        // Datos estructurados para las tarjetas por día (mismos datos
        // que el texto; el texto solo queda para Compartir).
        reportData = try {
            AttendanceStore.buildReport(this, reportWorkerId.ifBlank { null }, reportStart, reportEnd)
        } catch (_: Exception) { emptyList() }
    }

    private fun renderReport() {
        sectionTitle("REPORTE DE ASISTENCIAS")
        // Cambio 4 (2026-12-01): el reporte es siempre la semana completa
        // que corresponde, del trabajador seleccionado. Ya no se elige
        // rango ni trabajador aquí: eso se eligió en el panel.
        val headCard = card()
        cardTitle(headCard, profileName(reportWorkerId))
        // B17: la fecha del encabezado se muestra legible (30/11/2026),
        // no en ISO (2026-11-30).
        cardLine(headCard, "Semana del ${prettyIngreso(reportStart)} al ${prettyIngreso(reportEnd)}", bold = true)
        // Un día por tarjeta (2026-12-05): cada día se ve como su propia
        // etiqueta, para que se diferencie del anterior y del siguiente.
        // El texto único solo queda para Compartir.
        if (reportData.isEmpty()) {
            cardLine(card(), "Sin datos para ese rango.")
        } else {
            for (worker in reportData) {
                if (reportData.size > 1) {
                    val workerCard = card()
                    cardTitle(workerCard, worker.name)
                }
                for (day in worker.days) {
                    val dayCard = card()
                    cardTitle(dayCard, day.title)
                    cardLine(dayCard, day.status, bold = true)
                    if (day.motive.isNotBlank()) cardLine(dayCard, day.motive)
                    day.shifts.forEachIndexed { index, shift ->
                        if (day.shifts.size > 1) cardLine(dayCard, "Turno ${index + 1}", bold = true)
                        for (line in shift) cardLine(dayCard, line)
                    }
                    if (day.duration.isNotBlank()) {
                        cardLine(dayCard, "Horas trabajadas: ${day.duration}", bold = true)
                    }
                }
                val summaryCard = card()
                cardTitle(summaryCard, "Resumen")
                for ((label, value) in worker.summary) {
                    cardLine(summaryCard, "$label: $value")
                }
            }
        }
        button("COMPARTIR", primary = true) {
            if (reportText.isBlank()) { toast("No hay reporte para compartir."); return@button }
            val send = Intent(Intent.ACTION_SEND).apply {
                type = "text/plain"
                putExtra(Intent.EXTRA_SUBJECT, "Reporte de asistencias")
                putExtra(Intent.EXTRA_TEXT, reportText)
            }
            startActivity(Intent.createChooser(send, "Compartir reporte de asistencias"))
        }
        button("VOLVER AL PANEL") { mode = Mode.PANEL; render() }
    }
}
