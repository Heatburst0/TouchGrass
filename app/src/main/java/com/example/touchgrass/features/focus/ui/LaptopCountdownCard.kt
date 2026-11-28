package com.example.touchgrass.features.focus.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.contentDescription
import com.example.touchgrass.features.focus.countdownDescription
import com.example.touchgrass.features.focus.laptopQuiet
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.touchgrass.features.focus.LaptopCountdown
import com.example.touchgrass.features.focus.countdownText
import com.example.touchgrass.ui.theme.InkBorder
import com.example.touchgrass.ui.theme.TextPrimary
import com.example.touchgrass.ui.theme.TextSecondary

@Composable
internal fun LaptopCountdownCard(row: LaptopCountdown, nowMs: Long, skipping: Boolean, onSkip: () -> Unit) {
    val text = countdownText(row, nowMs) ?: return
    val quiet = laptopQuiet(row, nowMs)
    SectionCard {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("Auto-focus starting on ${row.deviceName ?: "your laptop"}", color = TextPrimary, fontSize = 14.sp)
            Text(text, modifier = Modifier.semantics { contentDescription = countdownDescription(row, nowMs) }, color = TextPrimary, fontSize = 40.sp, fontWeight = FontWeight.Black)
            Text("${row.label} · ${row.focusMin} min", color = TextSecondary, fontSize = 13.sp)
            if (quiet) Text("Laptop hasn't checked in for a bit · Skip applies when it's back", color = TextSecondary, fontSize = 13.sp)
            Button(
                onClick = onSkip,
                enabled = !skipping,
                modifier = Modifier.fillMaxWidth().height(48.dp),
                shape = RoundedCornerShape(16.dp),
                colors = ButtonDefaults.buttonColors(containerColor = InkBorder, contentColor = TextPrimary)
            ) {
                Text(if (skipping) "Skipping…" else "Skip this one")
            }
        }
    }
}
