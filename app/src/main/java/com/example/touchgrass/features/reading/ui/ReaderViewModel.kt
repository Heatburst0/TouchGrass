package com.example.touchgrass.features.reading.ui

import kotlinx.coroutines.flow.first
import java.util.concurrent.ConcurrentHashMap
import android.content.Context
import android.graphics.Bitmap
import android.util.LruCache
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.example.touchgrass.core.rewards.RewardsManager
import com.example.touchgrass.features.reading.ReadingCredit
import com.example.touchgrass.features.reading.data.BookRepository
import com.example.touchgrass.features.reading.pdf.PdfBookRenderer
import com.example.touchgrass.features.reading.quiz.QuizGenerationException
import com.example.touchgrass.features.reading.quiz.QuizCoordinator
import com.example.touchgrass.features.reading.quiz.QuizQuestion
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import timber.log.Timber
import java.io.File
import javax.inject.Inject

data class ReaderUiState(
    val title: String = "",
    val pageCount: Int = 0,
    val startPage: Int = 0,
    val loaded: Boolean = false,
    val error: String? = null,
    val removed: Boolean = false
)

/** In-reader quiz that converts pending (dwell-read) pages into points. */
sealed interface PdfQuizPhase {
    data object None : PdfQuizPhase
    data object Generating : PdfQuizPhase
    data class Active(val questions: List<QuizQuestion>, val pages: List<Int>) : PdfQuizPhase
    data class Result(
        val correct: Int,
        val total: Int,
        val passed: Boolean,
        val pagesCredited: Int,
        val pointsEarned: Int,
        val questions: List<QuizQuestion>,
        val answers: Map<Int, Int>
    ) : PdfQuizPhase
}

