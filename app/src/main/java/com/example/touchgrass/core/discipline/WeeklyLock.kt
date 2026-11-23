package com.example.touchgrass.core.discipline

import java.time.DayOfWeek
import java.time.Instant
import java.time.ZoneId
import java.time.temporal.TemporalAdjusters

/** Whether a manual lock is active and which upcoming days it protects. */
data class LockWindow(
    val locked: Boolean,
    val lockedUntil: Instant?,
    val coversWeekend: Boolean = false,
    val coveredDays: Set<DayOfWeek> = DayOfWeek.values().toSet()
)

/** A paid request to relax one commitment after a cooling-off period. */
data class UnlockRequest(val field: PlanField, val requestedAtMs: Long)

/** Pure rules for manual commitments and delayed paid unlocks. */
object WeeklyLock {
    const val UNLOCK_COST_POINTS: Int = 200
    const val UNLOCK_COOLDOWN_MS: Long = 24 * 60 * 60_000L

    /** Returns fields that reduce an existing commitment. */
    fun looseningFields(
        locked: WeeklyPlan, proposed: WeeklyPlan,
        days: Set<DayOfWeek> = DayOfWeek.values().toSet()
    ): Set<PlanField> = scalarLoosening(locked, proposed).filter { it in weeklyFields }.toSet() +
        days.flatMap { scalarLoosening(locked.forDay(it), proposed.forDay(it)).filter { field -> field !in weeklyFields } }

    private val weeklyFields = setOf(PlanField.WEEKLY_PAGES, PlanField.ACCESSIBILITY_PENALTY, PlanField.FOCUS_QUOTAS)

    private fun scalarLoosening(locked: WeeklyPlan, proposed: WeeklyPlan): Set<PlanField> {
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
        val today = now.atZone(zone).toLocalDate()
        val days = if (!active) emptySet() else if (!clockTrusted) DayOfWeek.values().toSet() else
            (0L..6L).map { today.plusDays(it) }
                .filter { date -> lockedUntil?.let { date.atStartOfDay(zone).toInstant() < it } == true }
                .map { it.dayOfWeek }.toSet()
        return LockWindow(active, lockedUntil,
            coversWeekend = lockedUntil?.atZone(zone)?.dayOfWeek == DayOfWeek.MONDAY,
            coveredDays = days)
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
        window.locked &&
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
    fun widen(
        ceiling: WeeklyPlan, saved: WeeklyPlan, fields: Set<PlanField>,
        days: Set<DayOfWeek> = DayOfWeek.values().toSet()
    ): WeeklyPlan = widenScalar(ceiling, saved, fields).copy(
        dayOverrides = ceiling.dayOverrides + days.associateWith {
            widenScalar(ceiling.forDay(it), saved.forDay(it), fields).asDayOverrides()
        }
    )

    private fun widenScalar(ceiling: WeeklyPlan, saved: WeeklyPlan, fields: Set<PlanField>): WeeklyPlan {
        var c = ceiling
        if (PlanField.FORCE_READ_ENABLED in fields) c = c.copy(forceReadEnabled = ceiling.forceReadEnabled && saved.forceReadEnabled)
        if (PlanField.FORCE_READ_INTERVAL in fields) c = c.copy(forceReadEveryMin = maxOf(ceiling.forceReadEveryMin, saved.forceReadEveryMin))
        if (PlanField.SHORTS_LIMIT in fields) c = c.copy(shortsDailyLimit = maxOf(ceiling.shortsDailyLimit, saved.shortsDailyLimit))
        if (PlanField.BLOCKED_APPS in fields) c = c.copy(blockedPackages = ceiling.blockedPackages intersect saved.blockedPackages)
        if (PlanField.WEEKLY_PAGES in fields) c = c.copy(weeklyReadingPages = saved.weeklyReadingPages)
        if (PlanField.ACCESSIBILITY_PENALTY in fields) {
            c = c.copy(accessibilityPenaltyEnabled = saved.accessibilityPenaltyEnabled)
        }
        if (PlanField.FOCUS_QUOTAS in fields) c = c.copy(focusQuotaMinutes = saved.focusQuotaMinutes)
        return c
    }

    fun applyChange(
        locked: WeeklyPlan,
        proposed: WeeklyPlan,
        window: LockWindow,
        readyUnlocks: Set<PlanField>
    ): WeeklyPlan {
        if (!window.locked) return proposed
        var saved = applyScalar(locked, proposed, readyUnlocks)
        for (day in DayOfWeek.values()) {
            val effective = if (day in window.coveredDays) {
                applyScalar(locked.forDay(day), proposed.forDay(day), readyUnlocks)
            } else proposed.forDay(day)
            if (effective.asDayOverrides() != saved.forDay(day).asDayOverrides()) {
                saved = saved.copy(dayOverrides = saved.dayOverrides + (day to effective.asDayOverrides()))
            }
        }
        return saved
    }

    private fun applyScalar(locked: WeeklyPlan, proposed: WeeklyPlan, readyUnlocks: Set<PlanField>): WeeklyPlan {
        val loosening = scalarLoosening(locked, proposed)
        fun allowed(field: PlanField): Boolean = field !in loosening || field in readyUnlocks

        val forceReadEnabled = if (allowed(PlanField.FORCE_READ_ENABLED)) {
            proposed.forceReadEnabled
        } else {
            locked.forceReadEnabled
        }
        val intervalLoosens = PlanField.FORCE_READ_INTERVAL in scalarLoosening(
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
            dayOverrides = proposed.dayOverrides
        )
        return saved
    }
}
