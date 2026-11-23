package com.example.touchgrass.features.weeklyplan.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.touchgrass.features.weeklyplan.WeeklyPlanState
import com.example.touchgrass.ui.theme.AmberWarn
import com.example.touchgrass.ui.theme.GrassGreen
import com.example.touchgrass.ui.theme.Ink
import com.example.touchgrass.ui.theme.InkBorder
import com.example.touchgrass.ui.theme.InkElevated
import com.example.touchgrass.ui.theme.TextPrimary
import com.example.touchgrass.ui.theme.TextSecondary
import java.time.DayOfWeek
import java.time.format.TextStyle
import java.util.Locale

internal val WORKDAYS = DayOfWeek.values().take(5).toSet()
internal val WEEKEND_DAYS = setOf(DayOfWeek.SATURDAY, DayOfWeek.SUNDAY)
internal val ALL_DAYS = DayOfWeek.values().toSet()

internal fun dayName(day: DayOfWeek): String = day.getDisplayName(TextStyle.FULL, Locale.getDefault())
private fun shortDay(day: DayOfWeek) = day.getDisplayName(TextStyle.SHORT, Locale.getDefault())

@Composable
internal fun DayTray(
    state: WeeklyPlanState,
    selected: Set<DayOfWeek>,
    onSelect: (Set<DayOfWeek>) -> Unit,
    onCopy: () -> Unit
) {
    var custom by remember { mutableStateOf(false) }
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            listOf("Workdays" to WORKDAYS, "Weekend" to WEEKEND_DAYS, "Every day" to ALL_DAYS, "Custom" to null)
                .forEach { (label, days) ->
                    val active = if (days == null) custom else !custom && selected == days
                    Text(
                        label, color = if (active) Ink else TextSecondary, fontSize = 11.sp,
                        modifier = Modifier.weight(1f).clip(CircleShape)
                            .background(if (active) GrassGreen else InkElevated)
                            .clickable { custom = days == null; if (days != null) onSelect(days) }
                            .padding(horizontal = 4.dp, vertical = 9.dp),
                        textAlign = TextAlign.Center
                    )
                }
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            DayOfWeek.values().forEach { day ->
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Box(
                        modifier = Modifier.size(36.dp).clip(CircleShape)
                            .background(if (day in selected) GrassGreen else InkElevated)
                            .border(1.dp, if (day in selected) GrassGreen else InkBorder, CircleShape)
                            .clickable {
                                custom = true
                                onSelect(if (day in selected && selected.size > 1) selected - day else selected + day)
                            }, contentAlignment = Alignment.Center
                    ) {
                        Text(day.name.take(1), color = if (day in selected) Ink else TextPrimary, fontWeight = FontWeight.Bold)
                        if (day in state.plan.dayOverrides) {
                            Box(Modifier.align(Alignment.TopEnd).padding(4.dp).size(4.dp).background(AmberWarn, CircleShape))
                        }
                    }
                    Box(Modifier.padding(top = 3.dp).size(4.dp).background(
                        if (day == state.today.dayOfWeek) GrassGreen else Ink, CircleShape
                    ))
                }
            }
        }
        val editing = when (selected) {
            WORKDAYS -> "Editing Mon–Fri"
            WEEKEND_DAYS -> "Editing Sat & Sun"
            ALL_DAYS -> "Editing every day"
            else -> if (selected.size == 1) "Editing ${dayName(selected.first())} only"
                else "Editing " + selected.sortedBy { it.value }.joinToString { shortDay(it) }
        }
        val others = state.plan.dayOverrides.keys - selected
        Text(editing + if (others.isNotEmpty()) " · ${others.sortedBy { it.value }.joinToString { shortDay(it) }} have their own rules" else "",
            color = TextSecondary, fontSize = 11.sp)
        if (selected == WORKDAYS) {
            Text("Copy to weekend (from Monday)", color = GrassGreen, fontSize = 12.sp,
                modifier = Modifier.clickable(onClick = onCopy))
        }
        val today = state.effectivePlan
        Text("Today: ${dayName(state.today.dayOfWeek)} · ${today.shortsDailyLimit} Shorts · force read ${if (today.forceReadEnabled) "every ${today.forceReadEveryMin}m" else "off"} · ${today.blockedPackages.size} blocked apps",
            color = TextSecondary, fontSize = 11.sp)
    }
}

@Composable
internal fun PlanLockBar(state: WeeklyPlanState, onLock: (Boolean) -> Unit, onExtend: () -> Unit) {
    var throughSunday by remember { mutableStateOf(false) }
    Column(Modifier.fillMaxWidth().background(Ink), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        if (state.locked) {
            Text("🔒 Locked until ${state.window.lockedUntil?.let { formatLockTime(it, state.zone) } ?: "resync"} · tighten anytime · loosen 200 pts + 24h",
                color = AmberWarn, fontSize = 12.sp)
            if (!state.window.coversWeekend) {
                TextButton(onClick = onExtend) { Text("Extend through Sunday", color = AmberWarn) }
            }
        } else {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = { onLock(throughSunday) }, modifier = Modifier.weight(1f),
                    colors = ButtonDefaults.buttonColors(containerColor = GrassGreen, contentColor = Ink)) {
                    Text("Lock plan", fontWeight = FontWeight.Bold)
                }
                ChoiceChip(if (throughSunday) "through Sunday" else "until Fri night", false, true) {
                    throughSunday = !throughSunday
                }
            }
            Text("${if (throughSunday) "Next Monday" else "Next Saturday"} 00:00 · extend anytime · never shorten",
                color = TextSecondary, fontSize = 11.sp)
        }
    }
}
