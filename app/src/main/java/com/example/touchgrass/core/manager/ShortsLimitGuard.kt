package com.example.touchgrass.core.manager

import com.example.touchgrass.core.data.SettingsRepository
import com.example.touchgrass.core.manager.ShortsRules.LadderEvent
import com.example.touchgrass.core.manager.ShortsRules.LadderOutcome
import com.example.touchgrass.core.notifications.NotifChannel
import com.example.touchgrass.core.notifications.Notifier
import com.example.touchgrass.core.rewards.RewardsManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import timber.log.Timber

/**
 * The over-limit YouTube Shorts ladder (see [ShortsRules.ladderDecision]) plus the
 * per-day guard state it persists. All calls happen on the main thread.
 *
 * A "visit" starts when Shorts lands over the limit (offer shown, playback held paused)
 * and ends when the user leaves Shorts (YouTube feed/Home, launcher, another app).
 * While the visit is on and the Shorts player is in front, playback is held paused;
 * resuming it or swiping to a new Short once armed ([ShortsRules.intentArmed]) is intent.
 */
/** A message for the user: toast while YouTube is in front, else a notification if [notifyIfAway]. */
data class ShortsNotice(val title: String, val text: String, val notifyIfAway: Boolean)

class ShortsLimitGuard(
    private val settings: SettingsRepository,
    private val rewards: RewardsManager,
    private val notifier: Notifier,
    private val scope: CoroutineScope,
    private val effectiveLimit: StateFlow<Int>,
    private val watchedCount: () -> Int,
    private val testMode: () -> Boolean,
    private val onBlock: (now: Long) -> Unit
) {
    private val _banUntil = MutableStateFlow(0L)
    val banUntil: StateFlow<Long> = _banUntil.asStateFlow()

    private val _impulseUsedToday = MutableStateFlow(false)
    val impulseUsedToday: StateFlow<Boolean> = _impulseUsedToday.asStateFlow()

    /** True while YouTube Shorts must stay paused (we hold audio focus). */
    private val _playbackHold = MutableStateFlow(false)
    val playbackHold: StateFlow<Boolean> = _playbackHold.asStateFlow()

    private val _notices = MutableSharedFlow<ShortsNotice>(extraBufferCapacity = 4)
    val notices: SharedFlow<ShortsNotice> = _notices.asSharedFlow()

    private val _youTubeHomeRequests = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
    val youTubeHomeRequests: SharedFlow<Unit> = _youTubeHomeRequests.asSharedFlow()

    private var day = ""
    private var warned = emptySet<Int>()
    private var visitActive = false     // landing offer made; ends when the user leaves Shorts
    private var awaitingExit = false    // offer emitted, blocker not up yet (YouTube not left)
    private var shortsFront = false     // the Shorts player is the screen in front
    private var impulseInFlight = false
    private var holdSince = 0L
    private var lastOfferAt = 0L
    private var homeNavUntil = 0L
    private var lastTouchAt = 0L
    private var offersSuppressedUntil = 0L   // just paid an impulse; the limit is catching up
    private var lastPausedNoticeAt = 0L

    private data class Snapshot(val day: String, val impulse: Boolean, val warned: Set<Int>, val until: Long)
    private val writes = Channel<Snapshot>(Channel.UNLIMITED)

    init {
        scope.launch {
            for (s in writes) settings.saveShortsGuard(s.day, s.impulse, s.warned, s.until)
        }
    }

    fun restore(today: String, state: SettingsRepository.ShortsGuardState) {
        day = today
        warned = state.warned
        _impulseUsedToday.value = state.impulseUsed
        _banUntil.value = state.banUntil
    }

    /** New day: the ladder restarts; an ongoing ban keeps running. */
    fun rollover(today: String) {
        day = today
        warned = emptySet()
        _impulseUsedToday.value = false
        endVisit()
        save()
        refresh(System.currentTimeMillis())
    }

    fun isWarned(threshold: Int) = threshold in warned

    fun markWarned(threshold: Int) {
        warned = warned + threshold
        save()
    }

    /** [overlay] = the blocker / system UI on top of YouTube, which don't end a visit. */
    fun onForegroundPackage(packageName: String, overlay: Boolean) {
        if (packageName in ShortsRules.YOUTUBE_PACKAGES) return
        awaitingExit = false
        shortsFront = false
        if (!overlay) visitActive = false
        refresh(System.currentTimeMillis())
    }

    /** Called for each processed YouTube frame that is either a Short or a feed screen. */
    fun onYouTubeFrame(watchingShort: Boolean, newShort: Boolean, now: Long) {
        shortsFront = watchingShort
        if (!watchingShort) endVisit()
        if (watchingShort && !testMode() && !impulseInFlight && overLimit()) handleOverLimit(newShort, now)
        refresh(now)
    }

    /** A tap / scroll inside YouTube: needed before any resume counts as intent. */
    fun onUserTouch(now: Long) {
        lastTouchAt = now
    }

    /** Screen off / locked: nothing on screen is the user choosing to watch. */
    fun onScreenOff() {
        shortsFront = false
        refresh()
    }

    /**
     * Our held focus was taken for good, confirmed shortly after. [shortsInFront] = the
     * over-limit Short is still the screen in front; [byUser] = unlocked, interactive,
     * normal audio mode. Returns true when the pause should be re-taken (not the user).
     */
    fun onPlaybackResumed(shortsInFront: Boolean, byUser: Boolean): Boolean {
        if (!_playbackHold.value) return false
        val now = System.currentTimeMillis()
        if (!shortsInFront) {
            _playbackHold.value = false   // re-armed by the next Shorts frame
            return false
        }
        if (!byUser || !intentAllowed(now)) {
            holdSince = now               // pause again; the arm window restarts
            return true
        }
        Timber.tag("ShortsGuard").i("Playback resumed past the limit = intent")
        apply(decide(LadderEvent.INTENT, now), now)
        refresh(now)
        return false
    }

    /** Blocker's "Go to YouTube Home": intent is ignored while we navigate there. */
    fun requestYouTubeHome() {
        homeNavUntil = System.currentTimeMillis() + HOME_NAV_MAX_MS
        _youTubeHomeRequests.tryEmit(Unit)
    }

    /** Navigation finished (or gave up): intent arming starts over from now. */
    fun finishYouTubeHome() {
        homeNavUntil = 0L
        if (_playbackHold.value) holdSince = System.currentTimeMillis()
    }

    /** Limit, extras or test mode changed: re-evaluate whether playback stays held. */
    fun refresh(now: Long = System.currentTimeMillis()) {
        if (!overLimit()) endVisit()
        val want = !testMode() && visitActive && shortsFront && !impulseInFlight && now >= _banUntil.value
        val arming = want && !_playbackHold.value
        if (arming) holdSince = now
        _playbackHold.value = want
        // Back on a paused Short without the blocker in front: say why it's paused.
        if (arming && !awaitingExit && now - lastPausedNoticeAt >= PAUSED_NOTICE_GAP_MS) {
            lastPausedNoticeAt = now
            _notices.tryEmit(ShortsNotice("Shorts paused", pausedText(), notifyIfAway = false))
        }
    }

    private fun pausedText() = if (impulseAvailable())
        "Paused — limit reached. Playing uses ${RewardsManager.IMPULSE_UNLOCK_COST} pts (once today), " +
            "then YouTube locks for 30 min."
    else "Paused — limit reached. Playing locks YouTube for 30 min."

    private fun impulseAvailable() =
        !_impulseUsedToday.value && rewards.pointsBalance.value >= RewardsManager.IMPULSE_UNLOCK_COST

    private fun handleOverLimit(newShort: Boolean, now: Long) {
        if (now < offersSuppressedUntil) return
        if (awaitingExit) {
            // The blocker never came up (launch blocked?) — offer again, never escalate.
            if (now - lastOfferAt >= OFFER_RETRY_MS) offer(now)
            return
        }
        val event = when {
            !visitActive -> LadderEvent.LANDING
            newShort && intentAllowed(now) -> LadderEvent.INTENT
            else -> return
        }
        if (event == LadderEvent.INTENT) Timber.tag("ShortsGuard").i("Swiped past the limit = intent")
        apply(decide(event, now), now)
    }

    private fun intentAllowed(now: Long) =
        !awaitingExit && now >= homeNavUntil && ShortsRules.intentArmed(now, holdSince, lastTouchAt)

    private fun decide(event: LadderEvent, now: Long) = ShortsRules.ladderDecision(
        overLimit = overLimit(),
        impulseUsedToday = _impulseUsedToday.value,
        canAffordImpulse = rewards.pointsBalance.value >= RewardsManager.IMPULSE_UNLOCK_COST,
        banUntil = _banUntil.value,
        now = now,
        event = event,
        testMode = testMode()
    )

    private fun apply(outcome: LadderOutcome, now: Long) {
        when (outcome) {
            LadderOutcome.NONE -> Unit
            LadderOutcome.OFFER -> offer(now)
            LadderOutcome.IMPULSE_UNLOCK -> startImpulse()
            LadderOutcome.START_BAN -> startBan(now)
            LadderOutcome.BLOCK_BAN -> onBlock(now)
        }
    }

    private fun offer(now: Long) {
        visitActive = true
        awaitingExit = true
        lastOfferAt = now
        onBlock(now)
    }

    /** impulseInFlight blocks a second charge; "used today" is saved only once paid. */
    private fun startImpulse() {
        impulseInFlight = true
        val limitBefore = effectiveLimit.value
        scope.launch(Dispatchers.Main.immediate) {
            val paid = rewards.redeemImpulseUnlock()
            if (paid) {
                _impulseUsedToday.value = true
                save()
                offersSuppressedUntil = System.currentTimeMillis() + POST_IMPULSE_QUIET_MS
                withTimeoutOrNull(LIMIT_UPDATE_TIMEOUT_MS) { effectiveLimit.first { it > limitBefore } }
            }
            impulseInFlight = false
            val now = System.currentTimeMillis()
            if (paid) {
                endVisit()
                _notices.tryEmit(ShortsNotice("Impulse unlock used", IMPULSE_TEXT, notifyIfAway = true))
            } else {
                startBan(now, NO_POINTS_BAN_TEXT)
            }
            refresh(now)
        }
    }

    private fun startBan(now: Long, reason: String = "You kept watching Shorts past today's limit.") {
        _banUntil.value = now + ShortsRules.BAN_DURATION_MS
        endVisit()
        save()
        notifier.post(NotifChannel.REMINDERS, Notifier.Ids.YOUTUBE_BAN, "YouTube locked for 30 minutes", reason)
        onBlock(now)
    }

    private fun endVisit() {
        visitActive = false
        awaitingExit = false
    }

    private fun overLimit() = watchedCount() >= effectiveLimit.value

    private fun save() {
        writes.trySend(Snapshot(day, _impulseUsedToday.value, warned, _banUntil.value))
    }

    private companion object {
        const val OFFER_RETRY_MS = 5_000L
        const val HOME_NAV_MAX_MS = 10_000L          // safety cap if the service never finishes
        const val LIMIT_UPDATE_TIMEOUT_MS = 3_000L
        const val POST_IMPULSE_QUIET_MS = 5_000L
        const val PAUSED_NOTICE_GAP_MS = 10_000L
        val IMPULSE_TEXT = "You kept watching past your limit — ${RewardsManager.IMPULSE_UNLOCK_COST} pts used " +
            "for ${RewardsManager.SHORTS_UNLOCK_AMOUNT} more Shorts. Next time, YouTube locks for 30 min."
        const val NO_POINTS_BAN_TEXT = "Not enough points for the one-time unlock — YouTube locked for 30 min."
    }
}
