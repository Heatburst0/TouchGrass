package com.example.touchgrass.core.manager

import android.view.accessibility.AccessibilityNodeInfo
import com.example.touchgrass.core.analyzer.YouTubeShortsDetector
import com.example.touchgrass.core.data.SettingsRepository
import com.example.touchgrass.core.model.ScreenState
import com.example.touchgrass.core.rewards.RewardsManager
import com.example.touchgrass.core.notifications.NotifChannel
import com.example.touchgrass.core.notifications.Notifier
import com.example.touchgrass.di.ApplicationScope
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import timber.log.Timber
import java.time.LocalDate
import javax.inject.Inject
import javax.inject.Singleton

// The data object exposed to the Jetpack Compose UI
data class ShortsStats(
    val totalCount: Int = 0,
    val totalTimeMillis: Long = 0L
) {
    val averageTimeSeconds: Long
        get() = if (totalCount == 0) 0 else (totalTimeMillis / totalCount) / 1000
}

@Singleton
class ShortsTrackerManager @Inject constructor(
    private val detector: YouTubeShortsDetector,
    private val settings: SettingsRepository,
    private val rewards: RewardsManager,
    private val notifier: Notifier,
    @ApplicationScope private val scope: CoroutineScope
) {
    private val _stats = MutableStateFlow(ShortsStats())
    val stats: StateFlow<ShortsStats> = _stats.asStateFlow()

    /** Base daily limit set by the user. */
    val shortsLimit: StateFlow<Int> = settings.shortsLimit
        .stateIn(scope, SharingStarted.Eagerly, SettingsRepository.DEFAULT_LIMIT)

    /**
     * What actually gates blocking: base limit + shorts earned back by reading
     * − shorts docked for missed commitments (floored at 0).
     */
    val effectiveLimit: StateFlow<Int> =
        combine(
            shortsLimit,
            rewards.extraShortsToday,
            rewards.penaltyShortsToday
        ) { base, extra, penalty ->
            (base + extra - penalty).coerceAtLeast(0)
        }.stateIn(scope, SharingStarted.Eagerly, SettingsRepository.DEFAULT_LIMIT)

    private val _triggerBlockEvent = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
    val triggerBlockEvent = _triggerBlockEvent.asSharedFlow()

    val reminderThreshold: StateFlow<Int> = settings.shortsReminderThreshold
        .stateIn(scope, SharingStarted.Eagerly, 2)

    private val _banUntil = MutableStateFlow(0L)
    val banUntil: StateFlow<Long> = _banUntil.asStateFlow()
    private var kickedOutToday = false
    private var warnedThresholds = emptySet<Int>()
    private var awaitingYouTubeExit = false
    @Volatile private var restored = false
    private val restoration = CompletableDeferred<Unit>()
    private data class GuardSnapshot(val day: String, val kicked: Boolean, val warned: Set<Int>, val until: Long)
    private val guardWrites = Channel<GuardSnapshot>(Channel.UNLIMITED)

    /**
     * Detector test mode. When on, tracked shorts are tallied into [testCount] only —
     * the real count, watch time, daily limit and blocking are all left untouched, so
     * you can validate detection without polluting stats or triggering a lockout.
     */
    val testMode: StateFlow<Boolean> = settings.shortsTestMode
        .stateIn(scope, SharingStarted.Eagerly, false)

    private val _testCount = MutableStateFlow(0)
    val testCount: StateFlow<Int> = _testCount.asStateFlow()

    private var currentChannel: String? = null       // @handle of the short on screen now
    private var currentFingerprint: String? = null   // full identity of that short
    private var currentShortSince = 0L               // when it was established (load-flip window)
    private var watchStartAt = 0L        // when the current short began being watched (0 = paused)
    private var lastEventAt = 0L         // timestamp of the previous processed event
    private var lastBlockAt = 0L
    private var lastPersistAt = 0L
    private var todayKey: String = LocalDate.now().toString()

    init {
        scope.launch {
            for (state in guardWrites) {
                settings.saveShortsGuard(state.day, state.kicked, state.warned, state.until)
            }
        }
        // Restore today's stats so a process kill (or reboot) doesn't wipe progress.
        scope.launch(Dispatchers.Main.immediate) {
            val persisted = settings.loadToday()
            todayKey = persisted.dateKey
            val guard = settings.loadShortsGuard(todayKey)
            kickedOutToday = guard.kicked
            warnedThresholds = guard.warned
            _banUntil.value = guard.banUntil
            // Wait for DataStore's initial emissions before permitting decisions.
            val storedMode = settings.shortsTestMode.first()
            testMode.first { it == storedMode }
            val storedLimit = settings.shortsLimit.first()
            shortsLimit.first { it == storedLimit }
            val storedThreshold = settings.shortsReminderThreshold.first()
            reminderThreshold.first { it == storedThreshold }
            val extra = settings.extraShortsToday.first()
            val penalty = settings.penaltyShortsToday.first()
            rewards.extraShortsToday.first { it == extra }
            rewards.penaltyShortsToday.first { it == penalty }
            effectiveLimit.first { it == (storedLimit + extra - penalty).coerceAtLeast(0) }
            // Accessibility decisions wait until today's persisted count is restored.
            _stats.update {
                ShortsStats(
                    totalCount = it.totalCount + persisted.count,
                    totalTimeMillis = it.totalTimeMillis + persisted.timeMillis
                )
            }
            Timber.tag("ShortsTracker").i(
                "Restored today's stats: %d shorts, %d ms", persisted.count, persisted.timeMillis
            )
            restored = true
            restoration.complete(Unit)
        }
        scope.launch(Dispatchers.Main.immediate) {
            restoration.await()
            // Extras, penalties and limit edits can also move the remaining allowance.
            combine(stats, effectiveLimit, reminderThreshold, testMode) { _, _, _, _ -> Unit }
                .collect {
                    rolloverIfNewDay()
                    maybeWarn()
                }
        }
    }

    fun updateShortsLimit(newLimit: Int) {
        scope.launch { settings.setShortsLimit(newLimit) }
    }

    fun updateReminderThreshold(value: Int) {
        scope.launch { settings.setShortsReminderThreshold(value) }
    }

    /** Only a foreground window outside YouTube confirms the kick actually left it. */
    fun onForegroundPackage(packageName: String) {
        if (packageName !in ShortsRules.YOUTUBE_PACKAGES) awaitingYouTubeExit = false
    }

    fun isYouTubeBanned(now: Long = System.currentTimeMillis()): Boolean =
        restored && !testMode.value && now < _banUntil.value

    suspend fun awaitRestoration() = restoration.await()

    /** Toggle detector test mode; each session starts the tracked-count from zero. */
    fun setTestMode(enabled: Boolean) {
        _testCount.value = 0
        scope.launch { settings.setShortsTestMode(enabled) }
    }

    fun processAccessibilityEvent(rootNode: AccessibilityNodeInfo, packageName: String) {
        if (!restored) return
        val now = System.currentTimeMillis()
        rolloverIfNewDay()

        // A long gap since our last event means the app was backgrounded or the
        // screen was off. Bank the time up to the LAST event we actually saw (not
        // "now") and pause — so away-time is never billed as watch time.
        if (lastEventAt > 0L && now - lastEventAt > AWAY_GAP_MS) {
            bankWatch(lastEventAt)
        }

        when (val state = detector.detect(rootNode)) {
            is ScreenState.WatchingShort -> {
                val fp = state.uniqueId
                val channel = channelOf(fp)
                when {
                    // Channel unreadable this frame — can't judge identity. Keep timing, don't count.
                    !channel.startsWith("@") -> {
                        if (fp == currentFingerprint && watchStartAt == 0L) watchStartAt = now
                    }
                    // Different creator → unambiguously a new short. Count right away.
                    channel != currentChannel -> registerNewShort(fp, channel, now)
                    // Exact same short still on screen — resume timing if we had paused.
                    fp == currentFingerprint -> {
                        if (watchStartAt == 0L) watchStartAt = now
                    }
                    // Same channel, counts changed, and the current short has been up a while →
                    // it's the creator's NEXT short.
                    now - currentShortSince >= SETTLE_MS -> registerNewShort(fp, channel, now)
                    // Same channel, changed quickly → just this short's like/comment loading in.
                    else -> currentFingerprint = fp
                }

                if (!testMode.value && _stats.value.totalCount >= effectiveLimit.value) {
                    maybeTriggerBlock(now, packageName in ShortsRules.YOUTUBE_PACKAGES)
                }
                maybeWarn()
                persist()
            }
            is ScreenState.BrowsingFeed -> {
                // Pause timing but KEEP the identity, so returning to the same short
                // (after comments / pause / tab-switch) doesn't recount it.
                bankWatch(now)
            }

            is ScreenState.Unknown -> {
                // Transitioning, or identity unreadable this frame — ignore.
            }
        }

        lastEventAt = now
    }

    /** Extract the @handle so "Subscribe to @x" and "Go to channel @x" map to one identity. */
    private fun channelOf(fp: String): String {
        val channelDesc = fp.substringBefore('|')
        val at = channelDesc.indexOf('@')
        return if (at >= 0) channelDesc.substring(at).substringBefore(' ') else channelDesc
    }

    private fun registerNewShort(fp: String, channel: String, now: Long) {
        if (testMode.value) {
            // Test mode: tally separately; leave the real count / time / economy alone.
            currentFingerprint = fp
            currentChannel = channel
            currentShortSince = now
            _testCount.update { it + 1 }
            Timber.tag("ShortsTracker").d(">>> TEST SHORT: $fp | Tracked: ${_testCount.value}")
            return
        }
        bankWatch(now)                    // finalize the previous short's time
        currentFingerprint = fp
        currentChannel = channel
        currentShortSince = now
        watchStartAt = now                // start timing this one
        _stats.update { it.copy(totalCount = it.totalCount + 1) }
        Timber.tag("ShortsTracker").d(">>> NEW SHORT: $fp | Total: ${_stats.value.totalCount}")
        persist(force = true)
    }

    /**
     * Dwell-based timing: bill the wall-clock time a single short was actually on
     * screen (from [watchStartAt] up to [upTo]), then pause. Robust to how often
     * YouTube fires accessibility events, unlike the old per-event heartbeat.
     */
    private fun bankWatch(upTo: Long) {
        if (testMode.value) { watchStartAt = 0L; return }   // never bill real time in test mode
        if (watchStartAt <= 0L) return
        val dwell = (upTo - watchStartAt).coerceAtMost(MAX_SHORT_MS)
        if (dwell > 0L) {
            _stats.update { it.copy(totalTimeMillis = it.totalTimeMillis + dwell) }
            persist(force = true)
        }
        watchStartAt = 0L
    }

    private fun maybeTriggerBlock(now: Long, isYouTube: Boolean) {
        if (isYouTube) {
            when (ShortsRules.banDecision(true, kickedOutToday, now, _banUntil.value,
                testMode.value, awaitingYouTubeExit)) {
                ShortsRules.BanDecision.NONE -> {
                    // A failed activity launch/Home must still be retried, without escalation.
                    if (awaitingYouTubeExit && now - lastBlockAt >= BLOCK_COOLDOWN_MS) {
                        lastBlockAt = now
                        _triggerBlockEvent.tryEmit(Unit)
                    }
                    return
                }
                ShortsRules.BanDecision.START_BAN -> {
                    _banUntil.value = now + ShortsRules.BAN_DURATION_MS
                    saveGuard()
                    notifier.post(NotifChannel.REMINDERS, Notifier.Ids.YOUTUBE_BAN,
                        "YouTube locked for 30 minutes", "You opened Shorts again after reaching today's limit.")
                }
                ShortsRules.BanDecision.KICK -> {
                    kickedOutToday = true
                    awaitingYouTubeExit = true
                    saveGuard()
                }
                ShortsRules.BanDecision.BLOCK_BAN -> Unit
            }
            bankWatch(now)
            lastBlockAt = now
            _triggerBlockEvent.tryEmit(Unit)
            return
        }
        if (now - lastBlockAt >= BLOCK_COOLDOWN_MS) {
            lastBlockAt = now
            _triggerBlockEvent.tryEmit(Unit)
        }
    }

    private fun maybeWarn() {
        val threshold = reminderThreshold.value
        val count = _stats.value.totalCount
        val limit = effectiveLimit.value
        if (count == 0) return
        if (!ShortsRules.shouldWarn(limit - count, threshold, threshold in warnedThresholds, testMode.value)) return
        warnedThresholds = warnedThresholds + threshold
        saveGuard()
        notifier.post(NotifChannel.REMINDERS, Notifier.Ids.SHORTS_LEFT,
            "$threshold Shorts left today", "$count/$limit watched")
    }

    private fun saveGuard() {
        guardWrites.trySend(GuardSnapshot(todayKey, kickedOutToday, warnedThresholds, _banUntil.value))
    }

    private fun rolloverIfNewDay() {
        val today = LocalDate.now().toString()
        if (today != todayKey) {
            todayKey = today
            kickedOutToday = false
            warnedThresholds = emptySet()
            awaitingYouTubeExit = false
            lastBlockAt = 0L
            saveGuard()
            currentFingerprint = null
            currentChannel = null
            currentShortSince = 0L
            watchStartAt = 0L
            _stats.value = ShortsStats()
            persist(force = true)
            Timber.tag("ShortsTracker").i("New day (%s) — stats reset", today)
        }
    }

    /** Writes are throttled so scroll-spam doesn't hammer DataStore every 500ms. */
    private fun persist(force: Boolean = false) {
        val now = System.currentTimeMillis()
        if (!force && now - lastPersistAt < PERSIST_INTERVAL_MS) return
        lastPersistAt = now
        val snapshot = _stats.value
        scope.launch { settings.saveToday(snapshot.totalCount, snapshot.totalTimeMillis) }
    }

    companion object {
        private const val SETTLE_MS = 500L   // same-channel change sooner than this = counts loading in
        private const val MAX_SHORT_MS = 300_000L   // cap one short's billed dwell (5 min)
        private const val AWAY_GAP_MS = 15_000L     // gap between events ⇒ app was backgrounded
        private const val BLOCK_COOLDOWN_MS = 5_000L
        private const val PERSIST_INTERVAL_MS = 5_000L
    }
}
