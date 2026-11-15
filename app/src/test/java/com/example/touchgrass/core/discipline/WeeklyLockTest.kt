package com.example.touchgrass.core.discipline

import java.time.Instant
import java.time.ZoneId
import org.junit.Assert.*
import org.junit.Test

class WeeklyLockTest {
    private val utc = ZoneId.of("UTC")
    private val lockedWindow = LockWindow(true, Instant.parse("2026-10-31T00:00:00Z"))
    private val plan = WeeklyPlan(
        forceReadEnabled = true,
        forceReadEveryMin = 60,
        shortsDailyLimit = 20,
        blockedPackages = setOf("video", "social"),
        weeklyReadingPages = 30,
        accessibilityPenaltyEnabled = true,
        focusQuotaMinutes = mapOf("reader" to 60, "study" to 30)
    )

    // --- weekly ceiling: free movement between the committed value and stricter ---

    @Test
    fun `within the week a tightened value can be loosened back up to the ceiling`() {
        val ceiling = plan // committed: 20 shorts
        val tightened = WeeklyLock.applyChange(ceiling, plan.copy(shortsDailyLimit = 10), lockedWindow, emptySet())
        assertEquals(10, tightened.shortsDailyLimit)
        // Judged against the ceiling (not the tightened value): back to 15, then 20, is allowed.
        val back = plan.copy(shortsDailyLimit = 20)
        assertEquals(emptySet<PlanField>(), WeeklyLock.looseningFields(ceiling, back))
        assertEquals(20, WeeklyLock.applyChange(ceiling, back, lockedWindow, emptySet()).shortsDailyLimit)
        // …but never past it.
        val past = plan.copy(shortsDailyLimit = 25)
        assertEquals(setOf(PlanField.SHORTS_LIMIT), WeeklyLock.looseningFields(ceiling, past))
        assertEquals(20, WeeklyLock.applyChange(ceiling, past, lockedWindow, emptySet()).shortsDailyLimit)
    }

    @Test
    fun `an added blocked app can be removed again but committed ones cannot`() {
        val withExtra = plan.copy(blockedPackages = plan.blockedPackages + "games")
        val removedExtra = WeeklyLock.applyChange(plan, plan, lockedWindow, emptySet())
        assertEquals(plan.blockedPackages, removedExtra.blockedPackages)
        val removedCommitted = withExtra.copy(blockedPackages = setOf("games"))
        assertEquals(setOf(PlanField.BLOCKED_APPS), WeeklyLock.looseningFields(plan, removedCommitted))
    }

    @Test
    fun `the ceiling is kept for its manual lock and reset for a different lock`() {
        val weekEnd = requireNotNull(lockedWindow.lockedUntil).toEpochMilli()
        val stored = plan.copy(shortsDailyLimit = 20)
        val current = plan.copy(shortsDailyLimit = 10)
        assertEquals(stored, WeeklyLock.ceilingFor(stored, weekEnd, current, lockedWindow))
        val nextWeek = LockWindow(true, Instant.parse("2026-11-07T00:00:00Z"))
        assertEquals(current, WeeklyLock.ceilingFor(stored, weekEnd, current, nextWeek))
        assertEquals(current, WeeklyLock.ceilingFor(null, null, current, lockedWindow))
        // Untrusted clock (no window end): never drop the stored ceiling.
        val untrusted = LockWindow(true, null)
        assertEquals(stored, WeeklyLock.ceilingFor(stored, weekEnd, current, untrusted))
    }

    @Test
    fun `a used paid unlock raises the ceiling only for its field`() {
        val saved = plan.copy(shortsDailyLimit = 40, weeklyReadingPages = 0)
        val widened = WeeklyLock.widen(plan, saved, setOf(PlanField.SHORTS_LIMIT))
        assertEquals(40, widened.shortsDailyLimit)
        assertEquals(plan.weeklyReadingPages, widened.weeklyReadingPages)
    }

