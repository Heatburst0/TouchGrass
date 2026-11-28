package com.example.touchgrass.features.reading.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.TextButton
import com.example.touchgrass.core.data.db.BookEntity
import com.example.touchgrass.core.data.db.BookWithProgress
import com.example.touchgrass.core.rewards.RewardsManager
import com.example.touchgrass.ui.theme.AmberWarn
import com.example.touchgrass.ui.theme.GrassGreen
import com.example.touchgrass.ui.theme.InkBorder
import com.example.touchgrass.ui.theme.InkElevated
import com.example.touchgrass.ui.theme.TextPrimary
import com.example.touchgrass.ui.theme.TextSecondary
import com.example.touchgrass.ui.theme.DangerRed
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.IconButton
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics

@Composable
internal fun RemoveBookDialog(book: BookEntity, reason: String?, onConfirm: () -> Unit, onDismiss: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = InkElevated,
        title = { Text("Remove \"${book.title}\"?", color = TextPrimary) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                reason?.let { Text(it, color = AmberWarn) }
                Text(
                    (if (book.type == BookEntity.TYPE_PDF) "The PDF is deleted from this phone."
                    else "The book is removed from your library.") +
                        " Points you already earned stay. Pages waiting for a quiz are lost.",
                    color = TextSecondary
                )
            }
        },
        confirmButton = {
            TextButton(onClick = onConfirm, enabled = reason == null) {
                Text("Remove", color = if (reason == null) DangerRed else TextSecondary)
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel", color = TextSecondary) } }
    )
}

@Composable
internal fun AddPaperBookDialog(onConfirm: (String) -> Unit, onDismiss: () -> Unit) {
    var title by remember { mutableStateOf("") }
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = InkElevated,
        title = { Text("Add a paper book", color = TextPrimary, fontWeight = FontWeight.Bold) },
        text = {
            Column {
                Text(
                    text = "Log reading sessions by photographing pages; a short AI quiz verifies them.",
                    color = TextSecondary,
                    fontSize = 13.sp,
                    lineHeight = 18.sp
                )
                Spacer(Modifier.height(12.dp))
                OutlinedTextField(
                    value = title,
                    onValueChange = { title = it },
                    singleLine = true,
                    placeholder = { Text("Book title", color = TextSecondary) },
                    colors = OutlinedTextFieldDefaults.colors(
                        focusedTextColor = TextPrimary,
                        unfocusedTextColor = TextPrimary,
                        focusedBorderColor = GrassGreen,
                        unfocusedBorderColor = InkBorder,
                        cursorColor = GrassGreen
                    )
                )
            }
        },
        confirmButton = {
            TextButton(
                onClick = { onConfirm(title) },
                enabled = title.isNotBlank()
            ) {
                Text("Add", color = if (title.isNotBlank()) GrassGreen else TextSecondary)
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Cancel", color = TextSecondary) }
        }
    )
}

@Composable
fun PointsChip(points: Int) {
    Row(
        modifier = Modifier
            .clip(RoundedCornerShape(50))
            .background(InkElevated)
            .border(1.dp, InkBorder, RoundedCornerShape(50))
            .padding(horizontal = 14.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Box(
            modifier = Modifier
                .size(8.dp)
                .clip(CircleShape)
                .background(AmberWarn)
        )
        Spacer(Modifier.width(8.dp))
        Text(
            text = "$points pts",
            color = AmberWarn,
            fontSize = 13.sp,
            fontWeight = FontWeight.Bold
        )
    }
}

@Composable
internal fun BookCard(
    item: BookWithProgress,
    forceRead: Boolean,
    chosenForForceRead: Boolean,
    onClick: () -> Unit,
    onForceRead: () -> Unit,
    onRemove: () -> Unit
) {
    var menuOpen by remember { mutableStateOf(false) }
    val isPhysical = item.book.type == BookEntity.TYPE_PHYSICAL
    val progress =
        if (item.book.pageCount > 0) item.pagesRead.toFloat() / item.book.pageCount else 0f

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(16.dp))
            .background(InkElevated)
            .border(1.dp, InkBorder, RoundedCornerShape(16.dp))
            .clickable(onClick = onClick)
            .padding(16.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Row(
                modifier = Modifier.weight(1f),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = if (isPhysical) "PAPER" else "PDF",
                    color = if (isPhysical) AmberWarn else GrassGreen,
                    fontSize = 9.sp,
                    fontWeight = FontWeight.Bold,
                    letterSpacing = 1.sp,
                    modifier = Modifier
                        .clip(RoundedCornerShape(50))
                        .background(
                            (if (isPhysical) AmberWarn else GrassGreen).copy(alpha = 0.12f)
                        )
                        .padding(horizontal = 7.dp, vertical = 2.dp)
                )
                Spacer(Modifier.width(8.dp))
                Text(
                    text = item.book.title,
                    color = TextPrimary,
                    fontSize = 16.sp,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
            Box {
                IconButton(
                    onClick = { menuOpen = true },
                    modifier = Modifier.semantics { contentDescription = "Book options for ${item.book.title}" }
                ) { Text("⋮", color = TextPrimary, fontSize = 24.sp) }
                DropdownMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }) {
                    if (!isPhysical) {
                        DropdownMenuItem(text = {
                            Text(if (chosenForForceRead) "✓ Used for force read" else "Use for force read")
                        }, onClick = {
                            menuOpen = false
                            onForceRead()
                        })
                    }
                    DropdownMenuItem(text = { Text("Remove book", color = DangerRed) }, onClick = {
                        menuOpen = false
                        onRemove()
                    })
                }
            }
        }
        if (forceRead) {
            Text("Opens for force read", color = GrassGreen, fontSize = 11.sp,
                modifier = Modifier.clip(RoundedCornerShape(50))
                    .background(GrassGreen.copy(alpha = 0.12f)).padding(horizontal = 8.dp, vertical = 3.dp))
        }
        Text(
                text = if (isPhysical) "${item.pagesRead} verified"
                else "${item.pagesRead}/${item.book.pageCount} pages",
                color = TextSecondary,
                fontSize = 12.sp
            )
        if (!isPhysical) {
            Spacer(Modifier.height(12.dp))
            // Slim custom progress bar
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(6.dp)
                    .clip(RoundedCornerShape(3.dp))
                    .background(InkBorder)
            ) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth(progress.coerceIn(0f, 1f))
                        .height(6.dp)
                        .clip(RoundedCornerShape(3.dp))
                        .background(GrassGreen)
                )
            }
        }
        Spacer(Modifier.height(8.dp))
        Text(
            text = "${item.pagesRead * RewardsManager.POINTS_PER_PAGE} pts earned from this book" +
                    if (isPhysical) "  ·  tap to log a session" else "",
            color = TextSecondary,
            fontSize = 11.sp
        )
    }
}
