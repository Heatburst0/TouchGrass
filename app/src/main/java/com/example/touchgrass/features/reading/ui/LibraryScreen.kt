package com.example.touchgrass.features.reading.ui

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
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
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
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
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.hilt.navigation.compose.hiltViewModel
import com.example.touchgrass.core.data.db.BookEntity
import com.example.touchgrass.core.data.db.BookWithProgress
import com.example.touchgrass.core.rewards.RewardsManager
import com.example.touchgrass.ui.theme.AmberWarn
import com.example.touchgrass.ui.theme.GrassGreen
import com.example.touchgrass.ui.theme.Ink
import com.example.touchgrass.ui.theme.InkElevated
import com.example.touchgrass.ui.theme.TextPrimary
import com.example.touchgrass.ui.theme.TextSecondary
import kotlinx.coroutines.launch
import com.example.touchgrass.features.reading.chooseForceReadBook
import androidx.compose.ui.platform.LocalContext
import androidx.compose.runtime.LaunchedEffect
import android.widget.Toast

@Composable
fun LibraryScreen(
    onOpenBook: (BookWithProgress) -> Unit,
    viewModel: LibraryViewModel = hiltViewModel()
) {
    val books by viewModel.books.collectAsState()
    val points by viewModel.points.collectAsState()
    val chosenId by viewModel.forceReadBookId.collectAsState()
    val pdfs = books.filter { it.book.type == BookEntity.TYPE_PDF }
    val forceReadBook = chooseForceReadBook(
        books.firstOrNull { it.book.id == chosenId }?.book, pdfs.firstOrNull()?.book
    )
    val forceReadEnabled by viewModel.forceReadEnabled.collectAsState()
    val context = LocalContext.current
    LaunchedEffect(viewModel.message) {
        viewModel.message?.let { Toast.makeText(context, it, Toast.LENGTH_LONG).show() }
        viewModel.clearMessage()
    }
    viewModel.removalBook?.let { book ->
        RemoveBookDialog(book, reason = viewModel.removalReason,
            onConfirm = { viewModel.removeBook(book) }, onDismiss = viewModel::dismissRemoval)
    }
    var showPaperDialog by remember { mutableStateOf(false) }

    val pickPdf = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri -> viewModel.addBook(uri) }

    if (showPaperDialog) {
        AddPaperBookDialog(
            onConfirm = { title ->
                viewModel.addPhysicalBook(title)
                showPaperDialog = false
            },
            onDismiss = { showPaperDialog = false }
        )
    }

    Box(Modifier.fillMaxSize()) {
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .background(Ink)
                .statusBarsPadding(),
            contentPadding = androidx.compose.foundation.layout.PaddingValues(20.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            item {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column {
                        Text(
                            text = "Library",
                            color = TextPrimary,
                            fontSize = 24.sp,
                            fontWeight = FontWeight.ExtraBold
                        )
                        Text(
                            text = "Every verified page = ${RewardsManager.POINTS_PER_PAGE} pts. " +
                                    "${RewardsManager.SHORTS_UNLOCK_COST} pts = +${RewardsManager.SHORTS_UNLOCK_AMOUNT} shorts.",
                            color = TextSecondary,
                            fontSize = 12.sp
                        )
                    }
                    PointsChip(points)
                }
                Spacer(Modifier.height(8.dp))
            }

            item {
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    Button(
                        onClick = { pickPdf.launch(arrayOf("application/pdf")) },
                        enabled = !viewModel.importing,
                        modifier = Modifier
                            .weight(1f)
                            .height(54.dp),
                        shape = RoundedCornerShape(16.dp),
                        colors = ButtonDefaults.buttonColors(containerColor = GrassGreen, contentColor = Ink)
                    ) {
                        if (viewModel.importing) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(22.dp),
                                color = Ink,
                                strokeWidth = 2.dp
                            )
                        } else {
                            Text("Add PDF", fontSize = 15.sp, fontWeight = FontWeight.Bold)
                        }
                    }
                    Button(
                        onClick = { showPaperDialog = true },
                        modifier = Modifier
                            .weight(1f)
                            .height(54.dp),
                        shape = RoundedCornerShape(16.dp),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = InkElevated,
                            contentColor = TextPrimary
                        )
                    ) {
                        Text("Add paper book", fontSize = 15.sp, fontWeight = FontWeight.Bold)
                    }
                }
                viewModel.importError?.let {
                    Spacer(Modifier.height(6.dp))
                    Text(text = it, color = AmberWarn, fontSize = 12.sp)
                }
                Spacer(Modifier.height(4.dp))
                Text(
                    text = "PDFs verify by reading time in the app. Paper books verify by page photos + an AI quiz.",
                    color = TextSecondary.copy(alpha = 0.7f),
                    fontSize = 11.sp,
                    lineHeight = 15.sp
                )
            }

            if (books.isEmpty()) {
                item {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(vertical = 48.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            text = "No books yet.\nAdd a PDF and start earning your shorts back.",
                            color = TextSecondary,
                            fontSize = 14.sp,
                            lineHeight = 22.sp,
                            textAlign = androidx.compose.ui.text.style.TextAlign.Center
                        )
                    }
                }
            } else {
                items(books, key = { it.book.id }) { item ->
                    BookCard(
                        item = item,
                        forceRead = forceReadEnabled && forceReadBook?.id == item.book.id,
                        chosenForForceRead = forceReadBook?.id == item.book.id,
                        onClick = { onOpenBook(item) },
                        onForceRead = { viewModel.useForForceRead(item.book) },
                        onRemove = { viewModel.prepareRemoval(item.book) }
                    )
                }
            }
        }
        if (viewModel.checkingRemoval) {
            Row(
                modifier = Modifier.align(Alignment.Center).background(InkElevated, RoundedCornerShape(12.dp)).padding(16.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                CircularProgressIndicator(Modifier.size(18.dp), color = GrassGreen, strokeWidth = 2.dp)
                Text("Checking weekly plan…", color = TextSecondary, fontSize = 12.sp)
            }
        }
    }
}