    @Test
    fun `equal and stricter commitments have no loosening fields`() {
        assertEquals(emptySet<PlanField>(), WeeklyLock.looseningFields(plan, plan))
        val stricter = plan.copy(
            forceReadEveryMin = 30,
            shortsDailyLimit = 10,
            blockedPackages = plan.blockedPackages + "games",
            weeklyReadingPages = 60,
            focusQuotaMinutes = mapOf("reader" to 90, "study" to 30, "work" to 60)
        )
        assertEquals(emptySet<PlanField>(), WeeklyLock.looseningFields(plan, stricter))
        assertEquals(stricter, WeeklyLock.applyChange(plan, stricter, lockedWindow, emptySet()))
    }

    @Test
    fun `enabling force read and accessibility penalty is stricter`() {
        val disabled = plan.copy(forceReadEnabled = false, accessibilityPenaltyEnabled = false)
        assertEquals(emptySet<PlanField>(), WeeklyLock.looseningFields(disabled, plan))
        assertEquals(plan, WeeklyLock.applyChange(disabled, plan, lockedWindow, emptySet()))
    }

    @Test
    fun `raising shorts limit loosens only shorts limit`() {
        assertLoosens(PlanField.SHORTS_LIMIT, plan.copy(shortsDailyLimit = 21))
    }

    @Test
    fun `unblocking any app loosens blocked apps even when another app is added`() {
        assertLoosens(PlanField.BLOCKED_APPS, plan.copy(blockedPackages = setOf("video", "games")))
    }

    @Test
    fun `fewer reading pages loosens weekly pages`() {
        assertLoosens(PlanField.WEEKLY_PAGES, plan.copy(weeklyReadingPages = 29))
    }

    @Test
    fun `disabling force read loosens its enabled field`() {
        assertLoosens(PlanField.FORCE_READ_ENABLED, plan.copy(forceReadEnabled = false))
    }

    @Test
    fun `longer interval while force read is enabled loosens interval`() {
        assertLoosens(PlanField.FORCE_READ_INTERVAL, plan.copy(forceReadEveryMin = 61))
    }

    @Test
    fun `interval changes while force read is disabled are not loosening`() {
        val disabled = plan.copy(forceReadEnabled = false)
        val proposed = disabled.copy(forceReadEveryMin = 120)
        assertEquals(emptySet<PlanField>(), WeeklyLock.looseningFields(disabled, proposed))
        assertEquals(proposed, WeeklyLock.applyChange(disabled, proposed, lockedWindow, emptySet()))
        assertLoosens(
            PlanField.FORCE_READ_ENABLED,
            plan.copy(forceReadEnabled = false, forceReadEveryMin = 120)
        )
    }

    @Test
    fun `enabling force read accepts an interval that was irrelevant while disabled`() {
        val disabled = plan.copy(forceReadEnabled = false)
        val proposed = plan.copy(forceReadEveryMin = 120)
        assertEquals(emptySet<PlanField>(), WeeklyLock.looseningFields(disabled, proposed))
        assertEquals(proposed, WeeklyLock.applyChange(disabled, proposed, lockedWindow, emptySet()))
    }

    @Test
    fun `removing or lowering a quota loosens focus quotas`() {
        assertLoosens(PlanField.FOCUS_QUOTAS, plan.copy(focusQuotaMinutes = mapOf("reader" to 60)))
        assertLoosens(
            PlanField.FOCUS_QUOTAS,
            plan.copy(focusQuotaMinutes = mapOf("reader" to 59, "study" to 30, "work" to 100))
        )
    }

    @Test
    fun `removing even a zero quota loosens focus quotas`() {
        val withZero = plan.copy(focusQuotaMinutes = mapOf("reader" to 0))
        assertEquals(
            setOf(PlanField.FOCUS_QUOTAS),
            WeeklyLock.looseningFields(withZero, withZero.copy(focusQuotaMinutes = emptyMap()))
        )
    }

