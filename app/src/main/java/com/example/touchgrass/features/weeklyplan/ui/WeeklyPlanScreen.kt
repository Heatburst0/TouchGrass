package com.example.touchgrass.features.weeklyplan.ui

import com.example.touchgrass.features.worktargets.WorkTargetUsage
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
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
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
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
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.hilt.navigation.compose.hiltViewModel
import com.example.touchgrass.core.discipline.PlanField
import com.example.touchgrass.core.discipline.WeeklyLock
import com.example.touchgrass.features.focus.ui.AppPickerDialog
import com.example.touchgrass.features.reading.ui.PointsChip
import com.example.touchgrass.presentation.tools.NUDGE_INTERVAL_CHOICES
import com.example.touchgrass.ui.components.BackTopBar
import com.example.touchgrass.ui.components.ValueSlider
import com.example.touchgrass.ui.theme.AmberWarn
import com.example.touchgrass.ui.theme.GrassGreen
import com.example.touchgrass.ui.theme.Ink
import com.example.touchgrass.ui.theme.InkBorder
import com.example.touchgrass.ui.theme.TextPrimary
import com.example.touchgrass.ui.theme.TextSecondary
import kotlinx.coroutines.delay

private const val SHORTS_MIN = 1
private const val SHORTS_MAX = 50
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
    val apps by viewModel.apps.collectAsState()
    val message by viewModel.message.collectAsState()
    var confirmLock by remember { mutableStateOf(false) }
    var unlockField by remember { mutableStateOf<PlanField?>(null) }
    var pickerOpen by remember { mutableStateOf(false) }

    // Keep the countdown, the weekend switch and unlock readiness fresh.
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
            .verticalScroll(rememberScrollState())
            .padding(20.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        BackTopBar(
            title = "Weekly plan",
            subtitle = "Choose your rules and when to lock them",
            onBack = onBack,
            trailing = { PointsChip(points) }
        )

        StatusBanner(state)
        Text(if (state.weekendToday && plan.weekend != null) "Today: weekend rules" else "Today: weekday rules", color = TextSecondary, fontSize = 12.sp)

        PlanCard("Force read", "Your book takes over after entertainment time", { lockStatus(PlanField.FORCE_READ_ENABLED) }) {
            SwitchRow(
                label = "Force-read mode",
                checked = plan.forceReadEnabled,
                enabled = !plan.forceReadEnabled || !ceiling.forceReadEnabled || canLoosen(PlanField.FORCE_READ_ENABLED),
                onChange = { on -> viewModel.edit(PlanField.FORCE_READ_ENABLED) { it.copy(forceReadEnabled = on) } }
            )
            Spacer(Modifier.height(10.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text("Every", color = TextSecondary, fontSize = 11.sp, fontWeight = FontWeight.SemiBold)
                lockStatus(PlanField.FORCE_READ_INTERVAL)
            }
            Spacer(Modifier.height(6.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                NUDGE_INTERVAL_CHOICES.forEach { (label, minutes) ->
                    ChoiceChip(
                        label = label,
                        selected = plan.forceReadEveryMin == minutes,
                        enabled = minutes <= ceiling.forceReadEveryMin || !ceiling.forceReadEnabled || canLoosen(PlanField.FORCE_READ_INTERVAL),
                        onClick = { viewModel.edit(PlanField.FORCE_READ_INTERVAL) { it.copy(forceReadEveryMin = minutes) } }
                    )
                }
            }
        }

        PlanCard("Shorts daily limit", "Blocks Shorts after this many videos", { lockStatus(PlanField.SHORTS_LIMIT) }) {
            ValueSlider(
                label = "Videos a day",
                value = plan.shortsDailyLimit,
                range = SHORTS_MIN..SHORTS_MAX,
                onValueChange = { v -> viewModel.edit(PlanField.SHORTS_LIMIT) { it.copy(shortsDailyLimit = v) } },
                lockedMax = if (canLoosen(PlanField.SHORTS_LIMIT)) null else ceiling.shortsDailyLimit,
                lockReason = weeklyLockHint(state, PlanField.SHORTS_LIMIT, LockDirection.DOWN, "${ceiling.shortsDailyLimit}")
            )
        }

        WeekendPlanCard(state, viewModel, onUnlock = { unlockField = PlanField.WEEKEND })

        PlanCard("Blocked during focus", "Apps every focus session blocks", { lockStatus(PlanField.BLOCKED_APPS) }) {
            BlockedApps(
                packages = plan.blockedPackages,
                labelOf = viewModel::label,
                isRemovable = { pkg -> pkg !in ceiling.blockedPackages || canLoosen(PlanField.BLOCKED_APPS) },
                onRemove = { pkg -> viewModel.edit(PlanField.BLOCKED_APPS) { it.copy(blockedPackages = it.blockedPackages - pkg) } },
                onAdd = { pickerOpen = true }
            )
        }

        PlanCard("Reading", "Pages to read this week (0 = no target)", { lockStatus(PlanField.WEEKLY_PAGES) }) {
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
            "−10 pts every 30 min while TouchGrass tracking is switched off",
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
            "Minimum weekly time in a laptop app or project, e.g. VS Code on TouchGrass",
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

        if (!state.locked) {
            Button(
                onClick = { confirmLock = true },
                modifier = Modifier.fillMaxWidth().height(52.dp),
                shape = RoundedCornerShape(16.dp),
                colors = ButtonDefaults.buttonColors(containerColor = GrassGreen, contentColor = Ink)
            ) {
                Text("Lock plan", fontSize = 15.sp, fontWeight = FontWeight.Bold)
            }
        }
        if (state.locked && !state.window.coversWeekend) {
            TextButton(onClick = { viewModel.extendThroughWeekend() }, modifier = Modifier.fillMaxWidth()) {
                Text("Extend through the weekend", color = GrassGreen)
            }
        }
        Text(
            "While locked you can always make things stricter. Loosening a setting costs " +
                "${WeeklyLock.UNLOCK_COST_POINTS} pts and takes effect after a 24 h wait.",
            color = TextSecondary, fontSize = 12.sp, lineHeight = 16.sp, textAlign = TextAlign.Center,
            modifier = Modifier.fillMaxWidth()
        )
        Spacer(Modifier.height(8.dp))
    }

    if (confirmLock) {
        LockPlanDialog(onDismiss = { confirmLock = false }, onLock = {
            viewModel.lockPlan(it)
            confirmLock = false
        })
    }

    unlockField?.let { field ->
        AlertDialog(
            onDismissRequest = { unlockField = null },
            title = { Text("Request an unlock?") },
            text = {
                Text(
                    "Spend ${WeeklyLock.UNLOCK_COST_POINTS} pts (you have $points). After 24 h you can loosen " +
                        "this setting once. Unused unlocks expire when this lock ends."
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

    if (pickerOpen) {
        AppPickerDialog(
            apps = apps,
            labelOf = viewModel::label,
            initiallySelected = plan.blockedPackages,
            lockedPackages = if (canLoosen(PlanField.BLOCKED_APPS)) emptySet() else ceiling.blockedPackages,
            onDismiss = { pickerOpen = false },
            onConfirm = { chosen ->
                viewModel.edit(PlanField.BLOCKED_APPS) { it.copy(blockedPackages = chosen) }
                pickerOpen = false
            }
        )
    }
}
