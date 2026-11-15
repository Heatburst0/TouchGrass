package com.example.touchgrass.features.weeklyplan

import com.example.touchgrass.core.discipline.PlanField
import com.example.touchgrass.core.discipline.UnlockRequest
import com.example.touchgrass.core.discipline.WeeklyPlan
import com.example.touchgrass.core.discipline.WeekendOverrides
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
    weekend?.let { WeekendDto(it.shortsDailyLimit, it.forceReadEnabled, it.forceReadEveryMin) }
)

internal fun PlanDto.toDomain() = WeeklyPlan(
    forceReadEnabled, forceReadEveryMin, shortsDailyLimit, blockedPackages.toSet(),
    weeklyReadingPages, accessibilityPenaltyEnabled, focusQuotaMinutes,
    weekend?.let { WeekendOverrides(it.shortsDailyLimit, it.forceReadEnabled, it.forceReadEveryMin) }
)

internal fun UnlockRequest.toDto() = UnlockDto(field.name, requestedAtMs)

internal fun UnlockDto.toDomain() = UnlockRequest(PlanField.valueOf(field), requestedAtMs)

internal fun Snapshot.toCache() = CacheDto(
    committed, plan.toDto(), unlocks.map { it.toDto() },
    anchor?.let { AnchorDto(it.serverMs, it.elapsedMs, it.boot) },
    pendingPush, zoneId, ownerId, ceiling?.toDto(), ceilingWeekEndMs, lockedUntilMs
)

internal fun CacheDto.toDomain() = Snapshot(
    committed, plan.toDomain(),
    unlocks.mapNotNull { runCatching { it.toDomain() }.getOrNull() },
    anchor?.let { Anchor(it.serverMs, it.elapsedMs, it.boot) },
    pendingPush, zoneId, ownerId, ceiling?.toDomain(), ceilingWeekEndMs, lockedUntilMs
)

