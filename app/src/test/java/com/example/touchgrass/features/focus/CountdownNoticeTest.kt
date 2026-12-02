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
    private val decide = CountdownNoticeDecision::decide

    @Test
    fun `shows the soonest live countdown and hides stale rows and running sessions`() {
        val later = pc.copy(deviceId = "mac", endsAtMs = 300_000)
        assertEquals(pc, decide(listOf(later, pc), false, 0, emptySet(), emptySet())?.row)
        // Stale boundary matches the in-app card (countdownText).
        assertEquals(pc, decide(listOf(pc), false, 134_999, emptySet(), emptySet())?.row)
        assertEquals(later, decide(listOf(pc, later), false, 135_000, emptySet(), emptySet())?.row)
        assertNull(decide(listOf(pc), false, 135_000, emptySet(), emptySet()))
        assertNull(decide(listOf(pc), true, 0, emptySet(), emptySet()))
        assertNull(decide(emptyList(), false, 0, emptySet(), emptySet()))
        assertEquals(135_000, CountdownNoticeDecision.staleAtMs(CountdownNotice(pc, NoticeMode.COUNTING)))
    }

    @Test
    fun `skip state comes from the server flag, a pending skip, or a failed one`() {
        val key = pc.deviceId to pc.shownAt
        assertEquals(NoticeMode.COUNTING, decide(listOf(pc), false, 0, emptySet(), emptySet())?.mode)
        assertEquals(NoticeMode.SKIPPING, decide(listOf(pc.copy(skipRequested = true)), false, 0, emptySet(), setOf(key))?.mode)
        assertEquals(NoticeMode.SKIPPING, decide(listOf(pc), false, 0, setOf(key), setOf(key))?.mode)
        assertEquals(NoticeMode.FAILED, decide(listOf(pc), false, 0, emptySet(), setOf(key))?.mode)
        // A replaced countdown (new shownAt) starts fresh.
        assertEquals(NoticeMode.COUNTING, decide(listOf(pc.copy(shownAt = "s2")), false, 0, setOf(key), setOf(key))?.mode)
    }

    @Test
    fun `reposts on real changes but not on server-clock jitter`() {
        val shown = CountdownNotice(pc, NoticeMode.COUNTING)
        assertTrue(CountdownNoticeDecision.needsRepost(null, shown))
        assertTrue(CountdownNoticeDecision.needsRepost(shown, null))
        assertFalse(CountdownNoticeDecision.needsRepost(null, null))
        assertFalse(CountdownNoticeDecision.needsRepost(shown, shown.copy(row = pc.copy(endsAtMs = 122_000))))
        assertTrue(CountdownNoticeDecision.needsRepost(shown, shown.copy(row = pc.copy(endsAtMs = 122_001))))
        assertTrue(CountdownNoticeDecision.needsRepost(shown, shown.copy(mode = NoticeMode.SKIPPING)))
        assertTrue(CountdownNoticeDecision.needsRepost(shown, shown.copy(row = pc.copy(shownAt = "s2"))))
        assertTrue(CountdownNoticeDecision.needsRepost(shown, shown.copy(row = pc.copy(label = "Other"))))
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
