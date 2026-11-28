package com.example.touchgrass.features.reading.ui

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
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
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.FileProvider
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
import java.io.File

@Composable
fun QuizSessionScreen(
    onDone: () -> Unit,
    viewModel: QuizSessionViewModel = hiltViewModel()
) {
    val state by viewModel.uiState.collectAsState()
    val points by viewModel.points.collectAsState()
    val context = LocalContext.current

    var pendingPhoto by remember { mutableStateOf<File?>(null) }
    val takePicture = rememberLauncherForActivityResult(
        ActivityResultContracts.TakePicture()
    ) { success ->
        val file = pendingPhoto
        if (success && file != null) viewModel.onPhotoTaken(file)
        pendingPhoto = null
    }
    val pickImages = rememberLauncherForActivityResult(
        ActivityResultContracts.PickMultipleVisualMedia(maxItems = 5)
    ) { uris -> viewModel.importFromGallery(uris) }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(Ink)
            .statusBarsPadding()
            .navigationBarsPadding()
            .verticalScroll(rememberScrollState())
            .padding(20.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(Modifier.weight(1f)) {
                Text(
                    text = state.bookTitle.ifBlank { "Reading session" },
                    color = TextPrimary,
                    fontSize = 20.sp,
                    fontWeight = FontWeight.ExtraBold,
                    maxLines = 1
                )
                Text(
                    text = "Photo-verified reading",
                    color = TextSecondary,
                    fontSize = 12.sp
                )
            }
            PointsChip(points)
        }

        Spacer(Modifier.height(20.dp))

        when (val phase = state.phase) {
            QuizPhase.Removed -> {
                Text(state.error.orEmpty(), color = TextSecondary)
                Button(onClick = onDone) { Text("Back to Library") }
            }
            QuizPhase.Capture -> CaptureContent(
                photos = state.photos,
                error = state.error,
                onTakePhoto = {
                    val file = viewModel.newPhotoFile()
                    pendingPhoto = file
                    takePicture.launch(
                        FileProvider.getUriForFile(
                            context, "${context.packageName}.fileprovider", file
                        )
                    )
                },
                onPickImages = {
                    pickImages.launch(
                        PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)
                    )
                },
                onRemovePhoto = viewModel::removePhoto,
                onGenerate = viewModel::generateQuiz
            )

            QuizPhase.Generating -> Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(vertical = 80.dp),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                CircularProgressIndicator(color = GrassGreen)
                Spacer(Modifier.height(16.dp))
                Text(
                    text = "Reading your pages and writing the quiz...",
                    color = TextSecondary,
                    fontSize = 14.sp
                )
            }

            is QuizPhase.Quiz -> Column {
                QuizQuestionsView(
                    questions = phase.questions,
                    answers = state.answers,
                    onSelect = viewModel::selectAnswer,
                    onSubmit = viewModel::submit
                )
            }

            is QuizPhase.Result -> QuizResultView(
                questions = phase.questions,
                answers = phase.answers,
                correct = phase.correct,
                total = phase.total,
                passed = phase.passed,
                detail = if (phase.passed)
                    "${phase.pagesCredited} page${if (phase.pagesCredited == 1) "" else "s"} credited  ·  +${phase.pointsEarned} pts"
                else "Re-read the pages, then take a fresh quiz.",
                primaryLabel = if (phase.passed) "Log more pages" else "Take a new quiz",
                onPrimary = {
                    if (phase.passed) viewModel.startNewSession() else viewModel.retry()
                },
                secondaryLabel = if (phase.passed) "Back to library" else null,
                onSecondary = if (phase.passed) onDone else null
            )
        }
    }
}

@Composable
private fun CaptureContent(
    photos: List<File>,
    error: String?,
    onTakePhoto: () -> Unit,
    onPickImages: () -> Unit,
    onRemovePhoto: (File) -> Unit,
    onGenerate: () -> Unit
) {
    Text(
        text = "Photograph each page you just read. After a short AI quiz proves you read them, " +
                "every page earns ${RewardsManager.POINTS_PER_PAGE} pts.",
        color = TextSecondary,
        fontSize = 14.sp,
        lineHeight = 20.sp
    )

    Spacer(Modifier.height(16.dp))

    if (photos.isNotEmpty()) {
        LazyRow(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            items(photos, key = { it.absolutePath }) { file ->
                PhotoThumbnail(file = file, onRemove = { onRemovePhoto(file) })
            }
        }
        Spacer(Modifier.height(16.dp))
    }

    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        Button(
            onClick = onTakePhoto,
            modifier = Modifier.weight(1f).height(50.dp),
            shape = RoundedCornerShape(14.dp),
            colors = ButtonDefaults.buttonColors(containerColor = InkElevated, contentColor = TextPrimary)
        ) {
            Text("Take photo", fontWeight = FontWeight.SemiBold)
        }
        Button(
            onClick = onPickImages,
            modifier = Modifier.weight(1f).height(50.dp),
            shape = RoundedCornerShape(14.dp),
            colors = ButtonDefaults.buttonColors(containerColor = InkElevated, contentColor = TextPrimary)
        ) {
            Text("From gallery", fontWeight = FontWeight.SemiBold)
        }
    }

    error?.let {
        Spacer(Modifier.height(12.dp))
        Text(text = it, color = AmberWarn, fontSize = 13.sp, lineHeight = 18.sp)
    }

    Spacer(Modifier.height(16.dp))

    Button(
        onClick = onGenerate,
        enabled = photos.isNotEmpty(),
        modifier = Modifier.fillMaxWidth().height(54.dp),
        shape = RoundedCornerShape(16.dp),
        colors = ButtonDefaults.buttonColors(
            containerColor = GrassGreen,
            contentColor = Ink,
            disabledContainerColor = InkBorder,
            disabledContentColor = TextSecondary
        )
    ) {
        Text(
            text = if (photos.isEmpty()) "Add page photos first"
            else "Start quiz (${photos.size} page${if (photos.size == 1) "" else "s"})",
            fontSize = 16.sp,
            fontWeight = FontWeight.Bold
        )
    }
}

@Composable
private fun PhotoThumbnail(file: File, onRemove: () -> Unit) {
    val bitmap = remember(file.absolutePath) { decodeThumbnail(file) }
    Box {
        if (bitmap != null) {
            Image(
                bitmap = bitmap.asImageBitmap(),
                contentDescription = "Page photo",
                contentScale = ContentScale.Crop,
                modifier = Modifier
                    .size(96.dp)
                    .clip(RoundedCornerShape(12.dp))
                    .border(1.dp, InkBorder, RoundedCornerShape(12.dp))
            )
        }
        Box(
            modifier = Modifier
                .align(Alignment.TopEnd)
                .padding(4.dp)
                .size(22.dp)
                .clip(CircleShape)
                .background(Ink.copy(alpha = 0.8f))
                .clickable(onClick = onRemove),
            contentAlignment = Alignment.Center
        ) {
            Text("x", color = TextPrimary, fontSize = 12.sp, fontWeight = FontWeight.Bold)
        }
    }
}

private fun decodeThumbnail(file: File): Bitmap? {
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeFile(file.absolutePath, bounds)
    var sample = 1
    while (maxOf(bounds.outWidth, bounds.outHeight) / (sample * 2) >= 256) sample *= 2
    return BitmapFactory.decodeFile(
        file.absolutePath,
        BitmapFactory.Options().apply { inSampleSize = sample }
    )
}
