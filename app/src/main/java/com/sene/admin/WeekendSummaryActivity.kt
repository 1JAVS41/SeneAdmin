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
import java.util.Locale

/**
 * Fin de semana (orden del dueño 2026-12-03).
 *
 * Botón siempre visible en la pantalla principal. El resumen solo se
 * muestra el domingo: las 6 líneas exactas del dueño con los montos
 * reales de la semana de nómina que acaba de terminar (la que termina
 * el sábado de pago). Otro día, la pantalla muestra una de las 18 frases
 * del dueño, al azar, pidiendo esperar al domingo.
 *
 * Solo datos recibidos de SENE VENTAS; nunca se inventa nada. Si nunca
 * llegó dato de caja, las líneas 1 y 6 dicen "Sin datos todavía" en
 * lugar del monto (no se inventa $0.00).
 *
 * Flechas ← → (orden del dueño 2026-12-07): la pantalla tiene flechas
 * para ir a fines de semana anteriores y ver el resumen de cada uno
 * con los datos reales de ESA semana. La flecha adelante no pasa del
 * fin de semana actual; la de atrás llega hasta la semana más antigua
 * con datos guardados. Un fin de semana pasado siempre muestra su
 * resumen (aunque hoy no sea domingo); la semana en curso sigue con
 * su regla (resumen solo el domingo, otro día la frase). Si de una
 * semana no hay ningún dato guardado, se dice claro, sin inventar
 * números. La caja de una semana pasada es la última muestra de saldo
 * hasta su sábado; si no hay muestra, las líneas 1 y 6 dicen
 * "Sin datos todavía".
 */
class WeekendSummaryActivity : Activity() {

    private lateinit var root: LinearLayout

