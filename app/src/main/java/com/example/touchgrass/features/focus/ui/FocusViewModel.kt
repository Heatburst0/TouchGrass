package com.example.touchgrass.features.focus.ui

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.example.touchgrass.core.data.SettingsRepository
import com.example.touchgrass.core.data.db.FocusStats
import com.example.touchgrass.core.discipline.PlanField
import com.example.touchgrass.core.notifications.NotifChannel
import com.example.touchgrass.core.notifications.Notifier
import com.example.touchgrass.core.remote.LaptopStatus
import com.example.touchgrass.core.remote.LaptopStatusRepository
import com.example.touchgrass.core.screentime.ScreenTimeNudger
import com.example.touchgrass.features.focus.AppInfo
import com.example.touchgrass.features.focus.AutoFocusRepository
import com.example.touchgrass.features.focus.FocusConfig
import com.example.touchgrass.features.focus.FocusSchedule
import com.example.touchgrass.features.focus.FocusScheduleRepository
import com.example.touchgrass.features.focus.FocusSessionManager
import com.example.touchgrass.features.focus.InstalledApps
import com.example.touchgrass.features.focus.LaptopCountdown
import com.example.touchgrass.features.focus.LaptopCountdownNotifier
import com.example.touchgrass.features.focus.SkipOutcome
import com.example.touchgrass.features.focus.insights.AppCategoryLookup
import com.example.touchgrass.features.focus.insights.RecordItem
import com.example.touchgrass.features.focus.insights.RecordMerger
import com.example.touchgrass.features.focus.insights.UsageEventsSource
import com.example.touchgrass.features.weeklyplan.WeeklyPlanRepository
import com.example.touchgrass.features.weeklyplan.WeeklyPlanState
import com.example.touchgrass.features.worktargets.WorkTargetsRepository
import com.example.touchgrass.features.worktargets.ui.TargetRow
import com.example.touchgrass.features.worktargets.ui.buildTargetRows
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import javax.inject.Inject

/** Only suggest apps used at least this much in the last week. */
private const val SUGGEST_MIN_WEEK_MS = 20 * 60_000L
private const val SUGGEST_MAX = 3
private const val WEEK_MS = 7 * 24 * 60 * 60_000L

