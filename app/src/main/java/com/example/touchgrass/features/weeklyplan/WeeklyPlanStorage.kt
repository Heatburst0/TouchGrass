package com.example.touchgrass.features.weeklyplan

import com.example.touchgrass.core.discipline.PlanField
import com.example.touchgrass.core.discipline.UnlockRequest
import com.example.touchgrass.core.discipline.WeeklyPlan
import com.example.touchgrass.core.discipline.DayOverrides
import java.time.DayOfWeek
import kotlinx.serialization.Serializable

internal data class Anchor(val serverMs: Long, val elapsedMs: Long, val boot: Int)

internal data class Snapshot(
    val committed: Boolean,
    val plan: WeeklyPlan,
    val unlocks: List<UnlockRequest>,
    val anchor: Anchor?,
    val pendingPush: Boolean = false,
    val zoneId: String? = null,  // commitment timezone (changes only take effect when unlocked)
    val ownerId: String? = null, // account the cached plan belongs to
    val ceiling: WeeklyPlan? = null,       // this lock window's bound (see WeeklyLock.ceilingFor)
    val ceilingWeekEndMs: Long? = null,    // which lock it belongs to
    val lockedUntilMs: Long? = null
)

@Serializable
internal data class PlanDto(
    val forceReadEnabled: Boolean = false,
    val forceReadEveryMin: Int = 60,
    val shortsDailyLimit: Int = 20,
    val blockedPackages: List<String> = emptyList(),
    val weeklyReadingPages: Int = 0,
    val accessibilityPenaltyEnabled: Boolean = true,
    val focusQuotaMinutes: Map<String, Int> = emptyMap(),
    val weekend: WeekendDto? = null,
    val dayOverrides: Map<String, DayDto> = emptyMap(),
    val lockCeiling: PlanDto? = null,
    val lockCeilingUntilMs: Long? = null
)

@Serializable
internal data class WeekendDto(
    val shortsDailyLimit: Int? = null,
    val forceReadEnabled: Boolean? = null,
    val forceReadEveryMin: Int? = null
)

@Serializable
internal data class DayDto(
    val shortsDailyLimit: Int? = null,
    val forceReadEnabled: Boolean? = null,
    val forceReadEveryMin: Int? = null,
    val blockedPackages: List<String>? = null
)

@Serializable
internal data class UnlockDto(val field: String, val requestedAtMs: Long)

@Serializable
internal data class AnchorDto(val serverMs: Long, val elapsedMs: Long, val boot: Int)

@Serializable
internal data class CacheDto(
    val committed: Boolean = false,
    val plan: PlanDto = PlanDto(),
    val unlocks: List<UnlockDto> = emptyList(),
    val anchor: AnchorDto? = null,
    val pendingPush: Boolean = false,
    val zoneId: String? = null,
    val ownerId: String? = null,
    val ceiling: PlanDto? = null,
    val ceilingWeekEndMs: Long? = null,
    val lockedUntilMs: Long? = null
)

/** weekly_plans row (user_id + updated_at are filled by the database). */
@Serializable
internal data class RemoteWeeklyPlan(
    val plan: PlanDto? = null,
    val committed: Boolean = false,
    val unlock_requests: List<UnlockDto> = emptyList(),
    val timezone: String? = null,
    val locked_until: String? = null
)

internal fun WeeklyPlan.toDto() = PlanDto(
    forceReadEnabled, forceReadEveryMin, shortsDailyLimit, blockedPackages.toList(),
    weeklyReadingPages, accessibilityPenaltyEnabled, focusQuotaMinutes,
    dayOverrides = dayOverrides.mapKeys { it.key.name }.mapValues { (_, day) ->
        DayDto(day.shortsDailyLimit, day.forceReadEnabled, day.forceReadEveryMin, day.blockedPackages?.toList())
    }
)

internal fun PlanDto.toDomain(): WeeklyPlan {
    val legacy = weekend?.let {
        val day = DayOverrides(it.shortsDailyLimit, it.forceReadEnabled, it.forceReadEveryMin)
        mapOf(DayOfWeek.SATURDAY to day, DayOfWeek.SUNDAY to day)
    } ?: emptyMap()
    val days = dayOverrides.mapNotNull { (key, day) ->
        runCatching { DayOfWeek.valueOf(key) }.getOrNull()?.let {
            it to DayOverrides(day.shortsDailyLimit, day.forceReadEnabled, day.forceReadEveryMin, day.blockedPackages?.toSet())
        }
    }.toMap()
    return WeeklyPlan(
        forceReadEnabled, forceReadEveryMin, shortsDailyLimit, blockedPackages.toSet(),
        weeklyReadingPages, accessibilityPenaltyEnabled, focusQuotaMinutes, legacy + days
    )
}

internal fun UnlockRequest.toDto() = UnlockDto(field.name, requestedAtMs)

/** Honor an already paid legacy weekend request for its three original setting kinds. */
internal fun UnlockDto.toDomain(): List<UnlockRequest> {
    val fields = if (field == "WEEKEND") listOf(
        PlanField.SHORTS_LIMIT, PlanField.FORCE_READ_ENABLED, PlanField.FORCE_READ_INTERVAL
    ) else listOfNotNull(runCatching { PlanField.valueOf(field) }.getOrNull())
    return fields.map { UnlockRequest(it, requestedAtMs) }
}

internal fun Snapshot.toCache() = CacheDto(
    committed, plan.toDto(), unlocks.map { it.toDto() },
    anchor?.let { AnchorDto(it.serverMs, it.elapsedMs, it.boot) },
    pendingPush, zoneId, ownerId, ceiling?.toDto(), ceilingWeekEndMs, lockedUntilMs
)

internal fun CacheDto.toDomain() = Snapshot(
    committed, plan.toDomain(),
    unlocks.flatMap { it.toDomain() },
    anchor?.let { Anchor(it.serverMs, it.elapsedMs, it.boot) },
    pendingPush, zoneId, ownerId, ceiling?.toDomain(), ceilingWeekEndMs, lockedUntilMs
)

