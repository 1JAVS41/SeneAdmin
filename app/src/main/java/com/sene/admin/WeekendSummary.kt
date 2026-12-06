package com.sene.admin

import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale

/**
 * Fin de semana (orden del dueño 2026-12-03): resumen de la semana de
 * nómina que acaba de terminar, para organizar el pago de la nómina y
 * los recibos. Se muestra el domingo.
 *
 * Lógica pura, sin teléfono: las pruebas (WeekendSummaryTest) la cubren
 * sin Android. Solo datos recibidos de SENE VENTAS; nunca se inventa nada.
 *
 * Reglas (aprobadas por el dueño):
 * - La semana es la semana de nómina del código de nómina: 7 días que
 *   terminan en el día de pago (sábado en SENE). El `period` de una
 *   fecha es el día de pago que cierra su semana (igual que
 *   OwnerPayrollStore.periodForDate).
 * - El resumen se ve el domingo, sobre la semana que terminó ayer
 *   (sábado): weekPeriod = el sábado que acaba de pasar, weekStart =
 *   6 días antes (domingo, primer día de la semana de nómina).
 * - X (total de tus cajas hoy) y T (deberías tener en total) son el
 *   mismo valor: el último saldo de caja conocido (campo CAJ). Las
 *   líneas del medio explican los movimientos de la semana. Si nunca
 *   llegó dato de caja, X y T son null (la pantalla dice "Sin datos
 *   todavía", no inventa $0.00).
 * - Y = ventas (eventos V) de la semana, todas las cajas.
 * - Z = pagos a proveedor (eventos PAG) de la semana.
 * - W = préstamos y consumos AUTORIZADOS de la semana. Se toma la
 *   fecha del movimiento aprobado (ApprovedMovement.date): es la fecha
 *   efectiva del descuento — la de la solicitud, o la de hoy cuando se
 *   autorizó tarde en el ciclo siguiente — así el monto cae en la
 *   semana de la nómina donde se descuenta.
 * - V = nóminas pagadas (confirmaciones NP) de la semana: se toma su
 *   `period` (la semana de nómina que se pagó).
 * - El botón FIN DE SEMANA siempre está visible; el resumen solo se
 *   muestra el domingo. Otro día, la pantalla muestra una de las 18
 *   frases del dueño, al azar (notSundayMessages).
 */
data class WeekendSummary(
    /** yyyy-MM-dd del sábado de pago que cierra la semana. */
    val weekPeriod: String,
    /** yyyy-MM-dd del primer día de la semana (domingo, 6 días antes del sábado). */
    val weekStart: String,
    /** yyyy-MM-dd del último día de la semana (= weekPeriod, sábado). */
    val weekEnd: String,
    /** Último saldo de caja conocido, o null si nunca llegó ninguno. */
    val totalCashCents: Long?,
    /** Fecha (yyyy-MM-dd) del último saldo de caja, o null si nunca llegó ninguno (B16). */
    val cashDate: String?,
    /** Ventas de la semana (Y). */
    val weekSalesCents: Long,
    /** Pagos a proveedor de la semana (Z). */
    val weekSupplierCents: Long,
    /** Préstamos y consumos autorizados de la semana (W). */
    val weekAuthorizedCents: Long,
    /** Nóminas pagadas de la semana (V). */
    val weekPayrollCents: Long
)

object Weekend {

    /** Frases del dueño para cuando se toca el botón otro día que no es domingo. */
    val notSundayMessages: List<String> = listOf(
        "Tranquilo, patrón, el domingo llega el resumen. La semana todavía se está contando. 😁",
        "¡Aguanta! El domingo te digo cómo quedó la semana. Todavía falta para el fin de semana.",
        "Paciencia, que el domingo viene con las cuentas claras. Sigue vendiendo. 💪",
        "El resumen se cocina el domingo. Vuelve ese día y te lo sirvo completo. 😄",
        "Todavía no es domingo, patrón. El dinero sigue entrando, el resumen te espera.",
        "Calma, que el domingo te muestro todo: lo que entró, lo que salió y lo que te quedó. 🙌",
        "El domingo es el día de las cuentas, patrón. Hoy toca vender. 😄",
        "¡No te adelantes! El resumen se abre el domingo, como la caja fuerte. 🔒",
        "La semana todavía no termina de contarse. El domingo te doy el total completo. 😁",
        "Paciencia de patrón: el domingo te enseño los números y tú decides en qué te das el gustito. 💰",
        "Hoy la caja sigue trabajando. El domingo paramos, contamos y celebramos. 🎉",
        "El resumen está en el horno y sale el domingo. Mientras tanto, a vender se ha dicho. 💪",
        "Domingo, patrón, domingo. Ese día las cuentas se sientan solas en la mesa. 😁",
        "La semana aún no cierra, pero tu negocio no para. El domingo te doy el resumen con moño. 🎁",
        "¡Eh, tranquilo! El domingo te cuento todo, con pelos y señales. Hoy solo vende. 😄",
        "El resumen del fin de semana es como el pozole: se sirve el domingo. 🌶️",
        "Aguanta hasta el domingo, que ahí viene el desglose con todo y tu gustito. 💪",
        "Hoy no es domingo, pero el dinero sí está entrando. El domingo hacemos cuentas y celebramos. 🎉"
    )