    /** Fines de semana hacia atrás: 0 = el actual, 1 = el anterior, etc. */
    private var weeksBack: Int = 0

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putInt(KEY_WEEKS_BACK, weeksBack)
    }

    companion object {
        private const val KEY_WEEKS_BACK = "weeks_back"
    }

    private fun dp(value: Int) = (value * resources.displayMetrics.density + 0.5f).toInt()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        weeksBack = savedInstanceState?.getInt(KEY_WEEKS_BACK, 0) ?: 0
        render()
    }

    private fun money(cents: Long): String = OwnerPayrollStore.money(cents)

    /**
     * Monto de caja con su fecha (B16): si el saldo no es del día de
     * referencia, se dice de cuándo es ("saldo del 05/12/2026") en vez
     * de presentarlo como la caja de ese día. Sin datos, no se inventa:
     * si nunca llegó saldo, "Sin datos todavía". El día de referencia
     * es hoy para la semana en curso y el sábado de la semana para
     * una semana pasada.
     */
    private fun cashAmountText(summary: WeekendSummary, referenceDay: String): String {
        val cents = summary.totalCashCents ?: return "Sin datos todavía"
        val date = summary.cashDate
        return if (date.isNullOrBlank() || date == referenceDay) money(cents)
            else money(cents) + " (saldo del " + displayDate(date) + ")"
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

    // ---- Datos ----

    /** Día de pago del negocio: el del primer perfil que lo tenga, o sábado. */
    private fun businessPayDay(): Int {
        return try {
            val payDay = OwnerPayrollStore.profiles(this)
                .firstOrNull { it.payDay.isNotBlank() }?.payDay.orEmpty()
            Weekend.payDayNumber(payDay)
        } catch (_: Exception) {
            Calendar.SATURDAY
        }
    }

    /** Datos crudos del resumen: las listas completas, para poder
     * calcular cualquier semana (la actual o una pasada). */
    private data class WeekData(
        val sales: List<Pair<Long, Long>>,
        val supplierPayments: List<Pair<Long, Long>>,
        val authorized: List<Pair<String, Long>>,
        val payrollPayments: List<Pair<String, Long>>,
        val cashSamples: List<Pair<Long, Long>>
    )

    private fun loadData(): WeekData {
        val sales = try {
            val log = SeneSyncStore.readLog(this, SeneSyncStore.LOG_SALES)
            (0 until log.length()).mapNotNull { log.optJSONObject(it) }.mapNotNull { row ->
                val ts = row.optLong("ts", 0L)
                if (ts <= 0L) return@mapNotNull null
                ts to row.optLong("totalCents", 0L)
            }
        } catch (_: Exception) {
            emptyList()
        }
        val supplierPayments = try {
            val log = SeneSyncStore.readLog(this, SeneSyncStore.LOG_CASH)
            (0 until log.length()).mapNotNull { log.optJSONObject(it) }.mapNotNull { row ->
                if (row.optString("kind") != "PAG") return@mapNotNull null
                val ts = row.optLong("ts", 0L)
                if (ts <= 0L) return@mapNotNull null
                ts to row.optLong("amountCents", 0L)
            }
        } catch (_: Exception) {
            emptyList()
        }
        val authorized = try {
            OwnerPayrollStore.approvedMovements(this).map { it.date to it.amountCents }
        } catch (_: Exception) {
            emptyList()
        }
        // M22: cuentan las nóminas pagadas en VENTAS (NP) y también
        // las pagadas desde SeneAdmin, sin duplicar trabajador/periodo.
        val payrollPayments = try {
            val log = SeneSyncStore.readLog(this, SeneSyncStore.LOG_PAYROLL_PAYMENTS)
            val fromVentas = (0 until log.length()).mapNotNull { log.optJSONObject(it) }
                .mapNotNull { row ->
                    val period = row.optString("period")
                    if (period.isBlank()) return@mapNotNull null
                    Triple(row.optString("employeeId"), period, row.optLong("netCents", 0L))
                }
            val fromAdmin = OwnerPayrollStore.profiles(this).flatMap { profile ->
                OwnerPayrollStore.payrolls(this, profile.id)
                    .filter { it.status == "PAGADA" }
                    .map { payroll ->
                        Triple(
                            profile.id, payroll.period,
                            if (payroll.deliveredCents > 0L) payroll.deliveredCents
                            else payroll.netCents
                        )
                    }
            }
            Weekend.mergePayrollPayments(fromVentas, fromAdmin)
        } catch (_: Exception) {
            emptyList()
        }
        val cashSamples = try {
            SeneSyncStore.readCashSamples(this)
        } catch (_: Exception) {
            emptyList()
        }
        return WeekData(sales, supplierPayments, authorized, payrollPayments, cashSamples)
    }

    /**
     * Caja de la semana que se está viendo: la última muestra de saldo
     * hasta su sábado (para la semana en curso, hasta el inicio del
     * domingo: si el domingo ya hubo actividad de la semana nueva, esa
     * caja ya no es de la semana cerrada; auditoría 2026-12-07 L-7).
     * Si no hay muestra hasta el sábado, se usa el último saldo global
     * solo si es anterior al corte; si no hay ninguno, null y las
     * líneas 1 y 6 dicen "Sin datos todavía".
     */
    private fun cashForWeek(weeksBack: Int, weekPeriod: String, cashSamples: List<Pair<Long, Long>>): Pair<Long?, String?> {
        val cutoff = Weekend.dayStartMillis(Weekend.shiftDay(weekPeriod, 1))
        val sample = Weekend.lastCashBefore(cashSamples, cutoff)
        if (sample != null) return sample.second to Weekend.dayOf(sample.first)
        if (weeksBack == 0) {
            // B16: del último saldo también se guarda la fecha, para no
            // presentar un saldo de días atrás como la caja de hoy.
            val lastCashBalance = try {
                SeneSyncStore.lastCashBalance(this)
            } catch (_: Exception) {
                null
            }
            if (lastCashBalance != null && lastCashBalance.tsMillis < cutoff) {
                return lastCashBalance.cents to Weekend.dayOf(lastCashBalance.tsMillis)
            }
        }
        return null to null
    }

    // ---- Pantalla ----

    private fun render() {
        try {
            renderSummary()
        } catch (e: Exception) {
            // El resumen nunca debe cerrar la app en silencio: se muestra
            // el error en texto, con botón para volver.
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
                    text = "FIN DE SEMANA"; textSize = 25f
                    typeface = Typeface.create("sans-serif", Typeface.BOLD)
                    setTextColor(GREEN_DARK); setPadding(0, dp(7), 0, dp(5))
                })
                root.addView(TextView(this).apply {
                    text = "No se pudo abrir el resumen.\nError: " + (e.message ?: e.javaClass.simpleName)
                    textSize = 14f; setTextColor(SENE_TEXT); setPadding(0, dp(8), 0, dp(8))
                })
                addButton("VOLVER") { finish() }
                setContentView(ScrollView(this).apply { isFillViewport = true; clipToPadding = false; addView(root) })
            } catch (_: Exception) {
                finish()
            }
        }
    }

    private fun renderSummary() {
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
            text = "FIN DE SEMANA"; textSize = 25f
            typeface = Typeface.create("sans-serif", Typeface.BOLD)
            setTextColor(GREEN_DARK); setPadding(0, dp(7), 0, dp(5))
        })

        val payDay = businessPayDay()
        val now = System.currentTimeMillis()
        val data = loadData()
        val currentWeek = Weekend.weekPeriodFor(now, payDay)
        val earliest = Weekend.earliestWeekPeriod(
            data.sales, data.supplierPayments, data.authorized, data.payrollPayments, payDay,
            data.cashSamples
        )
        val maxWeeksBack = if (earliest.isEmpty()) 0 else Weekend.weeksBetween(earliest, currentWeek)
        if (weeksBack > maxWeeksBack) weeksBack = maxWeeksBack
        if (weeksBack < 0) weeksBack = 0
        val targetWeek = Weekend.shiftDay(currentWeek, -7 * weeksBack)
        val targetStart = Weekend.shiftDay(targetWeek, -6)

        // Flechas ← → para ir a fines de semana anteriores y volver.
        // La de adelante no pasa del fin de semana actual; la de atrás
        // llega hasta la semana más antigua con datos guardados.
        addWeekNav(
            label = "Semana del " + displayDate(targetStart) + " al " + displayDate(targetWeek),
            canBack = weeksBack < maxWeeksBack,
            canForward = weeksBack > 0,
            onBack = { weeksBack++; render() },
            onForward = { weeksBack--; render() }
        )

        if (weeksBack == 0 && !Weekend.isSunday(now)) {
            // Semana en curso, otro día que no es domingo: una de las
            // frases del dueño, al azar (comportamiento de siempre).
            root.addView(TextView(this).apply {
                text = Weekend.notSundayMessages.random(); textSize = 16f
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(GREEN_DARK); setPadding(0, dp(10), 0, dp(8))
            })
            addButton("VOLVER") { finish() }
            setContentView(ScrollView(this).apply { isFillViewport = true; clipToPadding = false; addView(root) })
            return
        }

        if (!Weekend.hasWeekData(
                targetWeek, data.sales, data.supplierPayments, data.authorized, data.payrollPayments, payDay,
                data.cashSamples
            )) {
            // De esa semana no hay ningún dato guardado: se dice claro,
            // sin inventar números. Las flechas siguen para ir a otra.
            root.addView(TextView(this).apply {
                text = "No hay datos guardados de esa semana."; textSize = 16f
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(GREEN_DARK); setPadding(0, dp(10), 0, dp(8))
            })
            addButton("VOLVER") { finish() }
            setContentView(ScrollView(this).apply { isFillViewport = true; clipToPadding = false; addView(root) })
            return
        }

        // Auditoría 2026-12-07 M12: si la semana empieza antes del dato
        // guardado más antiguo, los logs (tope de 500) pueden haber
        // perdido sus registros más viejos y las líneas Y/Z/V saldrían
        // menores sin indicación: se avisa en pantalla.
        val mayBePartial = Weekend.weekMayBePartial(
            targetWeek, data.sales, data.supplierPayments, data.authorized,
            data.payrollPayments, data.cashSamples, payDay,
            logCap = SeneSyncStore.KEEP_LOG, cashCap = SeneSyncStore.KEEP_CASH_SAMPLES
        ) || try {
            // M9: truncado ya anotado (p. ej. del tope viejo de 500) y
            // la semana empieza antes del dato guardado más viejo.
            val truncated = SeneSyncStore.logTruncated(this, SeneSyncStore.LOG_SALES) ||
                SeneSyncStore.logTruncated(this, SeneSyncStore.LOG_CASH) ||
                SeneSyncStore.logTruncated(this, SeneSyncStore.LOG_PAYROLL_PAYMENTS)
            val oldest = listOfNotNull(
                data.sales.minOfOrNull { Weekend.dayOf(it.first) },
                data.supplierPayments.minOfOrNull { Weekend.dayOf(it.first) },
                data.payrollPayments.minOfOrNull { Weekend.shiftDay(it.first, -6) }
            ).minOrNull()
            truncated && oldest != null && targetStart < oldest
        } catch (_: Exception) { false }
        if (mayBePartial) {
            root.addView(TextView(this).apply {
                text = "Aviso: esta semana puede estar incompleta — el historial guardado llegó a su tope y pudo perder registros viejos."
                textSize = 14f
                setTextColor(SENE_MUTED); setPadding(0, dp(10), 0, dp(8))
            })
        }

        val (cashCents, cashDate) = cashForWeek(weeksBack, targetWeek, data.cashSamples)
        val summary = Weekend.summarizeFor(
            weekPeriod = targetWeek,
            sales = data.sales,
            supplierPayments = data.supplierPayments,
            authorized = data.authorized,
            payrollPayments = data.payrollPayments,
            cashCents = cashCents,
            payDay = payDay,
            cashDate = cashDate
        )
        // Para una semana pasada, el día de referencia de la caja es su
        // sábado; para la semana en curso, hoy (como siempre).
        val cashReferenceDay = if (weeksBack == 0) Weekend.dayOf(now) else targetWeek
        // Las 6 líneas exactas del dueño, en su orden, con los montos reales.
        // B16: las líneas 1 y 6 usan la caja con su fecha (o "Sin datos
        // todavía"): un saldo de días atrás no se presenta como la caja de hoy.
        val lines = listOf(
            "En el total de tus cajas hoy que es fin de semana deberías tener " +
                cashAmountText(summary, cashReferenceDay),
            "En la semana ingresaron de todas tus cajas " + money(summary.weekSalesCents),
            "Pero se pagó a proveedores " + money(summary.weekSupplierCents),
            "En préstamos y consumos autorizaste " + money(summary.weekAuthorizedCents),
            "Pagaste de nóminas " + money(summary.weekPayrollCents),
            "Entonces deberías tener en total " + cashAmountText(summary, cashReferenceDay) +
                " para que te organices y pagues tus recibos como CFE, internet, etc. " +
                "No olvides ahorrar ni darte un gustito 😁"
        )
        addCard("RESUMEN DE LA SEMANA", lines.joinToString("\n\n"), SENE_TINT)
        addButton("VOLVER") { finish() }
        setContentView(ScrollView(this).apply { isFillViewport = true; clipToPadding = false; addView(root) })
    }

    /**
     * Fila de navegación entre fines de semana: flecha atrás, la semana
     * que se está viendo, flecha adelante. Las flechas son grandes y
     * obvias; la que no se puede usar se ve apagada y no hace nada.
     */
    private fun addWeekNav(
        label: String,
        canBack: Boolean,
        canForward: Boolean,
        onBack: () -> Unit,
        onForward: () -> Unit
    ) {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(4), 0, dp(10))
        }
        // Cada botón lleva su propio fondo: un mismo drawable no se
        // puede compartir entre dos vistas.
        val back = Button(this).apply {
            text = "←"; textSize = 24f; setTextColor(GREEN_DARK)
            background = android.graphics.drawable.GradientDrawable().apply {
                setColor(-1); cornerRadius = dp(14).toFloat(); setStroke(dp(1), SENE_BORDER)
            }
            isEnabled = canBack
            alpha = if (canBack) 1f else 0.35f
            setOnClickListener { onBack() }
        }
        val forward = Button(this).apply {
            text = "→"; textSize = 24f; setTextColor(GREEN_DARK)
            background = android.graphics.drawable.GradientDrawable().apply {
                setColor(-1); cornerRadius = dp(14).toFloat(); setStroke(dp(1), SENE_BORDER)
            }
            isEnabled = canForward
            alpha = if (canForward) 1f else 0.35f
            setOnClickListener { onForward() }
        }
        val labelView = TextView(this).apply {
            text = label; textSize = 13f; setTextColor(SENE_MUTED)
            gravity = Gravity.CENTER
        }
        row.addView(back, LinearLayout.LayoutParams(dp(64), -2))
        row.addView(labelView, LinearLayout.LayoutParams(0, -2, 1f).apply {
            leftMargin = dp(6); rightMargin = dp(6)
        })
        row.addView(forward, LinearLayout.LayoutParams(dp(64), -2))
        root.addView(row, LinearLayout.LayoutParams(-1, -2))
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
