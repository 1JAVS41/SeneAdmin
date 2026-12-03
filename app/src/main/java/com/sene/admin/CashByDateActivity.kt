package com.sene.admin

import android.app.Activity
import android.graphics.Typeface
import android.os.Bundle
import android.view.Gravity
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale

/**
 * Caja por fecha (orden del dueño 2026-12-03).
 *
 * La caja se ve por día, no todo junto: flechas para retroceder o
 * adelantar un día (sin pasar de hoy). Cada día muestra Inicio de turno,
 * Actual y Fin de turno, y debajo los movimientos de ese día (aperturas,
 * cierres y pagos a proveedor). Solo datos recibidos de SENE VENTAS;
 * nunca se inventa nada.
 *
 * Se abre desde la opción CAJA y desde la tarjeta TURNO del tablero
 * (MainActivity). El resumen del día lo calcula [CashDay] con el log de
 * caja (LOG_CASH) y las muestras de saldo (LOG_CASH_BALANCE).
 */
class CashByDateActivity : Activity() {

    private lateinit var root: LinearLayout
    private var selectedDay: String = SeneSyncProtocol.dayOf(System.currentTimeMillis())

    private fun dp(value: Int) = (value * resources.displayMetrics.density + 0.5f).toInt()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val extraDay = intent.getStringExtra("day").orEmpty()
        if (extraDay.matches(Regex("\\d{4}-\\d{2}-\\d{2}"))) selectedDay = extraDay
        render()
    }

    private fun today(): String = SeneSyncProtocol.dayOf(System.currentTimeMillis())

    /** "CAJA DE HOY", "CAJA DE AYER" o "CAJA DEL 02/12/2026". */
    private fun titleFor(day: String): String {
        return when (day) {
            today() -> "CAJA DE HOY"
            shiftDay(today(), -1) -> "CAJA DE AYER"
            else -> "CAJA DEL " + displayDate(day)
        }
    }

    /** yyyy-MM-dd -> dd/MM/yyyy. */
    private fun displayDate(day: String): String {
        return try {
            val parsed = SimpleDateFormat("yyyy-MM-dd", Locale.US).apply { isLenient = false }.parse(day)
                ?: return day
            SimpleDateFormat("dd/MM/yyyy", Locale.US).format(parsed)
        } catch (_: Exception) {
            day
        }
    }

    /** El día yyyy-MM-dd movido deltaDays días. */
    private fun shiftDay(day: String, deltaDays: Int): String {
        return try {
            val parsed = SimpleDateFormat("yyyy-MM-dd", Locale.US).apply { isLenient = false }.parse(day)
                ?: return day
            val cal = Calendar.getInstance().apply { time = parsed; add(Calendar.DAY_OF_YEAR, deltaDays) }
            SimpleDateFormat("yyyy-MM-dd", Locale.US).format(cal.time)
        } catch (_: Exception) {
            day
        }
    }

    private fun hourOf(ts: Long): String =
        if (ts <= 0L) "" else SimpleDateFormat("HH:mm", Locale.US).format(Date(ts))

    private fun money(cents: Long): String = OwnerPayrollStore.money(cents)

    // ---- Datos ----

    private fun loadRecords(): List<CashRecord> {
        return try {
            val log = SeneSyncStore.readLog(this, SeneSyncStore.LOG_CASH)
            (0 until log.length()).mapNotNull { log.optJSONObject(it) }.mapNotNull { row ->
                val kind = row.optString("kind")
                if (kind != "CA" && kind != "CC" && kind != "PAG") return@mapNotNull null
                CashRecord(
                    eventId = row.optString("eventId"),
                    kind = kind,
                    shift = row.optString("shift"),
                    ts = row.optLong("ts", 0L),
                    initialCents = row.optLong("initialCents", 0L),
                    expectedCents = row.optLong("expectedCents", 0L),
                    countedCents = if (row.has("countedCents")) row.optLong("countedCents", 0L) else null,
                    differenceCents = if (row.has("differenceCents")) row.optLong("differenceCents", 0L) else null,
                    code = row.optString("code"),
                    qty = row.optInt("qty", 0),
                    amountCents = row.optLong("amountCents", 0L),
                    employeeId = row.optString("employeeId")
                )
            }
        } catch (_: Exception) {
            emptyList()
        }
    }

    private fun loadSamples(): List<CashSample> {
        return try {
            SeneSyncStore.readCashSamples(this).map { (ts, cents) -> CashSample(ts, cents) }
        } catch (_: Exception) {
            emptyList()
        }
    }

    // ---- Pantalla ----

    private fun render() {
        try {
            renderDay()
        } catch (e: Exception) {
            // La caja nunca debe cerrar la app en silencio: se muestra el
            // error en texto, con botón para volver.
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
                    text = "CAJA"; textSize = 25f
                    typeface = Typeface.create("sans-serif", Typeface.BOLD)
                    setTextColor(GREEN_DARK); setPadding(0, dp(7), 0, dp(5))
                })
                root.addView(TextView(this).apply {
                    text = "No se pudo abrir la caja.\nError: " + (e.message ?: e.javaClass.simpleName)
                    textSize = 14f; setTextColor(SENE_TEXT); setPadding(0, dp(8), 0, dp(8))
                })
                addButton("VOLVER") { finish() }
                setContentView(ScrollView(this).apply { isFillViewport = true; clipToPadding = false; addView(root) })
            } catch (_: Exception) {
                finish()
            }
        }
    }

    private fun renderDay() {
        root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(18), dp(18), dp(28))
            setBackgroundColor(SENE_BG)
        }
        root.addView(TextView(this).apply {
            text = "SENE / ADMIN"; textSize = 11f; letterSpacing = .14f
            typeface = Typeface.DEFAULT_BOLD; setTextColor(SENE_MUTED)
        })
        // Título con flechas: retroceder o adelantar un día (sin pasar de hoy).
        // Cada botón lleva su propio fondo: compartir un Drawable entre dos
        // vistas le quita el fondo a una de ellas.
        fun arrowBackground() = android.graphics.drawable.GradientDrawable().apply {
            setColor(-1); cornerRadius = dp(14).toFloat(); setStroke(dp(1), SENE_BORDER)
        }
        val nav = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        nav.addView(Button(this).apply {
            text = "⬅️"; textSize = 20f; setTextColor(GREEN_DARK)
            background = arrowBackground()
            setOnClickListener { selectedDay = shiftDay(selectedDay, -1); render() }
        }, LinearLayout.LayoutParams(dp(56), dp(48)))
        nav.addView(TextView(this).apply {
            text = titleFor(selectedDay); textSize = 22f
            typeface = Typeface.create("sans-serif", Typeface.BOLD)
            gravity = Gravity.CENTER; setTextColor(GREEN_DARK)
            setPadding(dp(8), 0, dp(8), 0)
        }, LinearLayout.LayoutParams(0, -2, 1f))
        nav.addView(Button(this).apply {
            text = "➡️"; textSize = 20f; setTextColor(GREEN_DARK)
            background = arrowBackground()
            setOnClickListener {
                val next = shiftDay(selectedDay, 1)
                if (next <= today()) {
                    selectedDay = next
                    render()
                }
            }
        }, LinearLayout.LayoutParams(dp(56), dp(48)))
        root.addView(nav, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(12) })

        val summary = CashDay.summarize(selectedDay, loadRecords(), loadSamples())
        if (!summary.hasActivity) {
            addCard("SIN TURNO", "No hay movimientos este día.", SENE_TINT)
        } else {
            if (summary.hasShift) {
                addDayCard(summary)
                if (summary.shifts.size > 1) summary.shifts.forEach { addShiftRow(it) }
            } else {
                addCard("SIN TURNO", "No hay turno este día.", SENE_TINT)
            }
            addMovements(summary)
        }
        addButton("VOLVER") { finish() }
        setContentView(ScrollView(this).apply { isFillViewport = true; clipToPadding = false; addView(root) })
    }

    /** Tarjeta del día: Inicio de turno / Actual / Fin de turno. */
    private fun addDayCard(summary: CashDaySummary) {
        val value = buildString {
            append("Inicio de turno: ")
            append(if (summary.firstOpen != null) money(summary.firstOpen.initialCents) else "Sin apertura")
            append("\nActual: ")
            append(if (summary.currentCents != null) money(summary.currentCents) else "Sin datos")
            append("\nFin de turno: ")
            val close = summary.lastClose
            if (close != null) {
                append("Esperada ").append(money(close.expectedCents))
                if (close.countedCents != null) {
                    append("\nContada: ").append(money(close.countedCents))
                    if (close.differenceCents != null) {
                        val diff = close.differenceCents
                        append("\nDiferencia: ").append(if (diff > 0) "+" else "").append(money(diff))
                    }
                }
                if (summary.openShift) append("\nTurno abierto, sin cierre todavía")
            } else if (summary.openShift) {
                append("Turno abierto, sin cierre todavía")
            } else {
                append("—")
            }
        }
        addCard("RESUMEN DEL DÍA", value, SENE_TINT)
    }

    /** Un renglón por turno (solo cuando hay más de un turno en el día). */
    private fun addShiftRow(shift: CashShiftDay) {
        val open = shift.open
        val close = shift.close
        val hours = (if (open != null) hourOf(open.ts) else "—") + " – " +
            (if (close != null) hourOf(close.ts) else "en curso")
        val value = buildString {
            append("Inicio: ")
            append(if (open != null) money(open.initialCents) else "Sin apertura")
            if (close != null) {
                append(" · Fin: Esperada ").append(money(close.expectedCents))
                if (close.countedCents != null) {
                    append(" · Contada ").append(money(close.countedCents))
                    if (close.differenceCents != null) {
                        val diff = close.differenceCents
                        append(" · Diferencia ").append(if (diff > 0) "+" else "").append(money(diff))
                    }
                }
            } else {
                append(" · Actual: ")
                append(if (shift.currentCents != null) money(shift.currentCents) else "Sin datos")
            }
            if (shift.continuing && open != null) {
                append("\nAbrió el ").append(displayDate(SeneSyncProtocol.dayOf(open.ts)))
            }
        }
        addCard("TURNO · $hours", value, SENE_TINT)
    }

    /** Movimientos del día (aperturas, cierres y pagos a proveedor). */
    private fun addMovements(summary: CashDaySummary) {
        if (summary.movements.isEmpty()) return
        root.addView(TextView(this).apply {
            text = "MOVIMIENTOS DEL DÍA"; textSize = 14f; typeface = Typeface.DEFAULT_BOLD
            setTextColor(GREEN_DARK); setPadding(0, dp(10), 0, dp(8))
        })
        summary.movements.forEach { record ->
            val whenText = hourOf(record.ts)
            when (record.kind) {
                "CA" -> addCard("APERTURA · $whenText",
                    "Caja inicial: " + money(record.initialCents), 0xFFDDF4E5.toInt())
                "CC" -> {
                    val detail = buildString {
                        append("Esperada: ").append(money(record.expectedCents))
                        if (record.countedCents != null) {
                            append("\nContada: ").append(money(record.countedCents))
                            if (record.differenceCents != null) {
                                val diff = record.differenceCents
                                append("\nDiferencia: ").append(if (diff > 0) "+" else "").append(money(diff))
                            }
                        }
                    }
                    addCard("CIERRE · $whenText", detail, 0xFFFFE8E5.toInt())
                }
                "PAG" -> addCard("PAGO A PROVEEDOR · $whenText",
                    "Producto: " + record.code + " · Cantidad: " + record.qty + " piezas\nPagado: " + money(record.amountCents),
                    0xFFFFE8E5.toInt())
                else -> Unit
            }
        }
    }

    private fun addCard(label: String, value: String, accent: Int) {
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(10), dp(14), dp(10))
            background = android.graphics.drawable.GradientDrawable().apply {
                setColor(accent); cornerRadius = dp(18).toFloat()
            }
        }
        card.addView(TextView(this).apply {
            text = label.uppercase(Locale.ROOT); textSize = 10f
            typeface = Typeface.DEFAULT_BOLD; setTextColor(GREEN_DARK)
        })
        card.addView(TextView(this).apply {
            text = value; textSize = 14f; typeface = Typeface.DEFAULT_BOLD
            setTextColor(GREEN_DARK); setPadding(0, dp(3), 0, 0)
        })
        val lp = LinearLayout.LayoutParams(-1, -2); lp.bottomMargin = dp(8)
        root.addView(card, lp)
    }

    private fun addButton(text: String, action: () -> Unit) {
        root.addView(Button(this).apply {
            this.text = text
            setTextColor(GREEN_DARK)
            background = android.graphics.drawable.GradientDrawable().apply {
                setColor(-1); cornerRadius = dp(14).toFloat(); setStroke(dp(1), SENE_BORDER)
            }
            setOnClickListener { action() }
        }, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8); bottomMargin = dp(8) })
    }
}
