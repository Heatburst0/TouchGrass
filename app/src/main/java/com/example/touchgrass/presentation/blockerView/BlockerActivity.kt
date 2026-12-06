package com.example.touchgrass.presentation.blockerView

import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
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
import androidx.compose.ui.draw.scale
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.lifecycleScope
import com.example.touchgrass.MainActivity
import com.example.touchgrass.core.manager.ShortsStats
import com.example.touchgrass.core.manager.ShortsTrackerManager
import com.example.touchgrass.core.manager.ShortsRules
import com.example.touchgrass.core.rewards.RewardsManager
import com.example.touchgrass.formatDuration
import com.example.touchgrass.ui.theme.AmberWarn
import com.example.touchgrass.ui.theme.DangerRed
import com.example.touchgrass.ui.theme.GrassGreen
import com.example.touchgrass.ui.theme.Ink
import com.example.touchgrass.ui.theme.TextPrimary
import com.example.touchgrass.ui.theme.TextSecondary
import com.example.touchgrass.ui.theme.TouchGrassTheme
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.launch
import kotlinx.coroutines.delay
import javax.inject.Inject

@AndroidEntryPoint
class BlockerActivity : ComponentActivity() {

    @Inject
    lateinit var trackerManager: ShortsTrackerManager

    @Inject
    lateinit var rewards: RewardsManager

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()

        setContent {
            TouchGrassTheme {
                val stats by trackerManager.stats.collectAsState()
                val limit by trackerManager.effectiveLimit.collectAsState()
                val points by rewards.pointsBalance.collectAsState()
                val banUntil by trackerManager.banUntil.collectAsState()
                val testMode by trackerManager.testMode.collectAsState()
                val impulseUsed by trackerManager.impulseUsedToday.collectAsState()
                var now by remember { mutableStateOf(System.currentTimeMillis()) }
                LaunchedEffect(banUntil) {
                    now = System.currentTimeMillis()
                    while (now < banUntil) {
                        delay(1_000L)
                        now = System.currentTimeMillis()
                    }
                }
                val banned = !testMode && now < banUntil
                // Back never returns to Shorts: YouTube Home if YouTube is underneath, else leave.
                val fromYouTube = intent.getBooleanExtra(EXTRA_FROM_YOUTUBE, false)
                BackHandler(enabled = true) {
                    if (!banned && fromYouTube) goToYouTubeHome() else forceHomeAndExit()
                }

                BlockerScreen(
                    stats = stats,
                    limit = limit,
                    points = points,
                    banRemaining = if (banned) ShortsRules.banRemaining(now, banUntil) else null,
                    impulseNext = !impulseUsed && points >= RewardsManager.IMPULSE_UNLOCK_COST,
                    onYouTubeHome = { goToYouTubeHome() },
                    onRedeem = { redeemAndResume() },
                    onGoRead = { openLibrary() },
                    onExit = { forceHomeAndExit() }
                )
            }
        }
    }

    /** Spend points for extra shorts, then get out of the way. */
    private fun redeemAndResume() {
        lifecycleScope.launch {
            if (trackerManager.isYouTubeBanned()) return@launch
            if (rewards.redeemExtraShorts()) finish()
        }
    }

    /** Back to YouTube, where the accessibility service taps the Home tab (off Shorts). */
    private fun goToYouTubeHome() {
        val launch = ShortsRules.YOUTUBE_PACKAGES.firstNotNullOfOrNull {
            packageManager.getLaunchIntentForPackage(it)
        }
        if (launch == null) {
            forceHomeAndExit()
            return
        }
        trackerManager.requestYouTubeHome()
        startActivity(launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        finish()
    }

    private fun openLibrary() {
        startActivity(
            Intent(this, MainActivity::class.java).apply {
                putExtra(MainActivity.EXTRA_START_ROUTE, "library")
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
        )
        finish()
    }

    private fun forceHomeAndExit() {
        val homeIntent = Intent(Intent.ACTION_MAIN).apply {
            addCategory(Intent.CATEGORY_HOME)
            flags = Intent.FLAG_ACTIVITY_NEW_TASK
        }
        startActivity(homeIntent)
        finish()
    }

    companion object {
        /** Set when the blocker was raised over YouTube (YouTube is the task underneath). */
        const val EXTRA_FROM_YOUTUBE = "from_youtube"
    }
}

@Composable
private fun BlockerScreen(
    stats: ShortsStats,
    limit: Int,
    points: Int,
    banRemaining: String?,
    impulseNext: Boolean,
    onYouTubeHome: () -> Unit,
    onRedeem: () -> Unit,
    onGoRead: () -> Unit,
    onExit: () -> Unit
) {
    val pulse by rememberInfiniteTransition(label = "pulse").animateFloat(
        initialValue = 1f,
        targetValue = 1.07f,
        animationSpec = infiniteRepeatable(tween(800), RepeatMode.Reverse),
        label = "scale"
    )

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(
                Brush.verticalGradient(listOf(Color(0xFF250808), Ink))
            )
            .padding(28.dp),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        // Pulsing stop badge
        Box(
            modifier = Modifier
                .size(120.dp)
                .scale(pulse)
                .clip(CircleShape)
                .background(DangerRed.copy(alpha = 0.15f))
                .border(3.dp, DangerRed, CircleShape),
            contentAlignment = Alignment.Center
        ) {
            Text(text = "STOP", color = DangerRed, fontSize = 24.sp, fontWeight = FontWeight.Black)
        }

        Spacer(Modifier.height(28.dp))

        Text(
            text = if (banRemaining != null) "That's enough." else "Shorts limit reached — choose:",
            color = TextPrimary,
            fontSize = if (banRemaining != null) 36.sp else 30.sp,
            fontWeight = FontWeight.Black,
            textAlign = TextAlign.Center
        )

        Spacer(Modifier.height(12.dp))

        Text(
            text = if (banRemaining != null)
                "YouTube locked for $banRemaining.\nThis lock cannot be skipped for points."
            else "You hit your limit of $limit shorts. Nothing is charged while you choose.\n" +
                if (impulseNext) "Pressing play or swiping on anyway uses ${RewardsManager.IMPULSE_UNLOCK_COST} pts " +
                    "for ${RewardsManager.SHORTS_UNLOCK_AMOUNT} more, once. After that, YouTube locks for 30 minutes."
                else "Pressing play or swiping on anyway locks YouTube for 30 minutes.",
            color = TextSecondary,
            fontSize = 16.sp,
            textAlign = TextAlign.Center,
            lineHeight = 24.sp
        )

        Spacer(Modifier.height(28.dp))

        // Damage report
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            DamagePill(
                value = "${stats.totalCount}",
                label = "shorts watched",
                modifier = Modifier.weight(1f)
            )
            DamagePill(
                value = formatDuration(stats.totalTimeMillis),
                label = "of your day gone",
                modifier = Modifier.weight(1f)
            )
        }

        Spacer(Modifier.height(32.dp))

        Button(
            onClick = if (banRemaining != null) onExit else onYouTubeHome,
            modifier = Modifier
                .fillMaxWidth()
                .height(60.dp),
            shape = RoundedCornerShape(18.dp),
            colors = ButtonDefaults.buttonColors(
                containerColor = GrassGreen,
                contentColor = Ink
            )
        ) {
            Text(
                text = if (banRemaining != null) "Go touch grass" else "Go to YouTube Home",
                fontSize = 18.sp,
                fontWeight = FontWeight.Bold
            )
        }

        Spacer(Modifier.height(12.dp))

        // ---- Earn-back paths ----
        if (banRemaining != null) {
            Text(
                text = "YouTube unlocks when the 30-minute timer ends.",
                color = AmberWarn,
                textAlign = TextAlign.Center
            )
        } else {
            EarnBackOptions(points, impulseNext, onRedeem = onRedeem, onGoRead = onGoRead, onExit = onExit)
        }

        Spacer(Modifier.height(16.dp))

        Text(
            text = "Your limit resets at midnight.",
            color = TextSecondary.copy(alpha = 0.7f),
            fontSize = 13.sp
        )
    }
}

