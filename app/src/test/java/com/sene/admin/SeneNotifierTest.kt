package com.sene.admin

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * Pruebas del texto de los avisos al dueño (orden del dueño 2026-12-03):
 * solo PR, CO, CC y AE tienen aviso, con el nombre y la cantidad reales
 * cuando se conocen, y en neutro cuando falta el dato. Nunca se muestra
 * "null". El texto es puro, sin Android: se prueba sin teléfono.
 */
class SeneNotifierTest {

    @Test
    fun loanWithNameAndAmount() {
        assertEquals(
            "Nueva solicitud de préstamo: Mónica pide \$500.00. Toca para autorizar.",
            SeneNotifier.notificationText("PR", "Mónica", "\$500.00")
        )
    }

    @Test
    fun consumptionWithNameAndAmount() {
        assertEquals(
            "Nueva solicitud de consumo: Mónica pide \$120.50. Toca para autorizar.",
            SeneNotifier.notificationText("CO", "Mónica", "\$120.50")
        )
    }

    @Test
    fun loanWithoutNameStaysNeutral() {
        assertEquals(
            "Nueva solicitud de préstamo: \$500.00. Toca para autorizar.",
            SeneNotifier.notificationText("PR", null, "\$500.00")
        )
    }

    @Test
    fun loanWithoutAmountStaysNeutral() {
        assertEquals(
            "Nueva solicitud de préstamo de Mónica. Toca para autorizar.",
            SeneNotifier.notificationText("PR", "Mónica", null)
        )
    }

    @Test
    fun loanWithoutNameOrAmount() {
        assertEquals(
            "Nueva solicitud de préstamo. Toca para autorizar.",
            SeneNotifier.notificationText("PR", null, null)
        )
    }

    @Test
    fun shiftClosedWithAmount() {
        assertEquals(
            "Turno cerrado: la caja quedó en \$1,250.00.",
            SeneNotifier.notificationText("CC", null, "\$1,250.00")
        )
    }

    @Test
    fun shiftClosedWithoutAmount() {
        assertEquals(
            "Turno cerrado.",
            SeneNotifier.notificationText("CC", null, null)
        )
    }

    @Test
    fun shiftStartedWithName() {
        assertEquals(
            "Mónica inició su turno.",
            SeneNotifier.notificationText("AE", "Mónica", null)
        )
    }

    @Test
    fun shiftStartedWithoutNameStaysNeutral() {
        assertEquals(
            "Un trabajador inició su turno.",
            SeneNotifier.notificationText("AE", null, null)
        )
    }

    @Test
    fun otherTypesHaveNoNotice() {
        assertNull(SeneNotifier.notificationText("V", "Mónica", "\$100.00"))
        assertNull(SeneNotifier.notificationText("CA", null, null))
        assertNull(SeneNotifier.notificationText("AS", "Mónica", null))
        assertNull(SeneNotifier.notificationText("TR", "Mónica", null))
    }
}
