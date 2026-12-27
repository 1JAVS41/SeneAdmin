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
 * - Flechas ← → (orden del dueño 2026-12-07): desde la pantalla se
 *   puede ir a fines de semana anteriores. Cada fin de semana pasado
 *   muestra su resumen con los datos reales de ESA semana; la semana
 *   en curso sigue con su regla (resumen solo el domingo). La flecha
 *   adelante no pasa del fin de semana actual; la de atrás llega hasta
 *   la semana más antigua con datos guardados (earliestWeekPeriod).
 *   La caja de una semana pasada es la última muestra de saldo con
 *   fecha hasta el sábado de esa semana (lastCashBefore); si no hay
 *   muestra, las líneas 1 y 6 dicen "Sin datos todavía", nunca se
 *   inventa un monto. Una semana sin ningún dato (hasWeekData) se
 *   muestra como "No hay datos de esa semana".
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
    ): WeekendSummary = summarizeFor(
        weekPeriod = weekPeriodFor(todayMillis, payDay),
        sales = sales,
        supplierPayments = supplierPayments,
        authorized = authorized,
        payrollPayments = payrollPayments,
        cashCents = lastCashCents,
        payDay = payDay,
        cashDate = lastCashDate
    )

    /**
     * Resumen de una semana dada por su `period` (sábado de pago que la
     * cierra). Misma cuenta que [summarize], pero la semana se elige
     * directo: es lo que usan las flechas para ver fines de semana
     * anteriores. `cashCents` es el saldo de caja de ESA semana (para
     * la semana en curso, el último conocido; para una pasada, la
     * última muestra hasta su sábado).
     */
    fun summarizeFor(
        weekPeriod: String,
        sales: List<Pair<Long, Long>>,
        supplierPayments: List<Pair<Long, Long>>,
        authorized: List<Pair<String, Long>>,
        payrollPayments: List<Pair<String, Long>>,
        cashCents: Long?,
        payDay: Int,
        cashDate: String? = null
    ): WeekendSummary {
        val weekStart = shiftDay(weekPeriod, -6)
        fun inWeek(day: String): Boolean = periodForDate(day, payDay) == weekPeriod
        return WeekendSummary(
            weekPeriod = weekPeriod,
            weekStart = weekStart,
            weekEnd = weekPeriod,
            totalCashCents = cashCents,
            cashDate = cashDate?.takeIf { it.length == 10 },
            weekSalesCents = sales.filter { inWeek(dayOf(it.first)) }.sumOf { it.second },
            weekSupplierCents = supplierPayments.filter { inWeek(dayOf(it.first)) }.sumOf { it.second },
            weekAuthorizedCents = authorized.filter { inWeek(it.first) }.sumOf { it.second },
            weekPayrollCents = payrollPayments.filter { it.first == weekPeriod }.sumOf { it.second }
        )
    }

    /**
     * La semana (period) más antigua con algún dato de actividad
     * (ventas, pagos a proveedor, préstamos/consumos autorizados,
     * nóminas pagadas o muestras de saldo de caja), o "" si no hay
     * ningún dato. La flecha atrás llega hasta aquí: más atrás no hay
     * nada guardado que mostrar. Una semana con solo saldo de caja
     * también cuenta (auditoría 2026-12-07 M11): sus líneas 1 y 6
     * sí tienen monto.
     */
    fun earliestWeekPeriod(
        sales: List<Pair<Long, Long>>,
        supplierPayments: List<Pair<Long, Long>>,
        authorized: List<Pair<String, Long>>,
        payrollPayments: List<Pair<String, Long>>,
        payDay: Int,
        cashSamples: List<Pair<Long, Long>> = emptyList()
    ): String {
        val periods = mutableListOf<String>()
        sales.forEach { periods += periodForDate(dayOf(it.first), payDay) }
        supplierPayments.forEach { periods += periodForDate(dayOf(it.first), payDay) }
        authorized.forEach { periods += periodForDate(it.first, payDay) }
        payrollPayments.forEach { if (it.first.length == 10) periods += it.first }
        cashSamples.forEach { periods += periodForDate(dayOf(it.first), payDay) }
        return periods.filter { it.isNotEmpty() }.minOrNull().orEmpty()
    }

    /** ¿Hay algún dato de actividad en esa semana? (ventas, proveedor,
     * autorizados, nómina o saldo de caja; auditoría 2026-12-07 M11). */
    fun hasWeekData(
        weekPeriod: String,
        sales: List<Pair<Long, Long>>,
        supplierPayments: List<Pair<Long, Long>>,
        authorized: List<Pair<String, Long>>,
        payrollPayments: List<Pair<String, Long>>,
        payDay: Int,
        cashSamples: List<Pair<Long, Long>> = emptyList()
    ): Boolean {
        fun inWeek(day: String): Boolean = periodForDate(day, payDay) == weekPeriod
        return sales.any { inWeek(dayOf(it.first)) } ||
            supplierPayments.any { inWeek(dayOf(it.first)) } ||
            authorized.any { inWeek(it.first) } ||
            payrollPayments.any { it.first == weekPeriod } ||
            cashSamples.any { inWeek(dayOf(it.first)) }
    }

    /**
     * ¿Puede estar incompleta la semana consultada? Los historiales
     * acotados (ventas, proveedor, nóminas, caja) guardan hasta su
     * tope; si una fuente está en el tope y la semana empieza antes
     * de su dato más viejo, sus sumas pueden salir menores.
     */
    fun weekMayBePartial(
        weekPeriod: String,
        sales: List<Pair<Long, Long>>,
        supplierPayments: List<Pair<Long, Long>>,
        authorized: List<Pair<String, Long>>,
        payrollPayments: List<Pair<String, Long>>,
        cashSamples: List<Pair<Long, Long>>,
        payDay: Int,
        // M9/M19: topes vigentes de cada historial acotado.
        logCap: Int = 5000,
        cashCap: Int = 5000
    ): Boolean {
        // M19 (auditoría 2026-12-27): antes se comparaba contra el
        // dato más viejo de TODAS las listas, así que casi nunca
        // avisaba. Ahora cada historial acotado se revisa por
        // separado: si está en su tope y su dato más viejo es
        // posterior al inicio de la semana, esa semana pudo perder
        // registros viejos de esa fuente. Sin llegar al tope, la
        // fuente está completa desde su inicio y no se avisa.
        val weekStart = shiftDay(weekPeriod, -6)
        fun cappedOldestAfterStart(days: List<String>, cap: Int): Boolean {
            if (days.size < cap) return false
            val oldest = days.minOrNull() ?: return false
            return weekStart < oldest
        }
        return cappedOldestAfterStart(sales.map { dayOf(it.first) }, logCap) ||
            cappedOldestAfterStart(supplierPayments.map { dayOf(it.first) }, logCap) ||
            cappedOldestAfterStart(
                payrollPayments.map { shiftDay(it.first, -6) }, logCap
            ) ||
            cappedOldestAfterStart(cashSamples.map { dayOf(it.first) }, cashCap)
    }

    /**
     * M22: nóminas pagadas para FIN DE SEMANA desde las dos fuentes
     * sin duplicar: confirmaciones NP de VENTAS y nóminas PAGADA en
     * SeneAdmin. Cada entrada es (trabajador, periodo, centavos); si
     * el mismo trabajador/periodo está en ambas (VENTAS pagó y aquí
     * se marcó), cuenta una sola vez.
     */
    fun mergePayrollPayments(
        fromVentas: List<Triple<String, String, Long>>,
        fromAdmin: List<Triple<String, String, Long>>
    ): List<Pair<String, Long>> {
        val byKey = linkedMapOf<Pair<String, String>, Long>()
        for ((worker, period, cents) in fromVentas) {
            if (period.length == 10) byKey.putIfAbsent(worker to period, cents)
        }
        for ((worker, period, cents) in fromAdmin) {
            if (period.length == 10) byKey.putIfAbsent(worker to period, cents)
        }
        return byKey.entries.map { it.key.second to it.value }
    }

    /** Semanas completas entre dos periodos (0 si son el mismo o si el orden va al revés). */
    fun weeksBetween(earlierPeriod: String, laterPeriod: String): Int {
        val fmt = SimpleDateFormat("yyyy-MM-dd", Locale.US).apply { isLenient = false }
        return try {
            val a = fmt.parse(earlierPeriod)?.time ?: return 0
            val b = fmt.parse(laterPeriod)?.time ?: return 0
            val days = Math.round((b - a).toDouble() / 86400000.0).toInt()
            if (days < 0) 0 else days / 7
        } catch (_: Exception) {
            0
        }
    }

    /** Milisegundos del inicio del día yyyy-MM-dd (medianoche local), o 0 si es inválido. */
    fun dayStartMillis(day: String): Long {
        return try {
            SimpleDateFormat("yyyy-MM-dd", Locale.US).apply { isLenient = false }.parse(day)?.time ?: 0L
        } catch (_: Exception) {
            0L
        }
    }

    /**
     * Última muestra de caja (ts, cents) con TS anterior a
     * `beforeMillis` — la de TS mayor, no la última de la lista — o
     * null si no hay ninguna antes. Para una semana pasada, el corte
     * es el inicio del domingo siguiente a su sábado.
     */
    fun lastCashBefore(samples: List<Pair<Long, Long>>, beforeMillis: Long): Pair<Long, Long>? =
        samples.filter { it.first in 1 until beforeMillis }.maxByOrNull { it.first }
}
