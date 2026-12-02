package com.example.touchgrass.features.focus

import com.example.touchgrass.core.remote.FallbackPoll
import com.example.touchgrass.core.remote.RealtimeBackoff
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CountdownNoticeTest {
    private val pc = LaptopCountdown("pc", "s1", endsAtMs = 120_000, label = "Thesis", focusMin = 50)
    private val key = pc.deviceId to pc.shownAt
    private fun decide(
        rows: List<LaptopCountdown>,
        now: Long,
        sessionActive: Boolean = false,
        screenVisible: Boolean = false,
        skipping: Set<Pair<String, String>> = emptySet(),
        failed: Set<Pair<String, String>> = emptySet()
    ) = CountdownNoticeDecision.decide(NoticeInputs(rows, sessionActive, screenVisible, skipping, failed), now)

    @Test
    fun `shows the soonest live countdown and hides stale rows, running sessions and the open Focus tab`() {
        val later = pc.copy(deviceId = "mac", endsAtMs = 300_000)
        assertEquals(pc, decide(listOf(later, pc), 0)?.row)
        // Stale boundary matches the in-app card (countdownText).
        assertEquals(pc, decide(listOf(pc), 134_999)?.row)
        assertEquals(later, decide(listOf(pc, later), 135_000)?.row)
        assertNull(decide(listOf(pc), 135_000))
        assertNull(decide(listOf(pc), 0, sessionActive = true))
        assertNull("the in-app card already shows it", decide(listOf(pc), 0, screenVisible = true))
        assertNull(decide(emptyList(), 0))
        assertEquals(135_000, CountdownNoticeDecision.staleAtMs(CountdownNotice(pc, NoticeMode.COUNTING)))
    }

    @Test
    fun `mode follows skips, reaching zero, failures and a quiet laptop in that order`() {
        assertEquals(NoticeMode.COUNTING, decide(listOf(pc), 0)?.mode)
        assertEquals(NoticeMode.SKIPPING, decide(listOf(pc.copy(skipRequested = true)), 0, failed = setOf(key))?.mode)
        assertEquals(NoticeMode.SKIPPING, decide(listOf(pc), 130_000, skipping = setOf(key), failed = setOf(key))?.mode)
        assertEquals(NoticeMode.STARTING, decide(listOf(pc), 120_000, failed = setOf(key))?.mode)
        assertEquals(NoticeMode.FAILED, decide(listOf(pc), 0, failed = setOf(key))?.mode)
        // Same >45 s rule as the in-app card.
        val quiet = pc.copy(aliveAtMs = 10_000)
        assertEquals(NoticeMode.COUNTING, decide(listOf(quiet), 55_000)?.mode)
        assertEquals(NoticeMode.QUIET, decide(listOf(quiet), 55_001)?.mode)
        assertEquals(NoticeMode.STARTING, decide(listOf(quiet), 120_000)?.mode)
        // A replaced countdown (new shownAt) starts fresh.
        assertEquals(NoticeMode.COUNTING, decide(listOf(pc.copy(shownAt = "s2")), 0, skipping = setOf(key), failed = setOf(key))?.mode)
    }

    @Test
    fun `starting and quiet notices drop the chronometer and only live states offer Skip`() {
        assertFalse(CountdownNoticeDecision.showsChronometer(NoticeMode.STARTING))
        assertFalse(CountdownNoticeDecision.showsChronometer(NoticeMode.QUIET))
        assertTrue(CountdownNoticeDecision.showsChronometer(NoticeMode.COUNTING))
        assertFalse(CountdownNoticeDecision.offersSkip(NoticeMode.STARTING))
        assertFalse(CountdownNoticeDecision.offersSkip(NoticeMode.SKIPPING))
        assertTrue(CountdownNoticeDecision.offersSkip(NoticeMode.QUIET))
        assertTrue(CountdownNoticeDecision.offersSkip(NoticeMode.FAILED))
    }

    @Test
    fun `re-evaluates at zero, when the laptop goes quiet, and when the row goes stale`() {
        val notice = CountdownNotice(pc.copy(aliveAtMs = 100_000), NoticeMode.COUNTING)
        assertEquals(120_000, CountdownNoticeDecision.nextChangeAtMs(notice, 0))
        assertEquals(135_000, CountdownNoticeDecision.nextChangeAtMs(notice, 120_000))
        val quietSoon = CountdownNotice(pc.copy(aliveAtMs = 10_000), NoticeMode.COUNTING)
        assertEquals(55_001, CountdownNoticeDecision.nextChangeAtMs(quietSoon, 0))
    }

    @Test
    fun `summary skips blank parts and mentions the phone lock`() {
        assertEquals("Thesis · 50 min focus", CountdownNoticeDecision.summary(pc))
        assertEquals("50 min focus · locks this phone too", CountdownNoticeDecision.summary(pc.copy(label = " ", blockPhone = true)))
        assertEquals("Thesis", CountdownNoticeDecision.summary(pc.copy(focusMin = 0)))
    }

    @Test
    fun `reposts on real changes but not on server-clock jitter or a running starting notice`() {
        val shown = CountdownNotice(pc, NoticeMode.COUNTING)
        assertTrue(CountdownNoticeDecision.needsRepost(null, shown))
        assertTrue(CountdownNoticeDecision.needsRepost(shown, null))
        assertFalse(CountdownNoticeDecision.needsRepost(null, null))
        assertFalse(CountdownNoticeDecision.needsRepost(shown, shown.copy(row = pc.copy(endsAtMs = 122_000))))
        assertTrue(CountdownNoticeDecision.needsRepost(shown, shown.copy(row = pc.copy(endsAtMs = 122_001))))
        assertTrue(CountdownNoticeDecision.needsRepost(shown, shown.copy(mode = NoticeMode.SKIPPING)))
        assertTrue(CountdownNoticeDecision.needsRepost(shown, shown.copy(row = pc.copy(shownAt = "s2"))))
        assertTrue(CountdownNoticeDecision.needsRepost(shown, shown.copy(row = pc.copy(label = "Other"))))
        assertTrue(CountdownNoticeDecision.needsRepost(shown, shown.copy(row = pc.copy(blockPhone = true))))
        val starting = CountdownNotice(pc, NoticeMode.STARTING)
        assertFalse(CountdownNoticeDecision.needsRepost(starting, starting.copy(row = pc.copy(endsAtMs = 110_000))))
    }

    @Test
    fun `fallback polling only while the screen is on, faster when realtime is down`() {
        assertNull(FallbackPoll.intervalMs(interactive = false, realtimeHealthy = false))
        assertEquals(20_000L, FallbackPoll.intervalMs(interactive = true, realtimeHealthy = false))
        assertEquals(60_000L, FallbackPoll.intervalMs(interactive = true, realtimeHealthy = true))
        assertEquals(listOf(5_000L, 10_000L, 20_000L, 40_000L, 60_000L, 60_000L),
            listOf(0, 1, 2, 3, 4, 30).map(RealtimeBackoff::delayMs))
    }
}
