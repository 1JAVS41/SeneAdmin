package com.sene.admin

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Locale

/**
 * Pruebas del fin de semana (orden del dueño 2026-12-03).
 * Kotlin puro: no necesita teléfono ni servidor.
 *
 * La semana de ejemplo termina el sábado 2026-12-05 (domingo 2026-11-29
 * a sábado 2026-12-05) y el resumen se ve el domingo 2026-12-06.
 */
class WeekendSummaryTest {

    private fun ts(text: String): Long =
        SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US).apply { isLenient = false }.parse(text)!!.time

    @Test
    fun isSunday() {
        assertTrue(Weekend.isSunday(ts("2026-12-06 10:00")))
        assertFalse(Weekend.isSunday(ts("2026-12-05 10:00")))
        assertFalse(Weekend.isSunday(ts("2026-12-07 10:00")))
    }

    @Test
    fun payDayNumber() {
        assertEquals(Calendar.SATURDAY, Weekend.payDayNumber("sábado"))
        assertEquals(Calendar.SATURDAY, Weekend.payDayNumber("sabado"))
        assertEquals(Calendar.SUNDAY, Weekend.payDayNumber("domingo"))
        assertEquals(Calendar.MONDAY, Weekend.payDayNumber("lunes"))
        assertEquals(Calendar.SATURDAY, Weekend.payDayNumber(""))
        assertEquals(Calendar.SATURDAY, Weekend.payDayNumber("x"))
    }

    @Test
    fun periodForDate() {
        // Miércoles 02/12 pertenece a la semana que cierra el sábado 05/12.
        assertEquals("2026-12-05", Weekend.periodForDate("2026-12-02", Calendar.SATURDAY))
        // El sábado es su propio cierre.
        assertEquals("2026-12-05", Weekend.periodForDate("2026-12-05", Calendar.SATURDAY))
        // El domingo ya es de la semana siguiente.
        assertEquals("2026-12-12", Weekend.periodForDate("2026-12-06", Calendar.SATURDAY))
        assertEquals("", Weekend.periodForDate("no-es-fecha", Calendar.SATURDAY))
    }

    @Test
    fun weekPeriodFor() {
        // Domingo 06/12: la semana que acaba de terminar cierra el sábado 05/12.
        assertEquals("2026-12-05", Weekend.weekPeriodFor(ts("2026-12-06 10:00"), Calendar.SATURDAY))
        // El mismo sábado: cierra ese sábado.
        assertEquals("2026-12-05", Weekend.weekPeriodFor(ts("2026-12-05 18:00"), Calendar.SATURDAY))
        // Lunes 07/12: sigue siendo la semana que cerró el 05/12.
        assertEquals("2026-12-05", Weekend.weekPeriodFor(ts("2026-12-07 10:00"), Calendar.SATURDAY))
    }

    @Test
    fun weekStartFor() {
        // Semana domingo-sábado: el sábado 2026-12-05 menos 6 días es
        // el domingo 2026-11-29, inicio de esa semana.
        assertEquals("2026-11-29", Weekend.shiftDay("2026-12-05", -6))
    }

    @Test
    fun summarizeWeek() {
        val sales = listOf(
            ts("2026-11-30 10:00") to 10000L,
            ts("2026-12-02 12:00") to 5000L,
            ts("2026-12-05 16:00") to 2500L,
            // Domingo siguiente: ya es otra semana, no cuenta.
            ts("2026-12-06 10:00") to 99900L
        )
        val supplierPayments = listOf(
            ts("2026-12-01 11:00") to 2000L,
            ts("2026-12-06 11:00") to 500L
        )
        val authorized = listOf(
            // Fecha efectiva del descuento: dentro de la semana.
            "2026-12-03" to 3000L,
            // Semana anterior: no cuenta.
            "2026-11-28" to 700L,
            // Semana siguiente: no cuenta.
            "2026-12-06" to 800L
        )
        val payrollPayments = listOf(
            "2026-12-05" to 20000L,
            // Nómina de la semana anterior: no cuenta.
            "2026-11-28" to 9900L
        )
        val summary = Weekend.summarize(
            sales = sales,
            supplierPayments = supplierPayments,
            authorized = authorized,
            payrollPayments = payrollPayments,
            lastCashCents = 5432400L,
            payDay = Calendar.SATURDAY,
            todayMillis = ts("2026-12-06 10:00")
        )
        assertEquals("2026-12-05", summary.weekPeriod)
        assertEquals("2026-11-29", summary.weekStart)
        assertEquals("2026-12-05", summary.weekEnd)
        assertEquals(5432400L, summary.totalCashCents)
        assertEquals(17500L, summary.weekSalesCents)
        assertEquals(2000L, summary.weekSupplierCents)
        assertEquals(3000L, summary.weekAuthorizedCents)
        assertEquals(20000L, summary.weekPayrollCents)
    }

    @Test
    fun summarizeWithoutCashData() {
        val summary = Weekend.summarize(
            sales = emptyList(),
            supplierPayments = emptyList(),
            authorized = emptyList(),
            payrollPayments = emptyList(),
            lastCashCents = null,
            payDay = Calendar.SATURDAY,
            todayMillis = ts("2026-12-06 10:00")
        )
        assertNull(summary.totalCashCents)
        assertEquals(0L, summary.weekSalesCents)
        assertEquals(0L, summary.weekSupplierCents)
        assertEquals(0L, summary.weekAuthorizedCents)
        assertEquals(0L, summary.weekPayrollCents)
    }

    @Test
    fun summarizeForPastWeek() {
        // Flechas (2026-12-07): la semana que cerró el sábado 28/11,
        // vista después, solo cuenta lo de ESA semana.
        val sales = listOf(
            ts("2026-11-24 10:00") to 4000L,
            ts("2026-11-28 16:00") to 1500L,
            // Semana siguiente: no cuenta.
            ts("2026-12-02 12:00") to 99900L
        )
        val supplierPayments = listOf(
            ts("2026-11-25 11:00") to 1000L,
            ts("2026-12-01 11:00") to 500L
        )
        val authorized = listOf(
            "2026-11-26" to 2000L,
            "2026-12-03" to 800L
        )
        val payrollPayments = listOf(
            "2026-11-28" to 15000L,
            "2026-12-05" to 20000L
        )
        val summary = Weekend.summarizeFor(
            weekPeriod = "2026-11-28",
            sales = sales,
            supplierPayments = supplierPayments,
            authorized = authorized,
            payrollPayments = payrollPayments,
            cashCents = 100000L,
            payDay = Calendar.SATURDAY,
            cashDate = "2026-11-28"
        )
        assertEquals("2026-11-28", summary.weekPeriod)
        assertEquals("2026-11-22", summary.weekStart)
        assertEquals("2026-11-28", summary.weekEnd)
        assertEquals(100000L, summary.totalCashCents)
        assertEquals("2026-11-28", summary.cashDate)
        assertEquals(5500L, summary.weekSalesCents)
        assertEquals(1000L, summary.weekSupplierCents)
        assertEquals(2000L, summary.weekAuthorizedCents)
        assertEquals(15000L, summary.weekPayrollCents)
    }

    @Test
    fun earliestWeekPeriod() {
        val sales = listOf(
            ts("2026-11-24 10:00") to 4000L,
            ts("2026-12-02 12:00") to 5000L
        )
        assertEquals(
            "2026-11-28",
            Weekend.earliestWeekPeriod(
                sales, emptyList(), emptyList(), emptyList(), Calendar.SATURDAY
            )
        )
        // Sin ningún dato, no hay semana a la que ir.
        assertEquals(
            "",
            Weekend.earliestWeekPeriod(
                emptyList(), emptyList(), emptyList(), emptyList(), Calendar.SATURDAY
            )
        )
        // La nómina pagada también marca semana (su period ya es sábado).
        assertEquals(
            "2026-11-21",
            Weekend.earliestWeekPeriod(
                sales, emptyList(), emptyList(),
                listOf("2026-11-21" to 10000L), Calendar.SATURDAY
            )
        )
    }

    @Test
    fun hasWeekData() {
        val sales = listOf(ts("2026-11-24 10:00") to 4000L)
        assertTrue(
            Weekend.hasWeekData(
                "2026-11-28", sales, emptyList(), emptyList(), emptyList(), Calendar.SATURDAY
            )
        )
        // Semana de en medio sin nada: no hay datos que mostrar.
        assertFalse(
            Weekend.hasWeekData(
                "2026-12-05", sales, emptyList(), emptyList(), emptyList(), Calendar.SATURDAY
            )
        )
        assertFalse(
            Weekend.hasWeekData(
                "2026-12-05", emptyList(), emptyList(), emptyList(), emptyList(), Calendar.SATURDAY
            )
        )
    }

    @Test
    fun weeksBetween() {
        assertEquals(0, Weekend.weeksBetween("2026-12-05", "2026-12-05"))
        assertEquals(1, Weekend.weeksBetween("2026-11-28", "2026-12-05"))
        assertEquals(2, Weekend.weeksBetween("2026-11-21", "2026-12-05"))
        assertEquals(0, Weekend.weeksBetween("2026-12-05", "2026-11-28"))
        assertEquals(0, Weekend.weeksBetween("no-es-fecha", "2026-12-05"))
    }

    @Test
    fun lastCashBefore() {
        val samples = listOf(
            ts("2026-11-26 18:00") to 100000L,
            ts("2026-11-28 17:00") to 120000L,
            ts("2026-12-03 18:00") to 130000L
        )
        // Corte al inicio del domingo 29/11: la última hasta el sábado 28/11.
        assertEquals(
            ts("2026-11-28 17:00") to 120000L,
            Weekend.lastCashBefore(samples, Weekend.dayStartMillis("2026-11-29"))
        )
        // Corte antes de todo: no hay muestra.
        assertNull(Weekend.lastCashBefore(samples, Weekend.dayStartMillis("2026-11-20")))
        assertNull(Weekend.lastCashBefore(emptyList(), Weekend.dayStartMillis("2026-11-29")))
        // Aunque vengan desordenadas, se toma la de TS mayor antes del corte.
        val shuffled = listOf(
            ts("2026-12-03 18:00") to 130000L,
            ts("2026-11-28 17:00") to 120000L
        )
        assertEquals(
            ts("2026-11-28 17:00") to 120000L,
            Weekend.lastCashBefore(shuffled, Weekend.dayStartMillis("2026-11-29"))
        )
    }

    @Test
    fun dayStartMillis() {
        assertEquals(ts("2026-11-29 00:00"), Weekend.dayStartMillis("2026-11-29"))
        assertEquals(0L, Weekend.dayStartMillis("no-es-fecha"))
    }

    @Test
    fun notSundayMessages() {
        // Las 3 listas del dueño (18 frases): primera, segunda y tercera tanda.
        val expected = listOf(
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
        assertEquals(18, Weekend.notSundayMessages.size)
        assertEquals(expected, Weekend.notSundayMessages)
        assertEquals(Weekend.notSundayMessages[0], Weekend.notSundayMessage(0))
        assertEquals(Weekend.notSundayMessages[17], Weekend.notSundayMessage(17))
        assertEquals(Weekend.notSundayMessages[0], Weekend.notSundayMessage(18))
    }
}