    @Test
    fun `disabling accessibility penalty loosens penalty field`() {
        assertLoosens(PlanField.ACCESSIBILITY_PENALTY, plan.copy(accessibilityPenaltyEnabled = false))
    }

    @Test
    fun `manual locks expire exactly at the boundary and never lock again on Monday`() {
        val now = Instant.parse("2026-10-28T12:00:00Z")
        assertFalse(WeeklyLock.lockWindow(now, utc, null).locked)
        val until = WeeklyLock.lockUntil(now, utc, false)
        assertEquals(lockedWindow.lockedUntil, until)
        assertTrue(WeeklyLock.lockWindow(until.minusMillis(1), utc, until).locked)
        assertFalse(WeeklyLock.lockWindow(until, utc, until).locked)
        assertFalse(WeeklyLock.lockWindow(Instant.parse("2026-11-02T00:00:00Z"), utc, until).locked)
    }

    @Test
    fun `weekend locks choose coming Saturday or immediate Monday`() {
        for (now in listOf("2026-10-31T00:00:00Z", "2026-11-01T23:59:59Z")) {
            val instant = Instant.parse(now)
            assertEquals(Instant.parse("2026-11-07T00:00:00Z"), WeeklyLock.lockUntil(instant, utc, false))
            assertEquals(Instant.parse("2026-11-02T00:00:00Z"), WeeklyLock.lockUntil(instant, utc, true))
        }
        assertEquals(Instant.parse("2026-11-09T00:00:00Z"),
            WeeklyLock.lockUntil(Instant.parse("2026-11-02T00:00:00Z"), utc, true))
    }

    @Test
    fun `local lock boundaries respect commitment zone and daylight saving changes`() {
        val now = Instant.parse("2026-10-30T20:00:00Z")
        assertEquals(Instant.parse("2026-10-31T00:00:00Z"), WeeklyLock.lockUntil(now, utc, false))
        assertEquals(Instant.parse("2026-11-06T18:30:00Z"),
            WeeklyLock.lockUntil(now, ZoneId.of("Asia/Kolkata"), false))
        assertEquals(Instant.parse("2026-11-02T05:00:00Z"), WeeklyLock.lockUntil(
            Instant.parse("2026-10-31T16:00:00Z"), ZoneId.of("America/New_York"), true))
    }

    @Test
    fun `an untrusted clock keeps an existing lock but never creates a new one`() {
        val now = Instant.parse("2026-11-02T00:00:00Z")
        val until = lockedWindow.lockedUntil
        assertTrue(WeeklyLock.lockWindow(now, utc, until, false).locked)
        assertFalse(WeeklyLock.lockWindow(now, utc, until, true).locked)
        assertFalse(WeeklyLock.lockWindow(now, utc, null, false).locked)
    }

    @Test
    fun `paid unlocks survive extension but expire with the manual lock`() {
        val request = UnlockRequest(PlanField.SHORTS_LIMIT, Instant.parse("2026-10-28T12:00:00Z").toEpochMilli())
        assertTrue(WeeklyLock.unlockLive(request, lockedWindow))
        val until = WeeklyLock.lockUntil(requireNotNull(lockedWindow.lockedUntil), utc, true)
        val extended = WeeklyLock.lockWindow(Instant.parse("2026-11-01T12:00:00Z"), utc, until)
        assertTrue(WeeklyLock.unlockLive(request, extended))
        assertFalse(WeeklyLock.unlockLive(request, WeeklyLock.lockWindow(until, utc, until)))
    }

    @Test
    fun `unlock becomes ready at exactly twenty four hours`() {
        val request = UnlockRequest(PlanField.SHORTS_LIMIT, REQUEST_MS)
        assertEquals(REQUEST_MS + 24 * HOUR_MS, WeeklyLock.unlockReadyAt(request))
        assertFalse(WeeklyLock.isUnlockReady(request, REQUEST_MS - 1))
        assertFalse(WeeklyLock.isUnlockReady(request, REQUEST_MS + 24 * HOUR_MS - MINUTE_MS))
        assertTrue(WeeklyLock.isUnlockReady(request, REQUEST_MS + 24 * HOUR_MS))
        assertTrue(WeeklyLock.isUnlockReady(request, REQUEST_MS + 25 * HOUR_MS))
    }

