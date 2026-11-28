package com.example.touchgrass.presentation.tools

import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import com.example.touchgrass.core.discipline.PlanField
import com.example.touchgrass.features.weeklyplan.WeeklyPlanRepository
import com.example.touchgrass.features.weeklyplan.WeeklyPlanState
import kotlinx.coroutines.flow.MutableStateFlow
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.example.touchgrass.core.data.SettingsRepository
import com.example.touchgrass.core.rewards.RewardsManager
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import javax.inject.Inject
import com.example.touchgrass.core.data.db.BookEntity
import com.example.touchgrass.features.reading.data.BookRepository
import kotlinx.coroutines.flow.map

@HiltViewModel
class ToolsHubViewModel @Inject constructor(
    rewards: RewardsManager,
    private val settings: SettingsRepository,
    books: BookRepository,
    private val weeklyPlanRepo: WeeklyPlanRepository
) : ViewModel() {
    val points: StateFlow<Int> = rewards.pointsBalance

    val pdfBooks = books.books.map { list -> list.filter { it.book.type == BookEntity.TYPE_PDF } }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())
    val forceReadBookId = settings.forceReadBookId
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), null)

    fun chooseBook(id: Long) {
        viewModelScope.launch { settings.setForceReadBookId(id) }
    }

    val forceReadEnabled: StateFlow<Boolean> = settings.readingGateEnabled
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), false)

    val nudgeIntervalMinutes: StateFlow<Int> = settings.nudgeIntervalMinutes
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), SettingsRepository.DEFAULT_NUDGE_MINUTES)

    /** Weekly plan lock — drives the lock badge on the force-read controls. */
    val weeklyPlan: StateFlow<WeeklyPlanState> = weeklyPlanRepo.state

    /** Refused loosening while the weekly plan is locked, for a snackbar. */
    val lockMessage = MutableStateFlow<String?>(null)

    // Both go through the weekly plan (which also disarms an owed gate when turned off).
    fun setForceRead(enabled: Boolean) {
        viewModelScope.launch {
            val result = weeklyPlanRepo.updateEffective { it.copy(forceReadEnabled = enabled) }
            if (result.refused.any { it == PlanField.FORCE_READ_ENABLED }) {
                lockMessage.value = "Locked by your weekly plan — force read stays on until the lock ends."
            }
        }
    }

    fun setNudgeInterval(minutes: Int) {
        viewModelScope.launch {
            val result = weeklyPlanRepo.updateEffective { it.copy(forceReadEveryMin = minutes) }
            if (result.refused.any { it == PlanField.FORCE_READ_INTERVAL }) {
                lockMessage.value = "Locked by your weekly plan — you can shorten the interval, not lengthen it."
            }
        }
    }
}
