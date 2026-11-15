package com.example.touchgrass.features.weeklyplan

import com.example.touchgrass.core.discipline.LockWindow
import com.example.touchgrass.core.discipline.PlanField
import com.example.touchgrass.core.discipline.WeeklyPlan
import com.example.touchgrass.core.discipline.effective
import com.example.touchgrass.core.discipline.isWeekend
import java.time.Instant
import java.time.ZoneId

/** What the UI needs: the plan, whether it's committed, the lock, and unlock requests. */
data class WeeklyPlanState(
    val committed: Boolean,
    val plan: WeeklyPlan,
    val window: LockWindow,
    val pendingUnlocks: Map<PlanField, Long>, // field -> when the paid unlock becomes ready
    val readyUnlocks: Set<PlanField>,
    val asOfMs: Long, // trusted "now" these values were computed at (for countdowns)
    /** This lock's bound: while locked, settings move freely between it and stricter. */
    val ceiling: WeeklyPlan = plan,
    val zone: ZoneId = ZoneId.systemDefault()
) {
    /** Only an active manual lock restricts edits. */
    val locked: Boolean get() = window.locked
    val weekendToday: Boolean get() = isWeekend(Instant.ofEpochMilli(asOfMs), zone)
    val effectivePlan: WeeklyPlan get() = plan.effective(Instant.ofEpochMilli(asOfMs), zone)
    val effectiveCeiling: WeeklyPlan get() = ceiling.effective(Instant.ofEpochMilli(asOfMs), zone)
    fun fieldLocked(field: PlanField): Boolean = locked && (field != PlanField.WEEKEND || window.coversWeekend)
}

/** Result of a change: what was saved, and which requested loosenings were refused. */
data class PlanUpdate(val saved: WeeklyPlan, val refused: Set<PlanField>)