    @Test
    fun `unlocked window saves the proposal as is`() {
        val proposed = looserPlan()
        val window = LockWindow(false, null)
        assertSame(proposed, WeeklyLock.applyChange(plan, proposed, window, emptySet()))
    }

    @Test
    fun `locked window applies stricter fields and ignores looser fields`() {
        val proposed = plan.copy(
            forceReadEveryMin = 30,
            shortsDailyLimit = 30,
            blockedPackages = setOf("video"),
            weeklyReadingPages = 50,
            accessibilityPenaltyEnabled = false,
            focusQuotaMinutes = plan.focusQuotaMinutes + ("work" to 90)
        )
        assertEquals(
            plan.copy(
                forceReadEveryMin = 30,
                weeklyReadingPages = 50,
                focusQuotaMinutes = proposed.focusQuotaMinutes
            ),
            WeeklyLock.applyChange(plan, proposed, lockedWindow, emptySet())
        )
        assertEquals(plan, WeeklyLock.applyChange(plan, looserPlan(), lockedWindow, emptySet()))
    }

    @Test
    fun `ready unlock lets exactly the requested field loosen`() {
        val proposed = looserPlan()
        for (field in PlanField.values()) {
            val expected = when (field) {
                PlanField.FORCE_READ_ENABLED -> plan.copy(forceReadEnabled = false)
                PlanField.FORCE_READ_INTERVAL -> plan.copy(forceReadEveryMin = 120)
                PlanField.SHORTS_LIMIT -> plan.copy(shortsDailyLimit = 30)
                PlanField.BLOCKED_APPS -> plan.copy(blockedPackages = emptySet())
                PlanField.WEEKLY_PAGES -> plan.copy(weeklyReadingPages = 0)
                PlanField.ACCESSIBILITY_PENALTY -> plan.copy(accessibilityPenaltyEnabled = false)
                PlanField.FOCUS_QUOTAS -> plan.copy(focusQuotaMinutes = emptyMap())
                PlanField.WEEKEND -> plan
            }
            // Keep the interval equal when testing the enabled-field unlock in isolation.
            val candidate = if (field == PlanField.FORCE_READ_ENABLED) {
                proposed.copy(forceReadEveryMin = plan.forceReadEveryMin)
            } else {
                proposed
            }
            assertEquals(field.name, expected, WeeklyLock.applyChange(plan, candidate, lockedWindow, setOf(field)))
        }
    }

    @Test
    fun `rejected disable cannot also relax the interval of force read that stays enabled`() {
        val proposed = plan.copy(forceReadEnabled = false, forceReadEveryMin = 120)
        assertEquals(plan, WeeklyLock.applyChange(plan, proposed, lockedWindow, emptySet()))
    }

    @Test
    fun `weekend overrides apply only at local Saturday and Sunday boundaries`() {
        val zone = ZoneId.of("Asia/Kolkata")
        val overridden = plan.copy(weekend = WeekendOverrides(shortsDailyLimit = 35, forceReadEnabled = false))
        val saturday = Instant.parse("2026-10-30T18:30:00Z")
        val monday = Instant.parse("2026-11-01T18:30:00Z")
        assertEquals(plan, overridden.effective(saturday.minusMillis(1), zone))
        assertEquals(35, overridden.effective(saturday, zone).shortsDailyLimit)
        assertFalse(overridden.effective(monday.minusMillis(1), zone).forceReadEnabled)
        assertEquals(plan.forceReadEveryMin, overridden.effective(saturday, zone).forceReadEveryMin)
        assertEquals(plan, overridden.effective(monday, zone))
        assertEquals(plan, plan.effective(saturday, zone))
    }

