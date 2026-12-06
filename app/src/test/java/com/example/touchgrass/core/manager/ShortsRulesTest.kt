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

    private fun decide(
        event: ShortsRules.LadderEvent,
        overLimit: Boolean = true,
        impulseUsed: Boolean = false,
        canAfford: Boolean = true,
        banUntil: Long = 0L,
        now: Long = 100L,
        testMode: Boolean = false
    ) = ShortsRules.ladderDecision(overLimit, impulseUsed, canAfford, banUntil, now, event, testMode)

    @Test
    fun `landing over the limit only offers a choice and never starts a ban`() {
        for (impulseUsed in listOf(false, true)) {
            for (canAfford in listOf(false, true)) {
                assertEquals(ShortsRules.LadderOutcome.OFFER,
                    decide(LANDING, impulseUsed = impulseUsed, canAfford = canAfford))
            }
        }
        assertEquals(ShortsRules.LadderOutcome.NONE, decide(LANDING, overLimit = false))
        assertEquals(ShortsRules.LadderOutcome.NONE, decide(INTENT, overLimit = false))
    }

    @Test
    fun `first intent buys an impulse unlock, the next one locks YouTube`() {
        assertEquals(ShortsRules.LadderOutcome.IMPULSE_UNLOCK, decide(INTENT))
        assertEquals(ShortsRules.LadderOutcome.START_BAN, decide(INTENT, impulseUsed = true))
        // Can't cover the impulse cost: straight to the lock.
        assertEquals(ShortsRules.LadderOutcome.START_BAN, decide(INTENT, canAfford = false))
    }

    @Test
    fun `active ban covers all YouTube and never extends on another event`() {
        val end = 100L + ShortsRules.BAN_DURATION_MS
        assertEquals(1_800_100L, end)
        for (event in ShortsRules.LadderEvent.values()) {
            for (over in listOf(false, true)) {
                assertEquals(ShortsRules.LadderOutcome.BLOCK_BAN,
                    decide(event, overLimit = over, impulseUsed = true, banUntil = end, now = end - 1))
            }
        }
        // After the ban, landing is back to a plain offer; only new intent locks again.
        assertEquals(ShortsRules.LadderOutcome.OFFER, decide(LANDING, impulseUsed = true, banUntil = end, now = end))
        assertEquals(ShortsRules.LadderOutcome.START_BAN, decide(INTENT, impulseUsed = true, banUntil = end, now = end))
        assertEquals("30:00", ShortsRules.banRemaining(100, end))
        assertEquals("00:01", ShortsRules.banRemaining(end - 1, end))
        assertEquals("00:00", ShortsRules.banRemaining(end, end))
    }

    @Test
    fun `test mode bypasses the whole ladder and a persisted ban`() {
        for (event in ShortsRules.LadderEvent.values()) {
            for (impulseUsed in listOf(false, true)) {
                for (banUntil in listOf(0L, 10_000L)) {
                    assertEquals(ShortsRules.LadderOutcome.NONE,
                        decide(event, impulseUsed = impulseUsed, banUntil = banUntil, testMode = true))
                }
            }
        }
    }

    @Test
    fun `intent needs a touch after the pause and the full arm window`() {
        val since = 1_000L
        val armedAt = since + ShortsRules.INTENT_ARM_MS
        assertFalse(ShortsRules.intentArmed(10_000L, 0L, 10_000L))           // not holding
        assertFalse(ShortsRules.intentArmed(armedAt - 1, since, since + 10))  // too soon
        assertFalse(ShortsRules.intentArmed(armedAt + 5_000, since, 0L))      // autoplay: no touch
        assertFalse(ShortsRules.intentArmed(armedAt, since, since - 1))       // touch predates the pause
        assertTrue(ShortsRules.intentArmed(armedAt, since, since))
        assertTrue(ShortsRules.intentArmed(armedAt + 1, since, armedAt + 1))
    }

    private companion object {
        val LANDING = ShortsRules.LadderEvent.LANDING
        val INTENT = ShortsRules.LadderEvent.INTENT
    }
}
