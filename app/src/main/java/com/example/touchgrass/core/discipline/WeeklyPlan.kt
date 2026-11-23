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
    val dayOverrides: Map<DayOfWeek, DayOverrides> = emptyMap()
)

/** Independently locked commitment fields. */
enum class PlanField {
    FORCE_READ_ENABLED, FORCE_READ_INTERVAL, SHORTS_LIMIT, BLOCKED_APPS,
    WEEKLY_PAGES, ACCESSIBILITY_PENALTY, FOCUS_QUOTAS
}

/** Null values inherit the default rule. */
data class DayOverrides(
    val shortsDailyLimit: Int? = null,
    val forceReadEnabled: Boolean? = null,
    val forceReadEveryMin: Int? = null,
    val blockedPackages: Set<String>? = null
)

fun WeeklyPlan.forDay(day: DayOfWeek): WeeklyPlan = copy(
    shortsDailyLimit = dayOverrides[day]?.shortsDailyLimit ?: shortsDailyLimit,
    forceReadEnabled = dayOverrides[day]?.forceReadEnabled ?: forceReadEnabled,
    forceReadEveryMin = dayOverrides[day]?.forceReadEveryMin ?: forceReadEveryMin,
    blockedPackages = dayOverrides[day]?.blockedPackages ?: blockedPackages,
    dayOverrides = emptyMap()
)

fun WeeklyPlan.effective(now: Instant, zone: ZoneId): WeeklyPlan = forDay(now.atZone(zone).dayOfWeek)

fun WeeklyPlan.asDayOverrides() = DayOverrides(shortsDailyLimit, forceReadEnabled, forceReadEveryMin, blockedPackages)

/** Only changed fields become overrides; other fields continue to inherit. */
fun WeeklyPlan.editDays(days: Set<DayOfWeek>, fields: Set<PlanField> = emptySet(), transform: (WeeklyPlan) -> WeeklyPlan): WeeklyPlan {
    val reference = forDay(days.minByOrNull { it.value } ?: return this)
    val changed = transform(reference)
    fun override(old: DayOverrides, clear: Boolean) = old.copy(
        shortsDailyLimit = if (PlanField.SHORTS_LIMIT in fields || changed.shortsDailyLimit != reference.shortsDailyLimit) {
            if (clear) null else changed.shortsDailyLimit
        } else old.shortsDailyLimit,
        forceReadEnabled = if (PlanField.FORCE_READ_ENABLED in fields || changed.forceReadEnabled != reference.forceReadEnabled) {
            if (clear) null else changed.forceReadEnabled
        } else old.forceReadEnabled,
        forceReadEveryMin = if (PlanField.FORCE_READ_INTERVAL in fields || changed.forceReadEveryMin != reference.forceReadEveryMin) {
            if (clear) null else changed.forceReadEveryMin
        } else old.forceReadEveryMin,
        blockedPackages = if (PlanField.BLOCKED_APPS in fields || changed.blockedPackages != reference.blockedPackages) {
            if (clear) null else changed.blockedPackages
        } else old.blockedPackages
    )
    if (days.size == 7) {
        val base = copy(
            shortsDailyLimit = if (PlanField.SHORTS_LIMIT in fields || changed.shortsDailyLimit != reference.shortsDailyLimit) changed.shortsDailyLimit else shortsDailyLimit,
            forceReadEnabled = if (PlanField.FORCE_READ_ENABLED in fields || changed.forceReadEnabled != reference.forceReadEnabled) changed.forceReadEnabled else forceReadEnabled,
            forceReadEveryMin = if (PlanField.FORCE_READ_INTERVAL in fields || changed.forceReadEveryMin != reference.forceReadEveryMin) changed.forceReadEveryMin else forceReadEveryMin,
            blockedPackages = if (PlanField.BLOCKED_APPS in fields || changed.blockedPackages != reference.blockedPackages) changed.blockedPackages else blockedPackages
        )
        return base.copy(dayOverrides = dayOverrides.mapValues { override(it.value, true) }.filterValues { it != DayOverrides() })
    }
    return copy(dayOverrides = (dayOverrides + days.associateWith {
        override(dayOverrides[it] ?: DayOverrides(), false)
    }).filterValues { it != DayOverrides() })
}
