package com.example.touchgrass.core.discipline

import java.time.DayOfWeek
import java.time.Instant
import java.time.ZoneId

/** Plan settings; stricter means less entertainment or more work. */
data class WeeklyPlan(
    val forceReadEnabled: Boolean = false,
    val forceReadEveryMin: Int = 60,
    val shortsDailyLimit: Int = 20,
    val blockedPackages: Set<String> = emptySet(),
    val weeklyReadingPages: Int = 0,
    val accessibilityPenaltyEnabled: Boolean = true,
    val focusQuotaMinutes: Map<String, Int> = emptyMap(),
    val weekend: WeekendOverrides? = null
)

/** Independently locked commitment fields. */
enum class PlanField {
    FORCE_READ_ENABLED,
    FORCE_READ_INTERVAL,
    SHORTS_LIMIT,
    BLOCKED_APPS,
    WEEKLY_PAGES,
    ACCESSIBILITY_PENALTY,
    FOCUS_QUOTAS,
    WEEKEND
}

/** Null values inherit the weekday rule. */
data class WeekendOverrides(
    val shortsDailyLimit: Int? = null,
    val forceReadEnabled: Boolean? = null,
    val forceReadEveryMin: Int? = null
)

fun isWeekend(now: Instant, zone: ZoneId): Boolean =
    now.atZone(zone).dayOfWeek in setOf(DayOfWeek.SATURDAY, DayOfWeek.SUNDAY)

fun WeeklyPlan.weekendPlan(): WeeklyPlan = copy(
    shortsDailyLimit = weekend?.shortsDailyLimit ?: shortsDailyLimit,
    forceReadEnabled = weekend?.forceReadEnabled ?: forceReadEnabled,
    forceReadEveryMin = weekend?.forceReadEveryMin ?: forceReadEveryMin,
    weekend = null
)

fun WeeklyPlan.effective(now: Instant, zone: ZoneId): WeeklyPlan =
    if (isWeekend(now, zone)) weekendPlan() else copy(weekend = null)

fun WeeklyPlan.asWeekendOverrides() = WeekendOverrides(shortsDailyLimit, forceReadEnabled, forceReadEveryMin)
