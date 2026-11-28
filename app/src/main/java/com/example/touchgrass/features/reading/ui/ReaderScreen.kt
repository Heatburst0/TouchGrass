package com.example.touchgrass.features.reading.ui

import androidx.activity.compose.LocalOnBackPressedDispatcherOwner

import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.hilt.navigation.compose.hiltViewModel
import com.example.touchgrass.core.rewards.RewardsManager
import com.example.touchgrass.ui.theme.AmberWarn
import com.example.touchgrass.ui.theme.GrassGreen
import com.example.touchgrass.ui.theme.Ink
import com.example.touchgrass.ui.theme.InkBorder
import com.example.touchgrass.ui.theme.InkElevated
import com.example.touchgrass.ui.theme.TextPrimary
import com.example.touchgrass.ui.theme.TextSecondary
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

@Composable
fun ReaderScreen(viewModel: ReaderViewModel = hiltViewModel(), inGate: Boolean = false) {
    val backDispatcher = LocalOnBackPressedDispatcherOwner.current?.onBackPressedDispatcher
    val state by viewModel.uiState.collectAsState()
    val verified by viewModel.verifiedPages.collectAsState()
    val pending by viewModel.pendingPages.collectAsState()
    val points by viewModel.points.collectAsState()
    val flash by viewModel.flash.collectAsState()
    val quizPhase by viewModel.quizPhase.collectAsState()
    val quizAnswers by viewModel.quizAnswers.collectAsState()
    val quizError by viewModel.quizError.collectAsState()
    val scope = rememberCoroutineScope()

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(Ink)
            .statusBarsPadding()
            .navigationBarsPadding()
    ) {
        when {
            state.error != null -> {
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        Text(text = state.error.orEmpty(), color = TextSecondary)
                        if (state.removed && !inGate) {
                            Button(onClick = { backDispatcher?.onBackPressed() }) { Text("Back to Library") }
                        }
                    }
                }
            }
            !state.loaded -> {
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    CircularProgressIndicator(color = GrassGreen)
                }
            }
            else -> {
                val pagerState = rememberPagerState(
                    initialPage = state.startPage,
                    pageCount = { state.pageCount }
                )

                // Header
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 20.dp, vertical = 12.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = state.title,
                            color = TextPrimary,
                            fontSize = 16.sp,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1
                        )
                        val pageStatus = when (pagerState.currentPage) {
                            in verified -> "verified"
                            in pending -> "read - quiz pending"
                            else -> "counts after 20s"
                        }
                        Text(
                            text = "Page ${pagerState.currentPage + 1} of ${state.pageCount}  ·  $pageStatus",
                            color = when (pagerState.currentPage) {
                                in verified -> GrassGreen
                                in pending -> AmberWarn
                                else -> TextSecondary
                            },
                            fontSize = 12.sp
                        )
                    }
                    Spacer(Modifier.width(12.dp))
                    PointsChip(points)
                }

                LaunchedEffect(pagerState.settledPage) {
                    viewModel.onPageSettled(pagerState.settledPage)
                }

                // Body: pager, or the in-reader quiz
                Box(modifier = Modifier.weight(1f)) {
                    when (val phase = quizPhase) {
                        PdfQuizPhase.None -> {
                            PdfPager(pagerState = pagerState, viewModel = viewModel)

                            androidx.compose.animation.AnimatedVisibility(
                                visible = flash != null,
                                enter = fadeIn(),
                                exit = fadeOut(),
                                modifier = Modifier
                                    .align(Alignment.BottomCenter)
                                    .padding(bottom = 16.dp)
                            ) {
                                Text(
                                    text = flash ?: "",
                                    color = Ink,
                                    fontSize = 13.sp,
                                    fontWeight = FontWeight.Bold,
                                    modifier = Modifier
                                        .padding(horizontal = 20.dp)
                                        .clip(RoundedCornerShape(50))
                                        .background(AmberWarn)
                                        .padding(horizontal = 16.dp, vertical = 10.dp)
                                )
                            }
                        }

                        PdfQuizPhase.Generating -> Column(
                            modifier = Modifier.fillMaxSize(),
                            verticalArrangement = Arrangement.Center,
                            horizontalAlignment = Alignment.CenterHorizontally
                        ) {
                            CircularProgressIndicator(color = GrassGreen)
                            Spacer(Modifier.height(16.dp))
                            Text(
                                text = "Re-reading your pages and writing the quiz...",
                                color = TextSecondary,
                                fontSize = 14.sp
                            )
                        }

                        is PdfQuizPhase.Active -> Column(
                            modifier = Modifier
                                .fillMaxSize()
                                .verticalScroll(rememberScrollState())
                                .padding(horizontal = 20.dp, vertical = 8.dp)
                        ) {
                            Text(
                                text = "Quiz on pages ${phase.pages.joinToString { "${it + 1}" }}",
                                color = TextPrimary,
                                fontSize = 15.sp,
                                fontWeight = FontWeight.Bold
                            )
                            Spacer(Modifier.height(4.dp))
                            QuizQuestionsView(
                                questions = phase.questions,
                                answers = quizAnswers,
                                onSelect = viewModel::selectAnswer,
                                onSubmit = viewModel::submitQuiz
                            )
                            Spacer(Modifier.height(24.dp))
                        }

                        is PdfQuizPhase.Result -> Column(
                            modifier = Modifier
                                .fillMaxSize()
                                .verticalScroll(rememberScrollState())
                                .padding(horizontal = 20.dp)
                        ) {
                            QuizResultView(
                                questions = phase.questions,
                                answers = phase.answers,
                                correct = phase.correct,
                                total = phase.total,
                                passed = phase.passed,
                                detail = if (phase.passed)
                                    "${phase.pagesCredited} page${if (phase.pagesCredited == 1) "" else "s"} verified  ·  +${phase.pointsEarned} pts"
                                else "Re-read those pages, then quiz again.",
                                primaryLabel = if (phase.passed) "Keep reading" else "Take a new quiz",
                                onPrimary = {
                                    if (phase.passed) viewModel.closeQuiz() else viewModel.retryQuiz()
                                },
                                secondaryLabel = if (phase.passed) null else "Back to reading",
                                onSecondary = if (phase.passed) null else viewModel::closeQuiz
                            )
                        }
                    }
                }

                // Bottom bar: quiz CTA + page scrubber (hidden while quizzing)
                if (quizPhase == PdfQuizPhase.None) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .background(InkElevated)
                            .padding(horizontal = 20.dp, vertical = 10.dp)
                    ) {
                        quizError?.let {
                            Text(text = it, color = AmberWarn, fontSize = 12.sp, lineHeight = 16.sp)
                            Spacer(Modifier.height(8.dp))
                        }

                        if (pending.isNotEmpty()) {
                            val batch = minOf(pending.size, ReaderViewModel.MAX_QUIZ_PAGES)
                            Button(
                                onClick = viewModel::startQuiz,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(46.dp),
                                shape = RoundedCornerShape(14.dp),
                                colors = ButtonDefaults.buttonColors(
                                    containerColor = GrassGreen,
                                    contentColor = Ink
                                )
                            ) {
                                Text(
                                    text = "Take quiz - claim $batch page${if (batch == 1) "" else "s"} " +
                                            "(+${batch * RewardsManager.POINTS_PER_PAGE} pts)",
                                    fontSize = 14.sp,
                                    fontWeight = FontWeight.Bold
                                )
                            }
                            Spacer(Modifier.height(6.dp))
                        }

                        // Page scrubber — drag to jump to any page
                        var sliderPage by remember(pagerState.currentPage) {
                            mutableFloatStateOf((pagerState.currentPage + 1).toFloat())
                        }
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(
                                text = "${sliderPage.roundToInt()}",
                                color = TextPrimary,
                                fontSize = 12.sp,
                                fontWeight = FontWeight.Bold,
                                modifier = Modifier.width(34.dp)
                            )
                            Slider(
                                value = sliderPage,
                                onValueChange = { sliderPage = it },
                                onValueChangeFinished = {
                                    scope.launch {
                                        pagerState.scrollToPage(sliderPage.roundToInt() - 1)
                                    }
                                },
                                valueRange = 1f..state.pageCount.coerceAtLeast(1).toFloat(),
                                modifier = Modifier.weight(1f),
                                colors = SliderDefaults.colors(
                                    thumbColor = GrassGreen,
                                    activeTrackColor = GrassGreen,
                                    inactiveTrackColor = InkBorder
                                )
                            )
                            Text(
                                text = "${state.pageCount}",
                                color = TextSecondary,
                                fontSize = 12.sp,
                                modifier = Modifier.width(34.dp),
                                fontWeight = FontWeight.Medium
                            )
                        }
                    }
                }
            }
        }
    }
}
