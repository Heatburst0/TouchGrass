package com.example.touchgrass.features.weeklyplan.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.touchgrass.core.discipline.PlanField
import com.example.touchgrass.core.discipline.WeeklyPlan
import com.example.touchgrass.core.discipline.forDay
import com.example.touchgrass.features.focus.ui.AppPickerDialog
import com.example.touchgrass.features.weeklyplan.WeeklyPlanState
import com.example.touchgrass.ui.components.ValueSlider
import com.example.touchgrass.ui.theme.TextSecondary
import java.time.DayOfWeek

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun DailyPlanCards(
    state: WeeklyPlanState,
    days: Set<DayOfWeek>,
    viewModel: WeeklyPlanViewModel,
    onUnlock: (PlanField) -> Unit
) {
    val first = days.minByOrNull { it.value } ?: return
    val plan = state.plan.forDay(first)
    val covered = days intersect state.window.coveredDays
    val ceilings = covered.map { state.ceiling.forDay(it) }
    val dailyState = state.copy(window = state.window.copy(locked = state.locked && covered.isNotEmpty()))
    fun canLoosen(field: PlanField) = !dailyState.locked || field in state.readyUnlocks
    fun edit(field: PlanField, transform: (WeeklyPlan) -> WeeklyPlan) = viewModel.editDays(field, days, transform)
    fun mixed(value: (WeeklyPlan) -> Any) = days.map { value(state.plan.forDay(it)) }.distinct().size > 1
    val status: @Composable (PlanField) -> Unit = { field ->
        FieldLockStatus(dailyState, field) { onUnlock(field) }
    }
    val note: @Composable (Boolean) -> Unit = { show ->
        if (show) Text("Mixed — editing applies to all selected", color = TextSecondary, fontSize = 11.sp)
    }
    val shortsMax = ceilings.minOfOrNull { it.shortsDailyLimit }
    PlanCard("Shorts daily limit", "Videos per selected day", { status(PlanField.SHORTS_LIMIT) }) {
        note(mixed { it.shortsDailyLimit })
        ValueSlider(
            label = "Videos a day", value = plan.shortsDailyLimit, range = 1..50,
            onValueChange = { value -> edit(PlanField.SHORTS_LIMIT) { it.copy(shortsDailyLimit = value) } },
            lockedMax = if (canLoosen(PlanField.SHORTS_LIMIT)) null else shortsMax,
            lockReason = weeklyLockHint(dailyState, PlanField.SHORTS_LIMIT, LockDirection.DOWN, shortsMax?.toString(), days)
        )
    }
    val enabledCeiling = ceilings.any { it.forceReadEnabled }
    val intervalMax = ceilings.filter { it.forceReadEnabled }.minOfOrNull { it.forceReadEveryMin }
    PlanCard("Force read", "Your book takes over after entertainment time", { status(PlanField.FORCE_READ_ENABLED) }) {
        note(mixed { it.forceReadEnabled to it.forceReadEveryMin })
        SwitchRow("Force-read mode", plan.forceReadEnabled,
            !plan.forceReadEnabled || !enabledCeiling || canLoosen(PlanField.FORCE_READ_ENABLED)) { on ->
            edit(PlanField.FORCE_READ_ENABLED) { it.copy(forceReadEnabled = on) }
        }
        status(PlanField.FORCE_READ_INTERVAL)
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            listOf("30m" to 30, "1h" to 60, "2h" to 120, "3h" to 180).forEach { (label, minutes) ->
                ChoiceChip(label, plan.forceReadEveryMin == minutes,
                    canLoosen(PlanField.FORCE_READ_INTERVAL) || intervalMax == null || minutes <= intervalMax) {
                    edit(PlanField.FORCE_READ_INTERVAL) { it.copy(forceReadEveryMin = minutes) }
                }
            }
        }
        if (intervalMax != null) weeklyLockHint(dailyState, PlanField.FORCE_READ_INTERVAL, LockDirection.DOWN,
            "${intervalMax}m", days)?.let { Text(it, color = TextSecondary, fontSize = 11.sp) }
    }
    var pickerOpen by remember { mutableStateOf(false) }
    val apps by viewModel.apps.collectAsState()
    val requiredApps = ceilings.flatMap { it.blockedPackages }.toSet()
    PlanCard("Blocked during focus", "Apps every focus session blocks on selected days", { status(PlanField.BLOCKED_APPS) }) {
        note(mixed { it.blockedPackages })
        BlockedApps(plan.blockedPackages, viewModel::label,
            { it !in requiredApps || canLoosen(PlanField.BLOCKED_APPS) },
            { pkg -> edit(PlanField.BLOCKED_APPS) { it.copy(blockedPackages = plan.blockedPackages - pkg) } },
            { pickerOpen = true })
        weeklyLockHint(dailyState, PlanField.BLOCKED_APPS, LockDirection.UP, "${requiredApps.size} committed apps", days)
            ?.let { Text(it, color = TextSecondary, fontSize = 11.sp) }
    }
    if (pickerOpen) {
        AppPickerDialog(
            apps = apps, labelOf = viewModel::label, initiallySelected = plan.blockedPackages,
            lockedPackages = if (canLoosen(PlanField.BLOCKED_APPS)) emptySet() else requiredApps,
            onDismiss = { pickerOpen = false },
            onConfirm = { chosen ->
                edit(PlanField.BLOCKED_APPS) { it.copy(blockedPackages = chosen) }
                pickerOpen = false
            }
        )
    }
}
