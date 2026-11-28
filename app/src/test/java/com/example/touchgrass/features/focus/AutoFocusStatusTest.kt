package com.example.touchgrass.features.focus

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.time.Instant
import java.time.ZoneId

class AutoFocusStatusTest {
    @Test
    fun `countdown rounds up and hides rows at the stale boundary`() {
        val row = LaptopCountdown("pc", "show", 107_000, "Project", 50)
        assertEquals("in 1:47", countdownText(row, 0))
        assertEquals("in 0:01", countdownText(row, 106_999))
        assertEquals("starting…", countdownText(row, 107_000))
        assertEquals("starting…", countdownText(row, 121_999))
        assertNull(countdownText(row, 122_000))
        assertEquals("Starts in 1 minute 47 seconds", countdownDescription(row, 0))
        assertEquals(false, laptopQuiet(row.copy(aliveAtMs = 0), 45_000))
        assertEquals(true, laptopQuiet(row.copy(aliveAtMs = 0), 45_001))
    }

    @Test
    fun `weekly totals use local Monday boundaries and combine both start kinds`() {
        val zone = ZoneId.of("Asia/Kolkata")
        val now = Instant.parse("2026-11-28T12:00:00Z")
        val start = Instant.parse("2026-11-22T18:30:00Z")
        assertEquals(start, autoFocusWeekStart(now, zone))
        val events = listOf(
            AutoFocusEvent("skipped", start.minusMillis(1)),
            AutoFocusEvent("auto_started", start),
            AutoFocusEvent("started_now", now),
            AutoFocusEvent("skipped", now),
            AutoFocusEvent("unknown", now),
            AutoFocusEvent("auto_started", Instant.parse("2026-11-29T18:30:00Z"))
        )
        assertEquals(AutoFocusWeek(2, 1), aggregateAutoFocusWeek(events, now, zone))
        assertEquals(AutoFocusWeek(), aggregateAutoFocusWeek(emptyList(), now, zone))
    }

    @Test
    fun `weekly boundary follows the zone across daylight saving`() {
        val zone = ZoneId.of("America/New_York")
        assertEquals(
            Instant.parse("2026-10-26T04:00:00Z"),
            autoFocusWeekStart(Instant.parse("2026-11-01T18:00:00Z"), zone)
        )
        assertEquals(
            Instant.parse("2026-11-02T05:00:00Z"),
            autoFocusWeekStart(Instant.parse("2026-11-02T12:00:00Z"), zone)
        )
    }
}
