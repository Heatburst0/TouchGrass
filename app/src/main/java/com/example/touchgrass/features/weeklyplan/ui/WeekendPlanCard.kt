package com.example.touchgrass.features.weeklyplan.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.unit.dp
import com.example.touchgrass.core.discipline.PlanField
import com.example.touchgrass.core.discipline.WeeklyLock
import com.example.touchgrass.core.discipline.WeeklyPlan
import com.example.touchgrass.core.discipline.asWeekendOverrides
import com.example.touchgrass.core.discipline.weekendPlan
import com.example.touchgrass.features.weeklyplan.WeeklyPlanState
import com.example.touchgrass.presentation.tools.NUDGE_INTERVAL_CHOICES
import com.example.touchgrass.ui.components.ValueSlider
import com.example.touchgrass.ui.theme.GrassGreen

@Composable
internal fun WeekendPlanCard(state: WeeklyPlanState, viewModel: WeeklyPlanViewModel, onUnlock: () -> Unit) {
    val plan = state.plan
    val weekend = plan.weekendPlan()
    val ceiling = state.ceiling.weekendPlan()
    val canLoosen = !state.fieldLocked(PlanField.WEEKEND) || PlanField.WEEKEND in state.readyUnlocks
    fun edit(transform: (WeeklyPlan) -> WeeklyPlan) {
        viewModel.edit(PlanField.WEEKEND) { it.copy(weekend = transform(it.weekendPlan()).asWeekendOverrides()) }
    }
    val withoutOverride = plan.copy(weekend = null)
    val canDisable = canLoosen || PlanField.WEEKEND !in WeeklyLock.looseningFields(state.ceiling, withoutOverride, true)

    PlanCard("Weekend", "Saturday and Sunday can have their own rules", {
        FieldLockStatus(state, PlanField.WEEKEND, onUnlock)
    }) {
        SwitchRow("Different rules on weekends", plan.weekend != null, plan.weekend == null || canDisable) { on ->
            viewModel.edit(PlanField.WEEKEND) {
                it.copy(weekend = if (on) it.weekendPlan().asWeekendOverrides() else null)
            }
        }
        if (plan.weekend != null) {
            ValueSlider(
                label = "Videos a day", value = weekend.shortsDailyLimit, range = 1..50,
                onValueChange = { value -> edit { it.copy(shortsDailyLimit = value) } },
                lockedMax = if (canLoosen) null else ceiling.shortsDailyLimit,
                lockReason = weeklyLockHint(state, PlanField.WEEKEND, LockDirection.DOWN, "${ceiling.shortsDailyLimit}")
            )
            SwitchRow("Force-read mode", weekend.forceReadEnabled,
                !weekend.forceReadEnabled || !ceiling.forceReadEnabled || canLoosen) { on ->
                edit { it.copy(forceReadEnabled = on) }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                NUDGE_INTERVAL_CHOICES.forEach { (label, minutes) ->
                    ChoiceChip(label, weekend.forceReadEveryMin == minutes,
                        minutes <= ceiling.forceReadEveryMin || !ceiling.forceReadEnabled || canLoosen) {
                        edit { it.copy(forceReadEveryMin = minutes) }
                    }
                }
            }
        }
    }
}

@Composable
internal fun LockPlanDialog(onDismiss: () -> Unit, onLock: (Boolean) -> Unit) {
    var throughWeekend by remember { mutableStateOf(false) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Lock this plan?") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                ChoiceChip("Until the weekend", !throughWeekend, true) { throughWeekend = false }
                ChoiceChip("Through the weekend", throughWeekend, true) { throughWeekend = true }
                Text(
                    if (throughWeekend) "Locks until the next Monday at 00:00, including weekend rules."
                    else "Locks until the next Saturday at 00:00. On Saturday or Sunday, this means the coming Saturday. Weekend rules stay editable."
                )
                Text(
                    "You can tighten rules freely and return to the values set when locking. Loosening past them costs " +
                        "${WeeklyLock.UNLOCK_COST_POINTS} pts and a 24 h wait. The lock can be extended, never shortened. " +
                        "When it ends, the plan stays editable until you lock it again."
                )
            }
        },
        confirmButton = { TextButton(onClick = { onLock(throughWeekend) }) { Text("Lock plan", color = GrassGreen) } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Not yet") } }
    )
}
