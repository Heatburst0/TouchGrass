package com.example.touchgrass.features.weeklyplan.ui

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.example.touchgrass.core.discipline.PlanField
import com.example.touchgrass.core.discipline.WeeklyLock
import com.example.touchgrass.core.discipline.WeeklyPlan
import com.example.touchgrass.core.discipline.editDays
import com.example.touchgrass.core.discipline.forDay
import com.example.touchgrass.core.discipline.asDayOverrides
import java.time.DayOfWeek
import com.example.touchgrass.core.rewards.RewardsManager
import com.example.touchgrass.features.focus.AppInfo
import com.example.touchgrass.features.focus.InstalledApps
import com.example.touchgrass.features.weeklyplan.WeeklyPlanRepository
import com.example.touchgrass.features.weeklyplan.WeeklyPlanState
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import javax.inject.Inject

@HiltViewModel
class WeeklyPlanViewModel @Inject constructor(
    private val repo: WeeklyPlanRepository,
    rewards: RewardsManager,
    private val installedApps: InstalledApps
) : ViewModel() {
    val state: StateFlow<WeeklyPlanState> = repo.state
    val points: StateFlow<Int> = rewards.pointsBalance
    val readingProgress: StateFlow<Int?> = repo.readingProgress
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), null)
    val apps = MutableStateFlow<List<AppInfo>>(emptyList())
    val message = MutableStateFlow<String?>(null)

    init {
        viewModelScope.launch { apps.value = installedApps.launchable() }
    }

    fun refresh() = repo.refresh()
    fun label(pkg: String): String = installedApps.label(pkg)

    /** One entry point for every card; a refused loosening explains itself. */
    fun edit(field: PlanField, transform: (WeeklyPlan) -> WeeklyPlan) {
        viewModelScope.launch {
            if (field in repo.update(transform).refused) {
                message.value = "Locked by your plan — request an unlock to loosen this."
            }
        }
    }

    fun editDays(field: PlanField, days: Set<DayOfWeek>, transform: (WeeklyPlan) -> WeeklyPlan) {
        edit(field) { it.editDays(days, setOf(field), transform) }
    }

    fun copyToWeekend() {
        viewModelScope.launch {
            val result = repo.update { plan ->
                val rules = plan.forDay(DayOfWeek.MONDAY).asDayOverrides()
                plan.copy(dayOverrides = plan.dayOverrides + mapOf(
                    DayOfWeek.SATURDAY to rules, DayOfWeek.SUNDAY to rules
                ))
            }
            if (result.refused.isNotEmpty()) message.value = "Some weekend rules are locked — request an unlock to loosen them."
        }
    }

    fun lockPlan(throughWeekend: Boolean) {
        viewModelScope.launch { repo.lockPlan(throughWeekend) }
    }

    fun extendThroughWeekend() = viewModelScope.launch { repo.extendThroughWeekend() }

    fun requestUnlock(field: PlanField) {
        viewModelScope.launch {
            message.value = when {
                repo.requestUnlock(field) -> "Unlock requested — you can loosen it in 24 h."
                points.value < WeeklyLock.UNLOCK_COST_POINTS ->
                    "You need ${WeeklyLock.UNLOCK_COST_POINTS} pts to unlock (you have ${points.value})."
                else -> "Couldn't request an unlock right now."
            }
        }
    }
}
