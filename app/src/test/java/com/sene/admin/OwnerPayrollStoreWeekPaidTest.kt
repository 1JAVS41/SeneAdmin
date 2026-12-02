package com.sene.admin

import org.junit.Assert.assertEquals
import org.junit.Test
import java.util.Calendar

/**
 * Pruebas de la regla "semana ya pagada" al autorizar un préstamo o un
 * consumo (decisión del dueño 2026-12-02 01:49 CST: "No permite hasta el
 * siguiente ciclo"; consumos con la misma regla desde 2026-12-02
 * 11:09 CST).
 *
 * Solo la parte pura ([OwnerPayrollStore.requestWeekPaidStatus]): la
 * decisión completa ([OwnerPayrollStore.decideLocalRequest])
 * necesita Context y queda para prueba en el teléfono, igual que la
 * revisión de caja (§10). Día de pago sábado (Calendar.SATURDAY = 7),
 * como en SENE. Diciembre de 2026: el miércoles 02/12 pertenece a la
 * semana que se paga el sábado 05/12; el domingo 06/12 ya es la semana
 * siguiente (se paga el sábado 12/12).
 */
class OwnerPayrollStoreWeekPaidTest {

    private val saturday = Calendar.SATURDAY

    @Test
    fun paidWeekInCurrentWeekBlocksAuthorization() {
        // Préstamo del miércoles 02/12/2026, semana que se paga el
        // sábado 05/12/2026; hoy viernes 04/12/2026, misma semana.
        assertEquals(
            OwnerPayrollStore.RequestWeekPaidStatus.PAID_CURRENT_WEEK,
            OwnerPayrollStore.requestWeekPaidStatus(listOf("2026-12-05"), "2026-12-02", saturday, "2026-12-04")
        )
    }

    @Test
    fun paidWeekOnPaydayStillBlocksAuthorization() {
        // Hoy es el mismo sábado de pago: todavía es esa semana.
        assertEquals(
            OwnerPayrollStore.RequestWeekPaidStatus.PAID_CURRENT_WEEK,
            OwnerPayrollStore.requestWeekPaidStatus(listOf("2026-12-05"), "2026-12-02", saturday, "2026-12-05")
        )
    }

    @Test
    fun paidWeekInNextCycleAllowsAuthorization() {
        // Hoy lunes 07/12/2026: ya es el ciclo siguiente, sí se puede.
        assertEquals(
            OwnerPayrollStore.RequestWeekPaidStatus.PAID_EARLIER_WEEK,
            OwnerPayrollStore.requestWeekPaidStatus(listOf("2026-12-05"), "2026-12-02", saturday, "2026-12-07")
        )
    }

    @Test
    fun unpaidWeekAllowsAuthorization() {
        // Sin nómina pagada de esa semana: no hay bloqueo.
        assertEquals(
            OwnerPayrollStore.RequestWeekPaidStatus.NOT_PAID,
            OwnerPayrollStore.requestWeekPaidStatus(emptyList(), "2026-12-02", saturday, "2026-12-04")
        )
    }

    @Test
    fun paidWeekOfAnotherWeekDoesNotBlock() {
        // Pagada la semana anterior (sábado 28/11), no la de este préstamo.
        assertEquals(
            OwnerPayrollStore.RequestWeekPaidStatus.NOT_PAID,
            OwnerPayrollStore.requestWeekPaidStatus(listOf("2026-11-28"), "2026-12-02", saturday, "2026-12-04")
        )
    }

    @Test
    fun requestFromNewWeekIsNotBlockedByPaidOldWeek() {
        // Préstamo del domingo 06/12/2026 (semana nueva, se paga el
        // 12/12): que la semana anterior esté pagada no lo bloquea.
        assertEquals(
            OwnerPayrollStore.RequestWeekPaidStatus.NOT_PAID,
            OwnerPayrollStore.requestWeekPaidStatus(listOf("2026-12-05"), "2026-12-06", saturday, "2026-12-07")
        )
    }

    @Test
    fun invalidRequestDateDoesNotBlock() {
        // Fecha que no es fecha: no se inventa una semana, no bloquea.
        assertEquals(
            OwnerPayrollStore.RequestWeekPaidStatus.NOT_PAID,
            OwnerPayrollStore.requestWeekPaidStatus(listOf("2026-12-05"), "no-es-fecha", saturday, "2026-12-04")
        )
    }
}
