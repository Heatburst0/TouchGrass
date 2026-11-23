package com.example.touchgrass.features.weeklyplan.ui

import com.example.touchgrass.features.worktargets.WorkTargetUsage
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.hilt.navigation.compose.hiltViewModel
import com.example.touchgrass.core.discipline.PlanField
import com.example.touchgrass.core.discipline.WeeklyLock
import com.example.touchgrass.features.reading.ui.PointsChip
import com.example.touchgrass.ui.components.BackTopBar
import com.example.touchgrass.ui.components.ValueSlider
import com.example.touchgrass.ui.theme.AmberWarn
import com.example.touchgrass.ui.theme.GrassGreen
import com.example.touchgrass.ui.theme.Ink
import com.example.touchgrass.ui.theme.InkBorder
import com.example.touchgrass.ui.theme.TextPrimary
import com.example.touchgrass.ui.theme.TextSecondary
import kotlinx.coroutines.delay

private const val PAGES_STEP = 1 // any page count, like the Shorts limit
private const val PAGES_MAX = 500
private const val REFRESH_MS = 30_000L

/** Where every weekly-lockable setting lives together (each feature also edits its own). */
@Composable
fun WeeklyPlanScreen(
    onOpenWorkTargets: () -> Unit = {},
    onBack: () -> Unit = {},
    viewModel: WeeklyPlanViewModel = hiltViewModel()
) {
    val state by viewModel.state.collectAsState()
    val points by viewModel.points.collectAsState()
    val pagesRead by viewModel.readingProgress.collectAsState()
    val message by viewModel.message.collectAsState()
    var selectedDays by remember { mutableStateOf(WORKDAYS) }
    var unlockField by remember { mutableStateOf<PlanField?>(null) }

    // Keep the countdown, daily rules and unlock readiness fresh.
    LaunchedEffect(Unit) {
        while (true) {
            viewModel.refresh()
            delay(REFRESH_MS)
        }
    }
    LockMessageToast(message) { viewModel.message.value = null }

    val plan = state.plan
    // While locked, values can move freely between the original bound and stricter.
    val ceiling = state.ceiling
    val canLoosen = { field: PlanField -> !state.locked || field in state.readyUnlocks }
    val lockStatus: @Composable (PlanField) -> Unit = { field ->
        FieldLockStatus(state, field, onRequest = { unlockField = field })
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(Ink)
            .statusBarsPadding()
            .padding(20.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        BackTopBar(
            title = "Weekly plan",
            subtitle = "Choose your rules and when to lock them",
            onBack = onBack,
            trailing = { PointsChip(points) }
        )

        DayTray(state, selectedDays, { selectedDays = it }, viewModel::copyToWeekend)
        Column(
            modifier = Modifier.weight(1f).verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            DailyPlanCards(state, selectedDays, viewModel) { unlockField = it }

            PlanCard("Reading", "Weekly · applies to the whole week (0 = no target)", { lockStatus(PlanField.WEEKLY_PAGES) }) {
                ValueSlider(
                    label = "Pages this week",
                    value = plan.weeklyReadingPages,
                    range = 0..PAGES_MAX,
                    step = PAGES_STEP,
                    format = { if (it == 0) "Off" else "$it" },
                    onValueChange = { v -> viewModel.edit(PlanField.WEEKLY_PAGES) { it.copy(weeklyReadingPages = v) } },
                    lockedMin = if (canLoosen(PlanField.WEEKLY_PAGES)) null else ceiling.weeklyReadingPages,
                    lockReason = weeklyLockHint(state, PlanField.WEEKLY_PAGES, LockDirection.UP, "${ceiling.weeklyReadingPages} pages")
                )
                val read = pagesRead
                if (plan.weeklyReadingPages > 0 && read != null) {
                    Spacer(Modifier.height(10.dp))
                    LinearProgressIndicator(
                        progress = { (read.toFloat() / plan.weeklyReadingPages).coerceIn(0f, 1f) },
                        modifier = Modifier.fillMaxWidth().height(6.dp).clip(RoundedCornerShape(50)),
                        color = GrassGreen,
                        trackColor = InkBorder
                    )
                    Spacer(Modifier.height(4.dp))
                    Text("$read / ${plan.weeklyReadingPages} read this week", color = TextSecondary, fontSize = 11.sp)
                }
            }

            PlanCard(
                "Accessibility guard",
                "Weekly - applies to the whole week; 10 pts every 30 min while tracking is off",
                { lockStatus(PlanField.ACCESSIBILITY_PENALTY) }
            ) {
                SwitchRow(
                    label = "Charge for switching tracking off",
                    checked = plan.accessibilityPenaltyEnabled,
                    enabled = !plan.accessibilityPenaltyEnabled || !ceiling.accessibilityPenaltyEnabled || canLoosen(PlanField.ACCESSIBILITY_PENALTY),
                    onChange = { on -> viewModel.edit(PlanField.ACCESSIBILITY_PENALTY) { it.copy(accessibilityPenaltyEnabled = on) } }
                )
            }

            PlanCard(
                "Focus quotas",
                "Weekly · applies to the whole week",
                { lockStatus(PlanField.FOCUS_QUOTAS) }
            ) {
                val quotas = plan.focusQuotaMinutes.values.filter { it > 0 }
                Text(
                    if (quotas.isEmpty()) "No quotas yet"
                    else "${quotas.size} quota${if (quotas.size == 1) "" else "s"} · ${WorkTargetUsage.formatMinutes(quotas.sum())} a week",
                    color = TextPrimary, fontSize = 13.sp
                )
                Spacer(Modifier.height(8.dp))
                Text(
                    "Manage work targets ›",
                    color = GrassGreen, fontSize = 13.sp, fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.clickable(onClick = onOpenWorkTargets)
                )
            }

            Spacer(Modifier.height(8.dp))
        }
        PlanLockBar(state, viewModel::lockPlan, viewModel::extendThroughWeekend)
    }

    unlockField?.let { field ->
        AlertDialog(
            onDismissRequest = { unlockField = null },
            title = { Text("Request an unlock?") },
            text = {
                Text(
                    "Spend ${WeeklyLock.UNLOCK_COST_POINTS} pts (you have $points). After 24 h you can loosen " +
                        "this setting across all covered days once. Unused unlocks expire when this lock ends."
                )
            },
            confirmButton = {
                TextButton(onClick = { viewModel.requestUnlock(field); unlockField = null }) {
                    Text("Spend ${WeeklyLock.UNLOCK_COST_POINTS} pts", color = AmberWarn)
                }
            },
            dismissButton = { TextButton(onClick = { unlockField = null }) { Text("Cancel") } }
        )
    }

}
