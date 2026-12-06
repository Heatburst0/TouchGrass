package com.example.touchgrass.core.service

import android.accessibilityservice.AccessibilityService
import android.app.KeyguardManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.PowerManager
import android.view.accessibility.AccessibilityEvent
import android.widget.Toast
import androidx.core.content.ContextCompat
import com.example.touchgrass.core.manager.ShortsNotice
import com.example.touchgrass.core.manager.ShortsRules
import com.example.touchgrass.core.manager.ShortsTrackerManager
import com.example.touchgrass.core.notifications.NotifChannel
import com.example.touchgrass.core.notifications.Notifier
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import timber.log.Timber

/**
 * The Android side of the over-limit Shorts ladder: holds playback paused while the
 * tracker asks, confirms a resume really was the user, records touches in YouTube,
 * shows notices and drives "Go to YouTube Home". Lives as long as the service.
 */
class ShortsGuardEffects(
    private val service: AccessibilityService,
    private val tracker: ShortsTrackerManager,
    private val stopper: PlaybackStopper,
    private val notifier: Notifier,
    private val scope: CoroutineScope
) {
    private val power = service.getSystemService(PowerManager::class.java)
    private val keyguard = service.getSystemService(KeyguardManager::class.java)
    private var receiverRegistered = false

    private val screenOffReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action == Intent.ACTION_SCREEN_OFF) tracker.onScreenOff()
        }
    }

    fun start() {
        ContextCompat.registerReceiver(service, screenOffReceiver,
            IntentFilter(Intent.ACTION_SCREEN_OFF), ContextCompat.RECEIVER_NOT_EXPORTED)
        receiverRegistered = true
        scope.launch(Dispatchers.Main.immediate) {
            tracker.playbackHold.collect { hold -> if (hold) holdPaused() else stopper.releaseHold() }
        }
        scope.launch(Dispatchers.Main.immediate) { tracker.notices.collect { show(it) } }
        scope.launch(Dispatchers.Main.immediate) { tracker.youTubeHomeRequests.collect { goToYouTubeHome() } }
    }

    fun stop() {
        stopper.releaseHold()
        if (receiverRegistered) {
            service.unregisterReceiver(screenOffReceiver)
            receiverRegistered = false
        }
    }

    /** Taps and scrolls in YouTube arm intent; autoplay produces neither. */
    fun onEvent(event: AccessibilityEvent) {
        if (event.eventType !in TOUCH_EVENTS || !youTubeInFront()) return
        if (event.eventType == AccessibilityEvent.TYPE_TOUCH_INTERACTION_START ||
            event.packageName?.toString() in ShortsRules.YOUTUBE_PACKAGES) {
            tracker.onUserTouch()
        }
    }

    private fun holdPaused() {
        stopper.holdPaused { byMedia -> scope.launch(Dispatchers.Main.immediate) { confirmResume(byMedia) } }
    }

    /** Only a resume the user made, on an unlocked screen, with the Short still up, is intent. */
    private suspend fun confirmResume(byMedia: Boolean) {
        delay(CONFIRM_DELAY_MS)
        val root = service.rootInActiveWindow
        val shortsInFront = root != null && youTubeInFront() && tracker.isShortInFront(root)
        val byUser = byMedia && power.isInteractive && !keyguard.isKeyguardLocked
        Timber.tag("ShortsTracker").d("Focus taken: shorts=%b user=%b", shortsInFront, byUser)
        if (tracker.onPlaybackResumed(shortsInFront, byUser)) holdPaused()
    }

    private fun show(notice: ShortsNotice) {
        if (youTubeInFront()) {
            Toast.makeText(service, notice.text, Toast.LENGTH_LONG).show()
        } else if (notice.notifyIfAway) {
            notifier.post(NotifChannel.REMINDERS, Notifier.Ids.SHORTS_IMPULSE, notice.title, notice.text)
        }
    }

    private suspend fun goToYouTubeHome() {
        val result = YouTubeHomeTab.navigate(service) { tracker.isShortInFront(it) }
        Timber.tag("ShortsTracker").i("Go to YouTube Home: %s", result)
        tracker.finishYouTubeHome()
        if (result == YouTubeHomeTab.Result.LAUNCHER) {
            Toast.makeText(service, "Couldn't open YouTube Home — reopen YouTube and tap Home.",
                Toast.LENGTH_LONG).show()
        }
    }

    private fun youTubeInFront() =
        service.rootInActiveWindow?.packageName?.toString() in ShortsRules.YOUTUBE_PACKAGES

    private companion object {
        const val CONFIRM_DELAY_MS = 400L
        val TOUCH_EVENTS = setOf(
            AccessibilityEvent.TYPE_VIEW_CLICKED,
            AccessibilityEvent.TYPE_TOUCH_INTERACTION_START,
            AccessibilityEvent.TYPE_VIEW_SCROLLED
        )
    }
}
