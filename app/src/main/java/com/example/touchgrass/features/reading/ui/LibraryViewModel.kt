package com.example.touchgrass.features.reading.ui

import android.net.Uri
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.example.touchgrass.core.data.db.BookEntity
import com.example.touchgrass.core.data.db.BookWithProgress
import com.example.touchgrass.core.rewards.RewardsManager
import com.example.touchgrass.features.reading.data.BookRepository
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import timber.log.Timber
import javax.inject.Inject
import com.example.touchgrass.core.data.SettingsRepository
import com.example.touchgrass.features.reading.canRemoveBook
import com.example.touchgrass.features.reading.chooseForceReadBook
import com.example.touchgrass.features.weeklyplan.WeeklyPlanRepository
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.CancellationException
import java.time.format.DateTimeFormatter

@HiltViewModel
class LibraryViewModel @Inject constructor(
    private val repo: BookRepository,
    private val settings: SettingsRepository,
    private val weeklyPlanRepo: WeeklyPlanRepository,
    rewards: RewardsManager
) : ViewModel() {
    val books: StateFlow<List<BookWithProgress>> = repo.books
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())
    val points: StateFlow<Int> = rewards.pointsBalance

    val forceReadBookId = settings.forceReadBookId
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), null)
    val forceReadEnabled = settings.readingGateEnabled
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), false)
    var checkingRemoval by mutableStateOf(false)
        private set
    var removalBook by mutableStateOf<BookEntity?>(null)
        private set
    var removalReason by mutableStateOf<String?>(null)
        private set
    var message by mutableStateOf<String?>(null)
        private set
    private var removing = false

    fun clearMessage() { message = null }

    fun useForForceRead(book: BookEntity) {
        if (book.type != BookEntity.TYPE_PDF) return
        viewModelScope.launch {
            settings.setForceReadBookId(book.id)
            val suffix = if (settings.readingGateEnabled.first()) "" else " — turn it on in Tools"
            message = "Force read will open \"${book.title}\"$suffix"
        }
    }

    fun dismissRemoval() { removalBook = null }

    private suspend fun removalBlockReason(book: BookEntity): String? {
        val state = weeklyPlanRepo.currentState()
        if (canRemoveBook(book, repo.books.first().map { it.book }, state.plan, state.window)) return null
        val until = state.window.lockedUntil?.atZone(state.zone)
            ?.format(DateTimeFormatter.ofPattern("EEEE, d MMM")) ?: "the lock ends"
        return "Force read is locked on until $until by your weekly plan. Add another PDF first."
    }

    fun prepareRemoval(book: BookEntity) {
        if (checkingRemoval || removing) return
        checkingRemoval = true
        viewModelScope.launch {
            try {
                // Waits for the cached plan to load and reevaluates its lock offline too.
                weeklyPlanRepo.refresh().join()
                removalReason = removalBlockReason(book)
                removalBook = book
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                message = "Could not check your weekly plan. Try again."
            } finally {
                checkingRemoval = false
            }
        }
    }

    fun removeBook(book: BookEntity) {
        if (removing) return
        removing = true
        removalBook = null
        viewModelScope.launch {
            try {
                weeklyPlanRepo.refresh().join()
                val before = repo.books.first().map { it.book }
                val chosenId = settings.forceReadBookId.first()
                val previous = chooseForceReadBook(
                    before.firstOrNull { it.id == chosenId },
                    before.firstOrNull { it.type == BookEntity.TYPE_PDF }
                )
                val removed = repo.deleteBook(book) {
                    removalReason = removalBlockReason(book)
                    removalReason == null
                }
                if (!removed) {
                    removalBook = book
                    return@launch
                }
                val remaining = repo.books.first().filter { it.book.type == BookEntity.TYPE_PDF }
                if (settings.forceReadBookId.first() == book.id) {
                    settings.setForceReadBookId(remaining.firstOrNull()?.book?.id)
                }
                if (remaining.isEmpty()) settings.setReadingGatePending(false)
                val nextId = settings.forceReadBookId.first()
                val next = chooseForceReadBook(
                    remaining.firstOrNull { it.book.id == nextId }?.book, remaining.firstOrNull()?.book
                )
                val consequence = when {
                    book.type != BookEntity.TYPE_PDF || !settings.readingGateEnabled.first() -> ""
                    next == null -> ". Force read is paused until you add a PDF."
                    previous?.id == book.id -> ". Force read now opens \"${next.title}\"."
                    else -> ""
                }
                message = "Removed \"${book.title}\"$consequence"
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Timber.tag("Reading").e(e, "Remove failed")
                message = e.message ?: "Could not remove this book. Try again."
            } finally {
                removing = false
            }
        }
    }

    var importing by mutableStateOf(false)
        private set
    var importError by mutableStateOf<String?>(null)
        private set

    fun addBook(uri: Uri?) {
        if (uri == null) return
        viewModelScope.launch {
            importing = true
            importError = null
            try {
                repo.addBook(uri)
            } catch (e: Exception) {
                Timber.tag("Reading").e(e, "Import failed")
                importError = e.message ?: "Could not import that PDF"
            } finally {
                importing = false
            }
        }
    }

    fun addPhysicalBook(title: String) {
        viewModelScope.launch { repo.addPhysicalBook(title) }
    }
}