@HiltViewModel
class FocusViewModel @Inject constructor(
    private val manager: FocusSessionManager,
    private val settings: SettingsRepository,
    private val installedApps: InstalledApps,
    private val scheduleRepo: FocusScheduleRepository,
    private val usageEvents: UsageEventsSource,
    private val appCategories: AppCategoryLookup,
    private val weeklyPlanRepo: WeeklyPlanRepository,
    private val workTargets: WorkTargetsRepository,
    private val autoFocus: AutoFocusRepository,
    private val laptopStatusRepo: LaptopStatusRepository,
    private val countdownNotifier: LaptopCountdownNotifier,
    private val notifier: Notifier
) : ViewModel() {
    val laptopCountdowns = autoFocus.countdowns
    val autoFocusWeek = autoFocus.week
    val skippingCountdowns = MutableStateFlow<Set<Pair<String, String>>>(emptySet())
    val countdownError = MutableStateFlow<String?>(null)
    /** The countdown [countdownError] is about; the error is dropped once that row is gone. */
    private var countdownErrorKey: Pair<String, String>? = null
    /** Skips started from this screen (not the notification), kept until the server settles them. */
    private val screenSkips = mutableSetOf<Pair<String, String>>()

    fun skipCountdown(row: LaptopCountdown) {
        val key = row.deviceId to row.shownAt
        if (key in skippingCountdowns.value) return
        skippingCountdowns.value += key
        screenSkips += key
        countdownNotifier.markSkipping(row)
        viewModelScope.launch {
            try {
                autoFocus.skip(row)
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                skippingCountdowns.value -= key
                screenSkips -= key
                countdownNotifier.clearSkipping(row)
                countdownErrorKey = key
                countdownError.value = "Couldn't reach your laptop. Check your connection, or press Skip on the laptop."
            }
        }
    }

    private fun onSkipSettled(outcome: SkipOutcome) {
        if (screenSkips.none { it in outcome.keys }) return // started from the notification
        screenSkips -= outcome.keys
        countdownErrorKey = null
        countdownError.value = outcome.message
    }

    /** Suppresses the countdown notification while this screen shows the card itself. */
    fun setScreenVisible(visible: Boolean) = countdownNotifier.setFocusScreenVisible(visible)

    /** Whether laptop-countdown notifications can actually appear (permission + channel on). */
    fun countdownNotificationsOn(): Boolean = notifier.canShow(NotifChannel.AUTOFOCUS)

    val remoteMessage = manager.remoteMessage
    val joinedLabel = manager.joinedLabel
    val laptopSession = autoFocus.laptopSession
    val activeSession = manager.activeSession
    val rememberedBlocked = settings.focusBlockedPackages

    /** "Your record": phone + laptop sessions, a synced pair merged into one row. */
    val recordItems: StateFlow<List<RecordItem>> = manager.recentSessions
        .map { RecordMerger.merge(it) }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())
    val recordStats: StateFlow<FocusStats> = recordItems
        .map { RecordMerger.stats(it) }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), FocusStats(0, 0, 0))

    private val weekUsage = MutableStateFlow<Map<String, Long>>(emptyMap())
    private val dismissedSuggestions = MutableStateFlow<Set<String>>(emptySet())

    /** Social / entertainment apps used a lot this week that focus doesn't block yet. */
    val blockSuggestions: StateFlow<List<BlockSuggestion>> =
        combine(weekUsage, rememberedBlocked, dismissedSuggestions) { usage, remembered, dismissed ->
            val blocked = remembered.ifEmpty { ScreenTimeNudger.WATCHED_PACKAGES }
            usage.entries
                .filter { (pkg, ms) ->
                    ms >= SUGGEST_MIN_WEEK_MS && pkg !in blocked && pkg !in dismissed &&
                        appCategories.isDistracting(pkg)
                }
                .sortedByDescending { it.value }
                .take(SUGGEST_MAX)
                .map { BlockSuggestion(it.key, installedApps.label(it.key), it.value) }
        }
            .flowOn(Dispatchers.Default)
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    /** Add a suggested app to the focus blocklist. */
    fun blockSuggested(pkg: String) {
        viewModelScope.launch {
            // Adding a block is always allowed (it's stricter), even while locked.
            weeklyPlanRepo.updateEffective { plan ->
                plan.copy(blockedPackages = plan.blockedPackages.ifEmpty { ScreenTimeNudger.WATCHED_PACKAGES } + pkg)
            }
        }
    }

    /** Weekly plan lock — drives the lock pills and which blocked apps can be removed. */
    val weeklyPlan: StateFlow<WeeklyPlanState> = weeklyPlanRepo.state

    /** Refused loosening while the weekly plan is locked, for a snackbar. */
    val lockMessage = MutableStateFlow<String?>(null)

    /** Work targets with a weekly quota, for the "Weekly quotas" summary. */
    val quotaRows: StateFlow<List<TargetRow>> =
        combine(workTargets.targets, workTargets.usage, weeklyPlanRepo.state) { targets, usage, plan ->
            buildTargetRows(targets, usage, plan.plan.focusQuotaMinutes).filter { it.quotaMin > 0 }
        }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    /** Targets that start focus on their own when you open them on the laptop. */
    val autoFocusTargets: StateFlow<Int> = workTargets.targets
        .map { list -> list.count { it.enabled && it.autoFocus } }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), 0)

    val laptopStatus = MutableStateFlow<LaptopStatus>(LaptopStatus.Unknown)

    /** "Not now": hide the current suggestions for this visit. */
    fun dismissSuggestions() {
        dismissedSuggestions.value = dismissedSuggestions.value + blockSuggestions.value.map { it.packageName }
    }
    val schedules = scheduleRepo.schedules
    val syncToLaptop = settings.syncFocusToLaptop
    val blockSitesOnLaptop = settings.blockSitesOnLaptop
    val violations: Int get() = manager.violations

    fun setSyncToLaptop(v: Boolean) { viewModelScope.launch { settings.setSyncFocusToLaptop(v) } }
    fun setBlockSites(v: Boolean) { viewModelScope.launch { settings.setBlockSitesOnLaptop(v) } }

    val apps = MutableStateFlow<List<AppInfo>>(emptyList())

    init {
        viewModelScope.launch { autoFocus.skipConfirmed.collect(::onSkipSettled) }
        viewModelScope.launch {
            laptopCountdowns.collect { rows ->
                val keys = rows.map { it.deviceId to it.shownAt }.toSet()
                skippingCountdowns.value = skippingCountdowns.value.intersect(keys)
                if (countdownErrorKey?.let { it !in keys } == true) {
                    countdownErrorKey = null
                    countdownError.value = null
                }
            }
        }
        viewModelScope.launch { apps.value = installedApps.launchable() }
        viewModelScope.launch {
            weekUsage.value = usageEvents.totalForegroundMillis(System.currentTimeMillis() - WEEK_MS)
        }
    }

    /** Screen-owned refresh: cancellation stops requests when Focus is no longer visible. */
    suspend fun refreshFocusData() {
        autoFocus.requestRefresh() // observed app-wide; just catch up on anything missed
        coroutineScope {
            launch { laptopStatus.value = laptopStatusRepo.status() }
            launch { workTargets.refresh() }
        }
    }

    /** Usage isn't delivered by work-target realtime updates; poll during a session. */
    suspend fun refreshQuotaUsage() {
        workTargets.refreshUsage()
    }

    fun start(config: FocusConfig, syncToLaptop: Boolean, blockSites: Boolean) =
        manager.start(config, syncToLaptop, blockSites)
    fun endEarly() = manager.endEarly()
    fun clearToIdle() = manager.clearToIdle()
    fun settleIfComplete() = manager.settleIfComplete()

    /** Goes through the weekly plan: adding apps always works; removing respects today's ceiling. */
    fun saveBlocked(packages: Set<String>) {
        viewModelScope.launch {
            val result = weeklyPlanRepo.updateEffective { it.copy(blockedPackages = packages) }
            if (PlanField.BLOCKED_APPS in result.refused) {
                lockMessage.value = "Locked by your weekly plan — you can add apps, not remove them."
            }
        }
    }
    fun label(pkg: String): String = installedApps.label(pkg)

    fun addSchedule(schedule: FocusSchedule) {
        viewModelScope.launch { scheduleRepo.create(schedule) }
    }
    fun deleteSchedule(id: String) {
        viewModelScope.launch { scheduleRepo.delete(id) }
    }
}