@Composable
private fun EarnBackOptions(
    points: Int,
    impulseNext: Boolean,
    onRedeem: () -> Unit,
    onGoRead: () -> Unit,
    onExit: () -> Unit
) {
    if (impulseNext) {
        Text(
            text = "Choosing now is cheaper (${RewardsManager.SHORTS_UNLOCK_COST} pts) than playing anyway " +
                "(${RewardsManager.IMPULSE_UNLOCK_COST} pts).",
            color = AmberWarn,
            fontSize = 13.sp,
            textAlign = TextAlign.Center
        )
        Spacer(Modifier.height(8.dp))
    }
    if (points >= RewardsManager.SHORTS_UNLOCK_COST) {
        Button(
            onClick = onRedeem,
            modifier = Modifier
                .fillMaxWidth()
                .height(52.dp),
            shape = RoundedCornerShape(16.dp),
            colors = ButtonDefaults.buttonColors(
                containerColor = AmberWarn.copy(alpha = 0.15f),
                contentColor = AmberWarn
            )
        ) {
            Text(
                text = "Unlock ${RewardsManager.SHORTS_UNLOCK_AMOUNT} more · ${RewardsManager.SHORTS_UNLOCK_COST} pts (you have $points)",
                fontSize = 14.sp,
                fontWeight = FontWeight.SemiBold
            )
        }
        Spacer(Modifier.height(12.dp))
    }
    Button(
        onClick = onGoRead,
        modifier = Modifier
            .fillMaxWidth()
            .height(52.dp),
        shape = RoundedCornerShape(16.dp),
        colors = ButtonDefaults.buttonColors(
            containerColor = Color.White.copy(alpha = 0.07f),
            contentColor = TextPrimary
        )
    ) {
        Text(
            text = "Read 2 pages for +${RewardsManager.SHORTS_UNLOCK_AMOUNT}",
            fontSize = 14.sp,
            fontWeight = FontWeight.SemiBold
        )
    }
    TextButton(onClick = onExit) {
        Text(text = "Leave YouTube", color = TextSecondary, fontSize = 14.sp)
    }
}

@Composable
private fun DamagePill(value: String, label: String, modifier: Modifier = Modifier) {
    Column(
        modifier = modifier
            .clip(RoundedCornerShape(16.dp))
            .background(Color.White.copy(alpha = 0.06f))
            .border(1.dp, Color.White.copy(alpha = 0.1f), RoundedCornerShape(16.dp))
            .padding(vertical = 16.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Text(text = value, color = DangerRed, fontSize = 24.sp, fontWeight = FontWeight.ExtraBold)
        Spacer(Modifier.height(2.dp))
        Text(text = label, color = TextSecondary, fontSize = 12.sp)
    }
}
