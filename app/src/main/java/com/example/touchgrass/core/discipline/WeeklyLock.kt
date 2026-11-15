package com.example.touchgrass.core.discipline

import java.time.DayOfWeek
import java.time.Instant
import java.time.ZoneId
import java.time.temporal.TemporalAdjusters

/** Whether a manual lock is active and whether it protects weekend rules. */
data class LockWindow(
    val locked: Boolean,
    val lockedUntil: Instant?,
    val coversWeekend: Boolean = false
)

/** A paid request to relax one commitment after a cooling-off period. */
data class UnlockRequest(val field: PlanField, val requestedAtMs: Long)

/** Pure rules for manual commitments and delayed paid unlocks. */
object WeeklyLock {
    const val UNLOCK_COST_POINTS: Int = 200
    const val UNLOCK_COOLDOWN_MS: Long = 24 * 60 * 60_000L

    /** Returns fields that reduce an existing commitment. */
    fun looseningFields(locked: WeeklyPlan, proposed: WeeklyPlan, lockWeekend: Boolean = false): Set<PlanField> {
        val fields = mutableSetOf<PlanField>()
        if (locked.forceReadEnabled && !proposed.forceReadEnabled) {
            fields.add(PlanField.FORCE_READ_ENABLED)
        }
        if (locked.forceReadEnabled && proposed.forceReadEnabled &&
            proposed.forceReadEveryMin > locked.forceReadEveryMin
        ) {
            fields.add(PlanField.FORCE_READ_INTERVAL)
        }
        if (proposed.shortsDailyLimit > locked.shortsDailyLimit) fields.add(PlanField.SHORTS_LIMIT)
        if (!proposed.blockedPackages.containsAll(locked.blockedPackages)) {
            fields.add(PlanField.BLOCKED_APPS)
        }
        if (proposed.weeklyReadingPages < locked.weeklyReadingPages) fields.add(PlanField.WEEKLY_PAGES)
        if (locked.accessibilityPenaltyEnabled && !proposed.accessibilityPenaltyEnabled) {
            fields.add(PlanField.ACCESSIBILITY_PENALTY)
        }
        if (locked.focusQuotaMinutes.any { (key, minutes) ->
                val proposedMinutes = proposed.focusQuotaMinutes[key]
                proposedMinutes == null || proposedMinutes < minutes
            }
        ) {
            fields.add(PlanField.FOCUS_QUOTAS)
        }
        if (lockWeekend &&
            looseningFields(locked.weekendPlan(), proposed.weekendPlan(), false).any {
                it in setOf(PlanField.SHORTS_LIMIT, PlanField.FORCE_READ_ENABLED, PlanField.FORCE_READ_INTERVAL)
            }
        ) fields.add(PlanField.WEEKEND)
        return fields.toSet()
    }

    /** Local midnight respects DST; the selected boundary is always in the future. */
    fun lockUntil(now: Instant, zone: ZoneId, throughWeekend: Boolean): Instant {
        val day = if (throughWeekend) DayOfWeek.MONDAY else DayOfWeek.SATURDAY
        return now.atZone(zone).toLocalDate().with(TemporalAdjusters.next(day))
            .atStartOfDay(zone).toInstant()
    }

    fun lockWindow(now: Instant, zone: ZoneId, lockedUntil: Instant?, clockTrusted: Boolean = true): LockWindow {
        val active = lockedUntil != null && (!clockTrusted || now < lockedUntil)
        return LockWindow(active, lockedUntil, coversWeekend =
            lockedUntil?.atZone(zone)?.dayOfWeek == DayOfWeek.MONDAY)
    }

    /** Saturates at the last representable timestamp instead of overflowing. */
    fun unlockReadyAt(request: UnlockRequest): Long =
        if (request.requestedAtMs > Long.MAX_VALUE - UNLOCK_COOLDOWN_MS) {
            Long.MAX_VALUE
        } else {
            request.requestedAtMs + UNLOCK_COOLDOWN_MS
        }

    fun isUnlockReady(request: UnlockRequest, nowMs: Long): Boolean =
        nowMs >= unlockReadyAt(request)

    fun unlockLive(request: UnlockRequest, window: LockWindow): Boolean =
        window.locked && (request.field != PlanField.WEEKEND || window.coversWeekend) &&
            window.lockedUntil?.let { request.requestedAtMs < it.toEpochMilli() } == true

