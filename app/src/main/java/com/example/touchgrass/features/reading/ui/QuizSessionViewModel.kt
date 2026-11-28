package com.example.touchgrass.features.reading.ui

import android.content.Context
import android.net.Uri
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.example.touchgrass.core.rewards.RewardsManager
import com.example.touchgrass.features.reading.ReadingCredit
import com.example.touchgrass.features.reading.data.BookRepository
import com.example.touchgrass.features.reading.quiz.QuizGenerationException
import com.example.touchgrass.features.reading.quiz.QuizCoordinator
import com.example.touchgrass.features.reading.quiz.QuizQuestion
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import timber.log.Timber
import java.io.File
import java.util.UUID
import javax.inject.Inject

sealed interface QuizPhase {
    data object Removed : QuizPhase
    data object Capture : QuizPhase
    data object Generating : QuizPhase
    data class Quiz(val questions: List<QuizQuestion>) : QuizPhase
    data class Result(
        val correct: Int,
        val total: Int,
        val passed: Boolean,
        val pagesCredited: Int,
        val pointsEarned: Int,
        val questions: List<QuizQuestion>,
        val answers: Map<Int, Int>
    ) : QuizPhase
}

data class QuizUiState(
    val bookTitle: String = "",
    val phase: QuizPhase = QuizPhase.Capture,
    val photos: List<File> = emptyList(),
    val answers: Map<Int, Int> = emptyMap(),
    val error: String? = null
)

@HiltViewModel
class QuizSessionViewModel @Inject constructor(
    savedStateHandle: SavedStateHandle,
    @ApplicationContext private val context: Context,
    private val repo: BookRepository,
    private val rewards: RewardsManager,
    private val readingCredit: ReadingCredit,
    private val quizCoordinator: QuizCoordinator
) : ViewModel() {

    private val bookId: Long = checkNotNull(savedStateHandle["bookId"])

    private val _uiState = MutableStateFlow(QuizUiState())
    val uiState: StateFlow<QuizUiState> = _uiState.asStateFlow()

    val points: StateFlow<Int> = rewards.pointsBalance

    init {
        viewModelScope.launch {
            repo.observeBook(bookId).collect { book ->
                if (book == null) {
                    _uiState.update {
                        it.copy(phase = QuizPhase.Removed, error = "This book was removed from your library.")
                    }
                } else {
                    updateSession { it.copy(bookTitle = book.title) }
                }
            }
        }
    }

    /** Late camera, import, generation and credit callbacks cannot revive a removed session. */
    private fun updateSession(transform: (QuizUiState) -> QuizUiState) {
        _uiState.update { if (it.phase == QuizPhase.Removed) it else transform(it) }
    }

    fun newPhotoFile(): File {
        val dir = File(context.cacheDir, "quiz").apply { mkdirs() }
        return File(dir, "${UUID.randomUUID()}.jpg")
    }

    fun onPhotoTaken(file: File) {
        if (_uiState.value.phase == QuizPhase.Removed) {
            file.delete()
            return
        }
        if (file.exists() && file.length() > 0) {
            updateSession { it.copy(photos = it.photos + file, error = null) }
        }
    }

    fun importFromGallery(uris: List<Uri>) {
        if (uris.isEmpty() || _uiState.value.phase == QuizPhase.Removed) return
        viewModelScope.launch(Dispatchers.IO) {
            val copied = uris.mapNotNull { uri ->
                runCatching {
                    val file = newPhotoFile()
                    context.contentResolver.openInputStream(uri)?.use { input ->
                        file.outputStream().use { input.copyTo(it) }
                    }
                    file.takeIf { it.length() > 0 }
                }.getOrNull()
            }
            if (_uiState.value.phase == QuizPhase.Removed) copied.forEach(File::delete)
            updateSession { it.copy(photos = it.photos + copied, error = null) }
        }
    }

    fun removePhoto(file: File) {
        file.delete()
        updateSession { it.copy(photos = it.photos - file) }
    }

    fun generateQuiz() {
        if (_uiState.value.phase == QuizPhase.Removed) return
        val photos = _uiState.value.photos
        if (photos.isEmpty()) return
        updateSession { it.copy(phase = QuizPhase.Generating, answers = emptyMap(), error = null) }
        viewModelScope.launch {
            try {
                val questions = quizCoordinator.makeQuiz(photos)
                updateSession { it.copy(phase = QuizPhase.Quiz(questions)) }
            } catch (e: QuizGenerationException) {
                updateSession { it.copy(phase = QuizPhase.Capture, error = e.message) }
            } catch (e: Exception) {
                Timber.tag("Quiz").e(e, "Quiz generation failed")
                updateSession {
                    it.copy(phase = QuizPhase.Capture, error = "Something went wrong. Try again.")
                }
            }
        }
    }

    fun selectAnswer(questionIndex: Int, optionIndex: Int) {
        updateSession { it.copy(answers = it.answers + (questionIndex to optionIndex)) }
    }

    fun submit() {
        val state = _uiState.value
        val quiz = state.phase as? QuizPhase.Quiz ?: return
        if (state.answers.size < quiz.questions.size) return

        val correct = quiz.questions.withIndex()
            .count { (i, q) -> state.answers[i] == q.correctIndex }
        // Pass bar: at least 2 of 3 (score >= 2/3 of total)
        val passed = correct * 3 >= quiz.questions.size * 2

        viewModelScope.launch {
            var credited = 0
            var earned = 0
            val exists = repo.withBook(bookId) {
                if (passed) {
                    val pages = repo.creditPhysicalPages(bookId, state.photos.size)
                    credited = pages.size
                    readingCredit.recordVerifiedPages(bookId, pages)
                    earned = credited * RewardsManager.POINTS_PER_PAGE
                    // Session photos are consumed once credited
                    withContext(Dispatchers.IO) { state.photos.forEach(File::delete) }
                }
                true
            } ?: false
            if (!exists) {
                _uiState.update { it.copy(phase = QuizPhase.Removed, error = "This book was removed from your library.") }
                return@launch
            }
            updateSession {
                it.copy(
                    phase = QuizPhase.Result(
                        correct = correct,
                        total = quiz.questions.size,
                        passed = passed,
                        pagesCredited = credited,
                        pointsEarned = earned,
                        questions = quiz.questions,
                        answers = state.answers
                    ),
                    photos = if (passed) emptyList() else it.photos
                )
            }
        }
    }

    /** After a failed quiz: new questions on the same photos. */
    fun retry() = generateQuiz()

    /** After a pass: back to capture for the next reading session. */
    fun startNewSession() {
        updateSession { it.copy(phase = QuizPhase.Capture, answers = emptyMap(), error = null) }
    }
}