    /** Una de las frases de otro día, por índice (el índice se toma al azar). */
    fun notSundayMessage(index: Int): String =
        notSundayMessages[(index % notSundayMessages.size + notSundayMessages.size) % notSundayMessages.size]

    /** ¿El instante dado cae en domingo? (día local del teléfono). */
    fun isSunday(nowMillis: Long): Boolean =
        Calendar.getInstance().apply { timeInMillis = nowMillis }.get(Calendar.DAY_OF_WEEK) == Calendar.SUNDAY

    /**
     * Día de pago (nombre en español) a número de Calendar. Misma
     * correspondencia que OwnerPayrollStore (payDayNumber); sin día
     * válido, sábado (el día de pago de SENE).
     */
    fun payDayNumber(value: String): Int = when (value.trim().lowercase(Locale("es", "MX"))) {
        "domingo" -> Calendar.SUNDAY
        "lunes" -> Calendar.MONDAY
        "martes" -> Calendar.TUESDAY
        "miércoles", "miercoles" -> Calendar.WEDNESDAY
        "jueves" -> Calendar.THURSDAY
        "viernes" -> Calendar.FRIDAY
        "sábado", "sabado" -> Calendar.SATURDAY
        else -> Calendar.SATURDAY
    }

    /** Día `yyyy-MM-dd` (zona horaria local) a partir de milisegundos epoch. */
    fun dayOf(tsMillis: Long): String =
        SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date(tsMillis))

    /** El día yyyy-MM-dd movido deltaDays días. */
    fun shiftDay(day: String, deltaDays: Int): String {
        return try {
            val parsed = SimpleDateFormat("yyyy-MM-dd", Locale.US).apply { isLenient = false }.parse(day)
                ?: return day
            val cal = Calendar.getInstance().apply { time = parsed; add(Calendar.DAY_OF_YEAR, deltaDays) }
            SimpleDateFormat("yyyy-MM-dd", Locale.US).format(cal.time)
        } catch (_: Exception) {
            day
        }
    }

    /**
     * `period` de una fecha: el día de pago que cierra su semana (misma
     * fórmula que OwnerPayrollStore.periodForDate). Fecha inválida: "".
     */
    fun periodForDate(value: String, payDay: Int): String {
        val date = try {
            SimpleDateFormat("yyyy-MM-dd", Locale.US).apply { isLenient = false }.parse(value)
        } catch (_: Exception) {
            null
        } ?: return ""
        val cal = Calendar.getInstance().apply { time = date }
        val delta = (payDay - cal.get(Calendar.DAY_OF_WEEK) + 7) % 7
        cal.add(Calendar.DAY_OF_YEAR, delta)
        return SimpleDateFormat("yyyy-MM-dd", Locale.US).format(cal.time)
    }

    /**
     * El `period` de la semana que acaba de terminar, vista desde hoy:
     * el día de pago más reciente (incluido hoy si hoy es día de pago).
     * El resumen se ve el domingo, así que con día de pago sábado es
     * el sábado de ayer.
     */
    fun weekPeriodFor(todayMillis: Long, payDay: Int): String {
        val cal = Calendar.getInstance().apply { timeInMillis = todayMillis }
        val daysSince = (cal.get(Calendar.DAY_OF_WEEK) - payDay + 7) % 7
        cal.add(Calendar.DAY_OF_YEAR, -daysSince)
        return SimpleDateFormat("yyyy-MM-dd", Locale.US).format(cal.time)
    }

    /** Resumen de fin de semana para la semana que acaba de terminar. */
    fun summarize(
        sales: List<Pair<Long, Long>>,
        supplierPayments: List<Pair<Long, Long>>,
        authorized: List<Pair<String, Long>>,
        payrollPayments: List<Pair<String, Long>>,
        lastCashCents: Long?,
        payDay: Int,
        todayMillis: Long,
        lastCashDate: String? = null
    ): WeekendSummary {
        val weekPeriod = weekPeriodFor(todayMillis, payDay)
        val weekStart = shiftDay(weekPeriod, -6)
        fun inWeek(day: String): Boolean = periodForDate(day, payDay) == weekPeriod
        return WeekendSummary(
            weekPeriod = weekPeriod,
            weekStart = weekStart,
            weekEnd = weekPeriod,
            totalCashCents = lastCashCents,
            cashDate = lastCashDate?.takeIf { it.length == 10 },
            weekSalesCents = sales.filter { inWeek(dayOf(it.first)) }.sumOf { it.second },
            weekSupplierCents = supplierPayments.filter { inWeek(dayOf(it.first)) }.sumOf { it.second },
            weekAuthorizedCents = authorized.filter { inWeek(it.first) }.sumOf { it.second },
            weekPayrollCents = payrollPayments.filter { it.first == weekPeriod }.sumOf { it.second }
        )
    }
}