@HiltViewModel
class ReaderViewModel @Inject constructor(
    savedStateHandle: SavedStateHandle,
    @ApplicationContext private val context: Context,
    private val repo: BookRepository,
    private val rewards: RewardsManager,
    private val readingCredit: ReadingCredit,
    private val quizCoordinator: QuizCoordinator
) : ViewModel() {

    private val bookId: Long = checkNotNull(savedStateHandle["bookId"])

    private val _uiState = MutableStateFlow(ReaderUiState())
    val uiState: StateFlow<ReaderUiState> = _uiState.asStateFlow()

    /** Quiz-verified pages (already paid out). */
    val verifiedPages: StateFlow<Set<Int>> = repo.verifiedPages(bookId)
        .map { it.toSet() }
        .stateIn(viewModelScope, SharingStarted.Eagerly, emptySet())

    /** Dwell-read pages waiting for a quiz — worth nothing until verified. */
    val pendingPages: StateFlow<Set<Int>> = repo.pendingPages(bookId)
        .map { it.toSet() }
        .stateIn(viewModelScope, SharingStarted.Eagerly, emptySet())

    val points: StateFlow<Int> = rewards.pointsBalance

    private val _quizPhase = MutableStateFlow<PdfQuizPhase>(PdfQuizPhase.None)
    val quizPhase: StateFlow<PdfQuizPhase> = _quizPhase.asStateFlow()

    private val _quizAnswers = MutableStateFlow<Map<Int, Int>>(emptyMap())
    val quizAnswers: StateFlow<Map<Int, Int>> = _quizAnswers.asStateFlow()

    private val _quizError = MutableStateFlow<String?>(null)
    val quizError: StateFlow<String?> = _quizError.asStateFlow()

    /** Short-lived toast-style flash ("Page read — quiz to earn points"). */
    private val _flash = MutableStateFlow<String?>(null)
    val flash: StateFlow<String?> = _flash.asStateFlow()

    private var renderer: PdfBookRenderer? = null
    private val bitmapCache = LruCache<Int, Bitmap>(4)
    private var dwellJob: Job? = null
    private var flashJob: Job? = null

    /** OCR'd text of pending pages, read in the background so the quiz only waits on the AI. */
    private val pageTexts = ConcurrentHashMap<Int, String>()

    init {
        viewModelScope.launch {
            repo.observeBook(bookId).collect { current ->
                if (current == null) {
                    dwellJob?.cancel()
                    closeQuiz()
                    _uiState.value = ReaderUiState(error = "This book was removed from your library.", removed = true)
                }
            }
        }
        viewModelScope.launch {
            val book = repo.getBook(bookId)
            if (book == null) {
                _uiState.value = ReaderUiState(error = "This book was removed from your library.", removed = true)
            } else if (!File(book.filePath).exists()) {
                if (!_uiState.value.removed) _uiState.value = ReaderUiState(error = "This book's file is missing.")
            } else {
                renderer = try {
                    PdfBookRenderer(File(book.filePath))
                } catch (e: Exception) {
                    if (!_uiState.value.removed) _uiState.value = ReaderUiState(error = "This book's file is missing.")
                    return@launch
                }
                if (_uiState.value.removed) return@launch
                _uiState.value = ReaderUiState(
                    title = book.title,
                    pageCount = book.pageCount,
                    startPage = book.lastPage.coerceIn(0, (book.pageCount - 1).coerceAtLeast(0)),
                    loaded = true
                )
                repo.pendingPages(bookId).first().sorted().take(MAX_QUIZ_PAGES).forEach(::prefetchText)
            }
        }
    }

    suspend fun renderPage(pageIndex: Int, targetWidth: Int): Bitmap? {
        bitmapCache.get(pageIndex)?.let { return it }
        val bmp = try {
            renderer?.render(pageIndex, targetWidth)
        } catch (e: Exception) {
            Timber.tag("Reading").e(e, "Render failed for page %d", pageIndex)
            null
        }
        if (bmp != null) bitmapCache.put(pageIndex, bmp)
        return bmp
    }

    /**
     * Dwell tracking: after [PAGE_DWELL_MS] on a page it becomes PENDING.
     * No points are awarded here — only the quiz pays out.
     */
    fun onPageSettled(pageIndex: Int) {
        if (_uiState.value.removed) return
        viewModelScope.launch { repo.saveLastPage(bookId, pageIndex) }
        dwellJob?.cancel()
        if (pageIndex in verifiedPages.value || pageIndex in pendingPages.value) return
        dwellJob = viewModelScope.launch {
            delay(PAGE_DWELL_MS)
            if (repo.markPagePending(bookId, pageIndex)) {
                prefetchText(pageIndex)
                showFlash("Page read - take the quiz to claim +${RewardsManager.POINTS_PER_PAGE} pts")
            }
        }
    }

    // ---- In-reader quiz ----

    fun startQuiz() {
        if (_uiState.value.removed) return
        val pages = pendingPages.value.sorted().take(MAX_QUIZ_PAGES)
        if (pages.isEmpty() || _quizPhase.value == PdfQuizPhase.Generating) return
        _quizError.value = null
        _quizAnswers.value = emptyMap()
        _quizPhase.value = PdfQuizPhase.Generating

        viewModelScope.launch {
            val files = mutableListOf<File>()
            try {
                val prefetched = pages.mapNotNull { pageTexts[it] }
                val questions = if (prefetched.size == pages.size) {
                    // Text already read in the background: straight to the AI (or offline quiz).
                    quizCoordinator.makeQuizFromText(prefetched.joinToString("\n\n")) {
                        files += renderQuizPages(pages)
                        quizCoordinator.makeQuiz(files)
                    }
                } else {
                    files += renderQuizPages(pages)
                    quizCoordinator.makeQuiz(files)
                }
                if (!_uiState.value.removed) _quizPhase.value = PdfQuizPhase.Active(questions, pages)
            } catch (e: QuizGenerationException) {
                _quizPhase.value = PdfQuizPhase.None
                _quizError.value = e.message
            } catch (e: Exception) {
                Timber.tag("Quiz").e(e, "PDF quiz generation failed")
                _quizPhase.value = PdfQuizPhase.None
                _quizError.value = "Something went wrong. Try again."
            } finally {
                withContext(Dispatchers.IO) { files.forEach(File::delete) }
            }
        }
    }

    /** Render [pages] to JPEGs — same input shape as page photos. */
    private suspend fun renderQuizPages(pages: List<Int>): List<File> = withContext(Dispatchers.IO) {
        val dir = File(context.cacheDir, "quiz").apply { mkdirs() }
        pages.map { index ->
            val bmp = renderPage(index, QUIZ_RENDER_WIDTH_PX)
                ?: throw QuizGenerationException("Couldn't render page ${index + 1}.")
            File(dir, "pdf_${bookId}_$index.jpg").also { file ->
                file.outputStream().use { bmp.compress(Bitmap.CompressFormat.JPEG, 85, it) }
            }
        }
    }

    /** Best-effort background OCR of one page; the quiz falls back to doing it inline. */
    private fun prefetchText(pageIndex: Int) {
        if (pageTexts.containsKey(pageIndex)) return
        viewModelScope.launch {
            val files = runCatching { renderQuizPages(listOf(pageIndex)) }.getOrElse { return@launch }
            try {
                pageTexts[pageIndex] = quizCoordinator.readText(files)
            } finally {
                withContext(Dispatchers.IO) { files.forEach(File::delete) }
            }
        }
    }

    fun selectAnswer(questionIndex: Int, optionIndex: Int) {
        _quizAnswers.value = _quizAnswers.value + (questionIndex to optionIndex)
    }

    fun submitQuiz() {
        val phase = _quizPhase.value as? PdfQuizPhase.Active ?: return
        val answers = _quizAnswers.value
        if (answers.size < phase.questions.size) return

        val correct = phase.questions.withIndex()
            .count { (i, q) -> answers[i] == q.correctIndex }
        val passed = correct * 3 >= phase.questions.size * 2 // >= 2/3

        viewModelScope.launch {
            var earned = 0
            val exists = repo.withBook(bookId) {
                if (passed) {
                    repo.verifyPages(bookId, phase.pages)
                    readingCredit.recordVerifiedPages(bookId, phase.pages)
                    earned = phase.pages.size * RewardsManager.POINTS_PER_PAGE
                }
                true
            } ?: false
            if (!exists || _uiState.value.removed) return@launch
            _quizPhase.value = PdfQuizPhase.Result(
                correct = correct,
                total = phase.questions.size,
                passed = passed,
                pagesCredited = if (passed) phase.pages.size else 0,
                pointsEarned = earned,
                questions = phase.questions,
                answers = answers
            )
        }
    }

    fun retryQuiz() = startQuiz()

    fun closeQuiz() {
        _quizPhase.value = PdfQuizPhase.None
        _quizAnswers.value = emptyMap()
    }

    private fun showFlash(message: String) {
        flashJob?.cancel()
        flashJob = viewModelScope.launch {
            _flash.value = message
            delay(2500)
            _flash.value = null
        }
    }

    override fun onCleared() {
        super.onCleared()
        // onCleared is main-thread; the mutex-guarded close is quick
        runBlocking { renderer?.close() }
    }

    companion object {
        const val PAGE_DWELL_MS = 20_000L
        const val MAX_QUIZ_PAGES = 4
        private const val QUIZ_RENDER_WIDTH_PX = 1280
    }
}
