package com.sene.admin

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.text.SimpleDateFormat
import java.util.Locale

/**
 * Pruebas de la caja por fecha (orden del dueño 2026-12-03).
 * Kotlin puro: no necesita teléfono ni servidor.
 */
class CashDaySummaryTest {

    private fun ts(text: String): Long =
        SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US).apply { isLenient = false }.parse(text)!!.time

    private fun open(id: String, shift: String, at: String, initialCents: Long) =
        CashRecord(id, "CA", shift, ts(at), initialCents = initialCents)

    private fun close(id: String, shift: String, at: String, expectedCents: Long, countedCents: Long? = null) =
        CashRecord(
            id, "CC", shift, ts(at), expectedCents = expectedCents,
            countedCents = countedCents,
            differenceCents = countedCents?.let { it - expectedCents }
        )

    private fun sample(at: String, cents: Long) = CashSample(ts(at), cents)

    @Test
    fun dayWithOpenAndClose() {
        val records = listOf(
            open("E1", "T1", "2026-12-02 09:00", 50000),
            close("E2", "T1", "2026-12-02 17:00", 650000, 648000)
        )
        val samples = listOf(sample("2026-12-02 10:00", 60000), sample("2026-12-02 12:00", 80000))
        val day = CashDay.summarize("2026-12-02", records, samples)
        assertTrue(day.hasShift)
        assertTrue(day.hasActivity)
        assertFalse(day.openShift)
        assertEquals(50000L, day.firstOpen!!.initialCents)
        assertEquals(80000L, day.currentCents)
        assertEquals(650000L, day.lastClose!!.expectedCents)
        assertEquals(648000L, day.lastClose.countedCents)
        assertEquals(-2000L, day.lastClose.differenceCents)
        assertEquals(1, day.shifts.size)
        assertEquals(2, day.movements.size)
        assertEquals("CA", day.movements[0].kind)
        assertEquals("CC", day.movements[1].kind)
    }

    @Test
    fun openShiftNoClose() {
        val records = listOf(open("E1", "T1", "2026-12-02 09:00", 50000))
        val samples = listOf(sample("2026-12-02 10:00", 60000), sample("2026-12-02 12:00", 80000))
        val day = CashDay.summarize("2026-12-02", records, samples)
        assertTrue(day.hasShift)
        assertTrue(day.openShift)
        assertNull(day.lastClose)
        assertEquals(80000L, day.currentCents)
        assertEquals(80000L, day.shifts[0].currentCents)
        assertFalse(day.shifts[0].continuing)
    }

    @Test
    fun midnightCrossingCloseBelongsToOpeningDay() {
        val records = listOf(
            open("E1", "T1", "2026-12-02 23:00", 50000),
            close("E2", "T1", "2026-12-03 01:00", 650000, 650000)
        )
        val samples = listOf(sample("2026-12-02 23:30", 100000), sample("2026-12-03 00:30", 150000))
        val openingDay = CashDay.summarize("2026-12-02", records, samples)
        assertTrue(openingDay.hasShift)
        assertEquals(650000L, openingDay.lastClose!!.expectedCents)
        assertEquals(100000L, openingDay.currentCents)
        val nextDay = CashDay.summarize("2026-12-03", records, samples)
        assertFalse(nextDay.hasShift)
        assertFalse(nextDay.hasActivity)
        assertNull(nextDay.currentCents)
    }

    @Test
    fun continuingOpenShiftShowsToday() {
        val records = listOf(open("E1", "T1", "2026-12-02 23:00", 50000))
        val samples = listOf(sample("2026-12-02 23:30", 100000), sample("2026-12-03 00:30", 150000))
        val openingDay = CashDay.summarize("2026-12-02", records, samples)
        assertTrue(openingDay.openShift)
        assertEquals(100000L, openingDay.currentCents)
        val nextDay = CashDay.summarize("2026-12-03", records, samples)
        assertTrue(nextDay.hasShift)
        assertTrue(nextDay.openShift)
        assertTrue(nextDay.shifts[0].continuing)
        assertEquals(150000L, nextDay.currentCents)
        assertEquals(150000L, nextDay.shifts[0].currentCents)
    }

    @Test
    fun twoShiftsSameDay() {
        val records = listOf(
            open("E1", "T1", "2026-12-02 09:00", 50000),
            close("E2", "T1", "2026-12-02 13:00", 200000),
            open("E3", "T2", "2026-12-02 14:00", 30000),
            close("E4", "T2", "2026-12-02 18:00", 400000, 400000)
        )
        val samples = listOf(sample("2026-12-02 10:00", 60000), sample("2026-12-02 15:00", 35000))
        val day = CashDay.summarize("2026-12-02", records, samples)
        assertEquals(50000L, day.firstOpen!!.initialCents)
        assertEquals(400000L, day.lastClose!!.expectedCents)
        assertEquals(35000L, day.currentCents)
        assertEquals(2, day.shifts.size)
        assertEquals(200000L, day.shifts[0].close!!.expectedCents)
        assertEquals(400000L, day.shifts[1].close!!.expectedCents)
        assertEquals(4, day.movements.size)
    }

    @Test
    fun dayWithoutShift() {
        val day = CashDay.summarize("2026-12-02", emptyList(), emptyList())
        assertFalse(day.hasShift)
        assertFalse(day.hasActivity)
        assertNull(day.firstOpen)
        assertNull(day.lastClose)
        assertNull(day.currentCents)
        assertTrue(day.shifts.isEmpty())
        assertTrue(day.movements.isEmpty())
    }

    @Test
    fun samplesOrderedByTsNotArrival() {
        val records = listOf(open("E1", "T1", "2026-12-02 09:00", 50000))
        // Llegan desordenadas: la de las 12:00 antes que la de las 10:00.
        val samples = listOf(sample("2026-12-02 12:00", 80000), sample("2026-12-02 10:00", 60000))
        val day = CashDay.summarize("2026-12-02", records, samples)
        assertEquals(80000L, day.currentCents)
        // A igual TS gana la última que llegó.
        val tied = listOf(sample("2026-12-02 12:00", 80000), sample("2026-12-02 12:00", 81000))
        assertEquals(81000L, CashDay.summarize("2026-12-02", records, tied).currentCents)
    }

    @Test
    fun pagWithoutShift() {
        val records = listOf(
            CashRecord("E9", "PAG", "", ts("2026-12-02 12:00"), code = "12", qty = 2, amountCents = 50000)
        )
        val day = CashDay.summarize("2026-12-02", records, emptyList())
        assertFalse(day.hasShift)
        assertTrue(day.hasActivity)
        assertEquals(1, day.movements.size)
        assertEquals("PAG", day.movements[0].kind)
        assertNull(day.currentCents)
    }

    @Test
    fun orphanClose() {
        val records = listOf(close("E2", "T1", "2026-12-02 17:00", 650000, 640000))
        val day = CashDay.summarize("2026-12-02", records, emptyList())
        assertTrue(day.hasShift)
        assertFalse(day.openShift)
        assertNull(day.firstOpen)
        assertEquals(650000L, day.lastClose!!.expectedCents)
        assertEquals(-10000L, day.lastClose.differenceCents)
    }
}
