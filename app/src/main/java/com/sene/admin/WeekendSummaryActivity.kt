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
 * el sábado de pago). Otro día, la pantalla muestra una de las 6 frases
 * del dueño, al azar, pidiendo esperar al domingo.
 *
 * Solo datos recibidos de SENE VENTAS; nunca se inventa nada. Si nunca
 * llegó dato de caja, las líneas 1 y 6 dicen "Sin datos todavía" en
 * lugar del monto (no se inventa $0.00).
 */
class WeekendSummaryActivity : Activity() {

    private lateinit var root: LinearLayout

    private fun dp(value: Int) = (value * resources.displayMetrics.density + 0.5f).toInt()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        render()
    }

    private fun money(cents: Long): String = OwnerPayrollStore.money(cents)

    /** Monto con formato, o "Sin datos todavía" si nunca llegó el dato. */
    private fun amountOrNoData(cents: Long?): String =
        if (cents != null) money(cents) else "Sin datos todavía"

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

    private fun loadSummary(): WeekendSummary {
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
        val payrollPayments = try {
            val log = SeneSyncStore.readLog(this, SeneSyncStore.LOG_PAYROLL_PAYMENTS)
            (0 until log.length()).mapNotNull { log.optJSONObject(it) }.mapNotNull { row ->
                val period = row.optString("period")
                if (period.isBlank()) return@mapNotNull null
                period to row.optLong("netCents", 0L)
            }
        } catch (_: Exception) {
            emptyList()
        }
        val lastCash = try {
            SeneSyncStore.lastCashBalance(this)?.cents
        } catch (_: Exception) {
            null
        }
        return Weekend.summarize(
            sales = sales,
            supplierPayments = supplierPayments,
            authorized = authorized,
            payrollPayments = payrollPayments,
            lastCashCents = lastCash,
            payDay = businessPayDay(),
            todayMillis = System.currentTimeMillis()
        )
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

        if (!Weekend.isSunday(System.currentTimeMillis())) {
            // Otro día que no es domingo: una de las frases del dueño, al azar.
            root.addView(TextView(this).apply {
                text = Weekend.notSundayMessages.random(); textSize = 16f
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(GREEN_DARK); setPadding(0, dp(10), 0, dp(8))
            })
            addButton("VOLVER") { finish() }
            setContentView(ScrollView(this).apply { isFillViewport = true; clipToPadding = false; addView(root) })
            return
        }

        val summary = loadSummary()
        root.addView(TextView(this).apply {
            text = "Semana del " + displayDate(summary.weekStart) + " al " + displayDate(summary.weekEnd)
            textSize = 13f; setTextColor(SENE_MUTED); setPadding(0, 0, 0, dp(10))
        })
        // Las 6 líneas exactas del dueño, en su orden, con los montos reales.
        val lines = listOf(
            "En el total de tus cajas hoy que es fin de semana deberías tener " +
                amountOrNoData(summary.totalCashCents),
            "En la semana ingresaron de todas tus cajas " + money(summary.weekSalesCents),
            "Pero se pagó a proveedores " + money(summary.weekSupplierCents),
            "En préstamos y consumos autorizaste " + money(summary.weekAuthorizedCents),
            "Pagaste de nóminas " + money(summary.weekPayrollCents),
            "Entonces deberías tener en total " + amountOrNoData(summary.totalCashCents) +
                " para que te organices y pagues tus recibos como CFE, internet, etc. " +
                "No olvides ahorrar ni darte un gustito 😁"
        )
        addCard("RESUMEN DE LA SEMANA", lines.joinToString("\n\n"), SENE_TINT)
        addButton("VOLVER") { finish() }
        setContentView(ScrollView(this).apply { isFillViewport = true; clipToPadding = false; addView(root) })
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
