package com.example.touchgrass.presentation.tools

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.RadioButton
import androidx.compose.material3.RadioButtonDefaults
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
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
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.touchgrass.core.data.db.BookWithProgress
import com.example.touchgrass.features.reading.chooseForceReadBook
import com.example.touchgrass.ui.theme.GrassGreen
import com.example.touchgrass.ui.theme.Ink
import com.example.touchgrass.ui.theme.InkBorder
import com.example.touchgrass.ui.theme.InkElevated
import com.example.touchgrass.ui.theme.TextPrimary
import com.example.touchgrass.ui.theme.TextSecondary

@Composable
internal fun ForceReadCard(
    enabled: Boolean,
    books: List<BookWithProgress>,
    chosenId: Long?,
    onEnabledChange: (Boolean) -> Unit,
    onChoose: (Long) -> Unit,
    onOpenLibrary: () -> Unit
) {
    var showPicker by remember { mutableStateOf(false) }
    val current = chooseForceReadBook(
        books.firstOrNull { it.book.id == chosenId }?.book, books.firstOrNull()?.book
    )
    if (showPicker && books.isNotEmpty()) {
        AlertDialog(
            onDismissRequest = { showPicker = false },
            containerColor = InkElevated,
            title = { Text("Force-read book", color = TextPrimary) },
            text = {
                LazyColumn {
                    items(books, key = { it.book.id }) { item ->
                        Row(
                            modifier = Modifier.fillMaxWidth().clickable {
                                onChoose(item.book.id)
                                showPicker = false
                            }.padding(vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            RadioButton(
                                selected = current?.id == item.book.id,
                                onClick = null,
                                colors = RadioButtonDefaults.colors(
                                    selectedColor = TextPrimary, unselectedColor = TextSecondary
                                )
                            )
                            Column(Modifier.weight(1f).padding(start = 10.dp)) {
                                Text(item.book.title, color = TextPrimary, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                Text(
                                    "${item.pagesRead}/${item.book.pageCount} pages",
                                    color = TextSecondary, fontSize = 12.sp
                                )
                            }
                        }
                    }
                }
            },
            confirmButton = {},
            dismissButton = {
                TextButton(onClick = { showPicker = false }) { Text("Cancel", color = TextPrimary) }
            }
        )
    }
    Row(
        modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp))
            .background(Ink).border(1.dp, InkBorder, RoundedCornerShape(12.dp))
            .padding(horizontal = 14.dp, vertical = 8.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(Modifier.weight(1f)) {
            Text("Force-read mode", color = TextPrimary, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
            Text(
                "Your PDF takes over the screen; watching stays blocked until you verify 1 page",
                color = TextSecondary, fontSize = 11.sp, lineHeight = 14.sp
            )
            if (current == null) {
                Text(
                    if (enabled) "Force read is paused until you add a PDF · Open Library"
                    else "Force read needs a PDF · Open Library", color = TextPrimary, fontSize = 12.sp,
                    modifier = Modifier.clickable(onClick = onOpenLibrary).padding(vertical = 8.dp)
                )
            } else {
                Text(
                    "Opens: ${current.title}", color = TextPrimary, fontSize = 12.sp,
                    maxLines = 1, overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.padding(vertical = 8.dp)
                )
                if (books.size >= 2) {
                    TextButton(onClick = { showPicker = true }, modifier = Modifier.heightIn(min = 48.dp)) {
                        Text("Change", color = TextPrimary)
                    }
                }
            }
        }
        Switch(
            checked = enabled,
            onCheckedChange = onEnabledChange,
            enabled = books.isNotEmpty() || enabled,
            colors = SwitchDefaults.colors(
                checkedThumbColor = Ink, checkedTrackColor = GrassGreen,
                uncheckedThumbColor = TextSecondary, uncheckedTrackColor = InkBorder
            )
        )
    }
}
