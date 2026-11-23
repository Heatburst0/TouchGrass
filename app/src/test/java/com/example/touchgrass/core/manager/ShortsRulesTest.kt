package com.example.touchgrass.core.manager

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ShortsRulesTest {
    @Test
    fun `reminder fires at the threshold once per day even after earning extras`() {
        val warned = mutableSetOf<Int>()
        var notifications = 0
        // Includes repeated frames and earning extras then crossing the threshold again.
        for (remaining in listOf(4, 3, 2, 2, 1, 5, 4, 3, 2)) {
            if (ShortsRules.shouldWarn(remaining, 2, 2 in warned)) {
                notifications++
                warned += 2
            }
        }
        assertEquals(1, notifications)
        assertTrue(ShortsRules.shouldWarn(3, 3, 3 in warned))
        assertFalse(ShortsRules.shouldWarn(2, 2, 2 in warned))
        warned.clear() // daily reset
        assertTrue(ShortsRules.shouldWarn(2, 2, 2 in warned))
    }

    @Test
    fun `disabled or missed thresholds and test mode never remind`() {
        assertFalse(ShortsRules.shouldWarn(0, 0, false))
        assertFalse(ShortsRules.shouldWarn(1, 2, false))
        assertFalse(ShortsRules.shouldWarn(3, 2, false))
        assertFalse(ShortsRules.shouldWarn(2, 2, false, testMode = true))
    }

    @Test
    fun `first kick requires an exit before repeat attempt escalates`() {
        assertEquals(ShortsRules.BanDecision.KICK, ShortsRules.banDecision(true, false, 100, 0))
        assertEquals(ShortsRules.BanDecision.NONE,
            ShortsRules.banDecision(true, true, 101, 0, awaitingExit = true))
        assertEquals(ShortsRules.BanDecision.START_BAN, ShortsRules.banDecision(true, true, 102, 0))
        assertEquals(ShortsRules.BanDecision.NONE, ShortsRules.banDecision(false, true, 102, 0))
    }

    @Test
    fun `active ban covers all YouTube and never extends on another event`() {
        val end = 100L + ShortsRules.BAN_DURATION_MS
        assertEquals(1_800_100L, end)
        assertEquals(ShortsRules.BanDecision.BLOCK_BAN, ShortsRules.banDecision(false, true, end - 1, end))
        // A day reset does not remove an ongoing ban.
        assertEquals(ShortsRules.BanDecision.BLOCK_BAN, ShortsRules.banDecision(false, false, end - 1, end))
        assertEquals(ShortsRules.BanDecision.NONE, ShortsRules.banDecision(false, true, end, end))
        assertEquals(ShortsRules.BanDecision.START_BAN, ShortsRules.banDecision(true, true, end, end))
        assertEquals(ShortsRules.BanDecision.KICK, ShortsRules.banDecision(true, false, end, end))
        assertEquals("30:00", ShortsRules.banRemaining(100, end))
        assertEquals("00:01", ShortsRules.banRemaining(end - 1, end))
        assertEquals("00:00", ShortsRules.banRemaining(end, end))
    }

    @Test
    fun `test mode bypasses both escalation and a persisted ban`() {
        for (kicked in listOf(false, true)) {
            for (banUntil in listOf(0L, 10_000L)) {
                assertEquals(ShortsRules.BanDecision.NONE,
                    ShortsRules.banDecision(true, kicked, 100, banUntil, testMode = true))
            }
        }
    }
}
