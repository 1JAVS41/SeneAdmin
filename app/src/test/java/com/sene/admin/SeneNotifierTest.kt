package com.sene.admin

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import java.util.Calendar
import java.util.TimeZone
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

    // B21 (auditoría 2026-12-27): hora del evento, texto público y
    // límite de la tarjeta. Todo puro, sin Android.

    @Test
    fun eventTimeIsAppendedWhenKnown() {
        assertEquals(
            "Nueva solicitud de préstamo: Mónica pide \$500.00. Toca para autorizar. Evento: 27 dic, 9:05 a. m.",
            SeneNotifier.notificationText("PR", "Mónica", "\$500.00", null, null, "27 dic, 9:05 a. m.")
        )
        // Sin punto final en la hora, se agrega uno solo.
        assertEquals(
            "Nueva solicitud de préstamo: Mónica pide \$500.00. Toca para autorizar. Evento: 27 dic, 9:05.",
            SeneNotifier.notificationText("PR", "Mónica", "\$500.00", null, null, "27 dic, 9:05")
        )
    }

    @Test
    fun eventTimeFormatWithFixedZone() {
        val tz = TimeZone.getTimeZone("America/Mexico_City")
        val cal = Calendar.getInstance(tz).apply {
            set(2026, Calendar.DECEMBER, 27, 9, 5, 0)
            set(Calendar.MILLISECOND, 0)
        }
        val text = SeneNotifier.formatEventTime(cal.timeInMillis, tz)
        assertTrue(text != null && text.startsWith("27 dic") && text.contains("9:05"))
        assertNull(SeneNotifier.formatEventTime(0L, tz))
    }

    @Test
    fun publicTextHasNoNameOrAmount() {
        assertEquals("Nueva solicitud pendiente. Toca para revisar.", SeneNotifier.publicNotificationText("PR"))
        assertEquals("Nueva solicitud pendiente. Toca para revisar.", SeneNotifier.publicNotificationText("CO"))
        assertEquals("Turno cerrado.", SeneNotifier.publicNotificationText("CC"))
        assertEquals("Inicio de turno registrado.", SeneNotifier.publicNotificationText("AE"))
        assertNull(SeneNotifier.publicNotificationText("V"))
    }

    @Test
    fun visiblePendingNoticesKeepsMostRecentTen() {
        val list = (1..15).map { SeneNotifier.PendingNotice("id$it", "PR", "aviso $it", it.toLong()) }
        val visible = SeneNotifier.visiblePendingNotices(list)
        assertEquals(10, visible.size)
        assertEquals("id6", visible.first().id)
        assertEquals("id15", visible.last().id)
        assertEquals(3, SeneNotifier.visiblePendingNotices(list, 3).size)
        assertTrue(SeneNotifier.visiblePendingNotices(emptyList()).isEmpty())
    }
}