    @Test
    fun `weekend edits are free for Saturday expiry and bounded for Monday expiry`() {
        val ceiling = plan.copy(weekend = WeekendOverrides(shortsDailyLimit = 30))
        val proposed = ceiling.copy(weekend = WeekendOverrides(shortsDailyLimit = 40))
        assertEquals(proposed, WeeklyLock.applyChange(ceiling, proposed, lockedWindow, emptySet()))
        val through = lockedWindow.copy(coversWeekend = true)
        assertEquals(setOf(PlanField.WEEKEND), WeeklyLock.looseningFields(ceiling, proposed, true))
        assertEquals(30, WeeklyLock.applyChange(ceiling, proposed, through, emptySet()).weekendPlan().shortsDailyLimit)
        val tighter = proposed.copy(weekend = WeekendOverrides(shortsDailyLimit = 10))
        assertEquals(tighter, WeeklyLock.applyChange(ceiling, tighter, through, emptySet()))
        assertEquals(ceiling, WeeklyLock.applyChange(ceiling, ceiling, through, emptySet()))
        assertEquals(proposed, WeeklyLock.applyChange(ceiling, proposed, through, setOf(PlanField.WEEKEND)))
    }

    @Test
    fun `removing an override or loosening an inherited weekday value cannot bypass weekend ceiling`() {
        val ceiling = plan.copy(weekend = WeekendOverrides(shortsDailyLimit = 10, forceReadEnabled = true))
        val proposed = plan.copy(forceReadEnabled = false, shortsDailyLimit = 40)
        val through = lockedWindow.copy(coversWeekend = true)
        val saved = WeeklyLock.applyChange(ceiling, proposed, through, setOf(PlanField.SHORTS_LIMIT, PlanField.FORCE_READ_ENABLED))
        assertEquals(40, saved.shortsDailyLimit)
        assertFalse(saved.forceReadEnabled)
        assertEquals(10, saved.weekendPlan().shortsDailyLimit)
        assertTrue(saved.weekendPlan().forceReadEnabled)
        val widened = WeeklyLock.widen(ceiling, saved, setOf(PlanField.SHORTS_LIMIT, PlanField.FORCE_READ_ENABLED), true)
        assertEquals(10, widened.weekendPlan().shortsDailyLimit)
        assertTrue(widened.weekendPlan().forceReadEnabled)
    }

    @Test
    fun `weekend unlock cannot widen weekday ceiling`() {
        val saved = plan.copy(weekend = WeekendOverrides(shortsDailyLimit = 45))
        val widened = WeeklyLock.widen(plan, saved, setOf(PlanField.WEEKEND), true)
        assertEquals(20, widened.shortsDailyLimit)
        assertEquals(45, widened.weekendPlan().shortsDailyLimit)
    }

    @Test
    fun `rejected weekend force read disable cannot relax its interval`() {
        val proposed = plan.copy(weekend = WeekendOverrides(forceReadEnabled = false, forceReadEveryMin = 180))
        val through = lockedWindow.copy(coversWeekend = true)
        assertEquals(setOf(PlanField.WEEKEND), WeeklyLock.looseningFields(plan, proposed, true))
        val saved = WeeklyLock.applyChange(plan, proposed, through, emptySet()).weekendPlan()
        assertTrue(saved.forceReadEnabled)
        assertEquals(60, saved.forceReadEveryMin)
    }

    private fun assertLoosens(field: PlanField, proposed: WeeklyPlan) {
        assertEquals(setOf(field), WeeklyLock.looseningFields(plan, proposed))
    }

    private fun looserPlan(): WeeklyPlan = WeeklyPlan(
        forceReadEnabled = false,
        forceReadEveryMin = 120,
        shortsDailyLimit = 30,
        blockedPackages = emptySet(),
        weeklyReadingPages = 0,
        accessibilityPenaltyEnabled = false,
        focusQuotaMinutes = emptyMap()
    )

    private companion object {
        const val MINUTE_MS = 60_000L
        const val HOUR_MS = 60 * MINUTE_MS
        const val REQUEST_MS = 123_000L
    }
}
