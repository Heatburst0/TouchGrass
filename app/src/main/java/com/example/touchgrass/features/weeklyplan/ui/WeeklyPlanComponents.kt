package com.example.touchgrass.features.weeklyplan.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.touchgrass.core.discipline.PlanField
import com.example.touchgrass.features.weeklyplan.WeeklyPlanState
import com.example.touchgrass.ui.theme.AmberWarn
import com.example.touchgrass.ui.theme.GrassGreen
import com.example.touchgrass.ui.theme.Ink
import com.example.touchgrass.ui.theme.InkBorder
import com.example.touchgrass.ui.theme.InkElevated
import com.example.touchgrass.ui.theme.TextPrimary
import com.example.touchgrass.ui.theme.TextSecondary

private const val HOUR_MS = 3_600_000L

@Composable
internal fun StatusBanner(state: WeeklyPlanState) {
    val (color, text) = if (state.locked) {
        AmberWarn to ("Locked until " + (state.window.lockedUntil?.let { formatLockTime(it, state.zone) } ?: "resync"))
    } else {
        TextSecondary to "Not locked — lock it when you're ready"
    }
    val shape = RoundedCornerShape(14.dp)
    Text(
        text = text,
        color = color,
        fontSize = 13.sp,
        lineHeight = 18.sp,
        fontWeight = FontWeight.SemiBold,
        modifier = Modifier
            .fillMaxWidth()
            .clip(shape)
            .background(color.copy(alpha = 0.10f))
            .border(1.dp, color.copy(alpha = 0.35f), shape)
            .padding(14.dp)
    )
}

/** Per-field unlock state while locked: request, waiting, or ready to loosen once. */
@Composable
internal fun FieldLockStatus(state: WeeklyPlanState, field: PlanField, onRequest: () -> Unit) {
    if (!state.fieldLocked(field)) return
    val readyAt = state.pendingUnlocks[field]
    when {
        field in state.readyUnlocks -> Tag("UNLOCKED · 1 CHANGE", GrassGreen)
        readyAt != null -> {
            val hours = ((readyAt - state.asOfMs) / HOUR_MS + 1).coerceAtLeast(1)
            Tag("UNLOCK IN ${hours}H", AmberWarn)
        }
        else -> Tag("REQUEST UNLOCK", AmberWarn, onClick = onRequest)
    }
}

@Composable
internal fun PlanCard(
    title: String,
    subtitle: String,
    trailing: @Composable () -> Unit,
    content: @Composable () -> Unit
) {
    val shape = RoundedCornerShape(18.dp)
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(shape)
            .background(InkElevated)
            .border(1.dp, InkBorder, shape)
            .padding(18.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(title, color = TextPrimary, fontSize = 16.sp, fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f))
            trailing()
        }
        Spacer(Modifier.height(2.dp))
        Text(subtitle, color = TextSecondary, fontSize = 12.sp, lineHeight = 16.sp)
        Spacer(Modifier.height(12.dp))
        content()
    }
}

@Composable
internal fun SwitchRow(label: String, checked: Boolean, enabled: Boolean, onChange: (Boolean) -> Unit) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(label, color = TextPrimary, fontSize = 13.sp, modifier = Modifier.weight(1f))
        Switch(
            checked = checked,
            onCheckedChange = onChange,
            enabled = enabled,
            colors = SwitchDefaults.colors(
                checkedThumbColor = Ink,
                checkedTrackColor = GrassGreen,
                uncheckedThumbColor = TextSecondary,
                uncheckedTrackColor = InkBorder,
                disabledCheckedTrackColor = GrassGreen.copy(alpha = 0.45f),
                disabledCheckedThumbColor = Ink
            )
        )
    }
}

@Composable
internal fun ChoiceChip(label: String, selected: Boolean, enabled: Boolean, onClick: () -> Unit) {
    val shape = RoundedCornerShape(50)
    Text(
        text = label,
        color = when {
            selected -> Ink
            enabled -> TextPrimary
            else -> TextSecondary.copy(alpha = 0.5f)
        },
        fontSize = 13.sp,
        fontWeight = FontWeight.SemiBold,
        modifier = Modifier
            .clip(shape)
            .background(if (selected) GrassGreen else Ink)
            .border(1.dp, if (selected) GrassGreen else InkBorder, shape)
            .clickable(enabled = enabled && !selected, onClick = onClick)
            .padding(horizontal = 14.dp, vertical = 7.dp)
    )
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun BlockedApps(
    packages: Set<String>,
    labelOf: (String) -> String,
    isRemovable: (String) -> Boolean,
    onRemove: (String) -> Unit,
    onAdd: () -> Unit
) {
    if (packages.isEmpty()) {
        Text("Nothing yet — focus sessions use the default doomscroll apps.", color = TextSecondary, fontSize = 12.sp)
        Spacer(Modifier.height(8.dp))
    }
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        packages.sortedBy { labelOf(it).lowercase() }.forEach { pkg ->
            val removable = isRemovable(pkg)
            val shape = RoundedCornerShape(50)
            Text(
                text = if (removable) "${labelOf(pkg)}  ×" else labelOf(pkg),
                color = TextPrimary,
                fontSize = 13.sp,
                modifier = Modifier
                    .clip(shape)
                    .background(Ink)
                    .border(1.dp, InkBorder, shape)
                    .clickable(enabled = removable) { onRemove(pkg) }
                    .padding(horizontal = 12.dp, vertical = 7.dp)
            )
        }
        val addShape = RoundedCornerShape(50)
        Text(
            text = "+ Add app",
            color = GrassGreen,
            fontSize = 13.sp,
            fontWeight = FontWeight.SemiBold,
            modifier = Modifier
                .clip(addShape)
                .border(1.dp, GrassGreen.copy(alpha = 0.5f), addShape)
                .clickable(onClick = onAdd)
                .padding(horizontal = 12.dp, vertical = 7.dp)
        )
    }
}

@Composable
internal fun Tag(text: String, color: Color, onClick: (() -> Unit)? = null) {
    val shape = RoundedCornerShape(50)
    Text(
        text = text,
        color = color,
        fontSize = 10.sp,
        fontWeight = FontWeight.Bold,
        letterSpacing = 1.sp,
        modifier = Modifier
            .clip(shape)
            .background(color.copy(alpha = 0.12f))
            .then(if (onClick != null) Modifier.clickable(onClick = onClick) else Modifier)
            .padding(horizontal = 8.dp, vertical = 3.dp)
    )
}