    /** The ceiling belongs to one manual lock, identified by its expiry. */
    fun ceilingFor(
        ceiling: WeeklyPlan?,
        ceilingWeekEndMs: Long?,
        current: WeeklyPlan,
        window: LockWindow
    ): WeeklyPlan {
        val weekEnd = window.lockedUntil?.toEpochMilli()
        return when {
            ceiling == null -> current
            weekEnd == null -> ceiling // clock untrusted: keep what we have
            ceilingWeekEndMs == weekEnd -> ceiling
            else -> current
        }
    }

    /** A paid unlock used on [fields] raises the ceiling for those fields to what was [saved]. */
    fun widen(ceiling: WeeklyPlan, saved: WeeklyPlan, fields: Set<PlanField>, lockWeekend: Boolean = false): WeeklyPlan {
        var c = ceiling
        if (PlanField.FORCE_READ_ENABLED in fields) c = c.copy(forceReadEnabled = saved.forceReadEnabled)
        if (PlanField.FORCE_READ_INTERVAL in fields) c = c.copy(forceReadEveryMin = saved.forceReadEveryMin)
        if (PlanField.SHORTS_LIMIT in fields) c = c.copy(shortsDailyLimit = saved.shortsDailyLimit)
        if (PlanField.BLOCKED_APPS in fields) c = c.copy(blockedPackages = saved.blockedPackages)
        if (PlanField.WEEKLY_PAGES in fields) c = c.copy(weeklyReadingPages = saved.weeklyReadingPages)
        if (PlanField.ACCESSIBILITY_PENALTY in fields) {
            c = c.copy(accessibilityPenaltyEnabled = saved.accessibilityPenaltyEnabled)
        }
        if (PlanField.FOCUS_QUOTAS in fields) c = c.copy(focusQuotaMinutes = saved.focusQuotaMinutes)
        if (lockWeekend) {
            c = c.copy(weekend = (if (PlanField.WEEKEND in fields) saved else ceiling)
                .weekendPlan().asWeekendOverrides())
        }
        return c
    }

    fun applyChange(
        locked: WeeklyPlan,
        proposed: WeeklyPlan,
        window: LockWindow,
        readyUnlocks: Set<PlanField>
    ): WeeklyPlan {
        if (!window.locked) return proposed
        val loosening = looseningFields(locked, proposed, window.coversWeekend)
        fun allowed(field: PlanField): Boolean = field !in loosening || field in readyUnlocks

        val forceReadEnabled = if (allowed(PlanField.FORCE_READ_ENABLED)) {
            proposed.forceReadEnabled
        } else {
            locked.forceReadEnabled
        }
        val intervalLoosens = PlanField.FORCE_READ_INTERVAL in looseningFields(
            locked,
            proposed.copy(forceReadEnabled = forceReadEnabled)
        )
        val saved = WeeklyPlan(
            forceReadEnabled = forceReadEnabled,
            forceReadEveryMin = if (!intervalLoosens || PlanField.FORCE_READ_INTERVAL in readyUnlocks) {
                proposed.forceReadEveryMin
            } else {
                locked.forceReadEveryMin
            },
            shortsDailyLimit = if (allowed(PlanField.SHORTS_LIMIT)) proposed.shortsDailyLimit else locked.shortsDailyLimit,
            blockedPackages = if (allowed(PlanField.BLOCKED_APPS)) proposed.blockedPackages else locked.blockedPackages,
            weeklyReadingPages = if (allowed(PlanField.WEEKLY_PAGES)) proposed.weeklyReadingPages else locked.weeklyReadingPages,
            accessibilityPenaltyEnabled = if (allowed(PlanField.ACCESSIBILITY_PENALTY)) {
                proposed.accessibilityPenaltyEnabled
            } else {
                locked.accessibilityPenaltyEnabled
            },
            focusQuotaMinutes = if (allowed(PlanField.FOCUS_QUOTAS)) proposed.focusQuotaMinutes else locked.focusQuotaMinutes,
            weekend = proposed.weekend
        )
        if (!window.coversWeekend) return saved
        val weekend = applyChange(
            locked.weekendPlan(), proposed.weekendPlan(), window.copy(coversWeekend = false),
            if (PlanField.WEEKEND in readyUnlocks) setOf(
                PlanField.SHORTS_LIMIT, PlanField.FORCE_READ_ENABLED, PlanField.FORCE_READ_INTERVAL
            ) else emptySet()
        )
        return if (saved.weekendPlan().asWeekendOverrides() == weekend.asWeekendOverrides()) saved else saved.copy(weekend = weekend.asWeekendOverrides())
    }
}
