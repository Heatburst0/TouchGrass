package com.example.touchgrass.core.service

import com.example.touchgrass.features.focus.RemoteSessionJoiner
import android.accessibilityservice.AccessibilityService
import android.content.Intent
import android.view.accessibility.AccessibilityEvent
import android.widget.Toast
import com.example.touchgrass.core.analyzer.NodeTreeAnalyzer
import com.example.touchgrass.features.focus.FocusSessionManager
import com.example.touchgrass.core.manager.ShortsTrackerManager
import com.example.touchgrass.core.manager.ShortsRules
import com.example.touchgrass.core.notifications.Notifier
import com.example.touchgrass.core.notifications.ServiceReminderWorker
import com.example.touchgrass.core.screentime.ScreenTimeNudger
import com.example.touchgrass.features.github.GitHubGoalManager
import com.example.touchgrass.presentation.blockerView.BlockerActivity
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import timber.log.Timber
import javax.inject.Inject
import kotlin.jvm.java

// core/service/InspectorService.kt
@AndroidEntryPoint
class InspectorService : AccessibilityService() {

    @Inject
    lateinit var nodeAnalyzer: NodeTreeAnalyzer

    // We use a dedicated scope to avoid blocking the main thread during analysis
    private val serviceScope = CoroutineScope(Dispatchers.Default + SupervisorJob())

    @Inject
    lateinit var trackerManager: ShortsTrackerManager

    @Inject
    lateinit var playbackStopper: PlaybackStopper

    @Inject
    lateinit var screenTimeNudger: ScreenTimeNudger

    @Inject
    lateinit var gitHubGoalManager: GitHubGoalManager

    @Inject
    lateinit var notifier: Notifier

    @Inject
    lateinit var focusSessionManager: FocusSessionManager

    @Inject
    lateinit var offTracker: AccessibilityOffTracker

    @Inject
    lateinit var remoteSessionJoiner: RemoteSessionJoiner

    private lateinit var shortsEffects: ShortsGuardEffects
    private var lastAnalysisTime = 0L
    private var lastGoalLockAt = 0L
    private var lastFocusBlockAt = 0L
    private var lastBanToastAt = 0L

    companion object {
        private const val ANALYSIS_COOLDOWN_MS = 500L
        private const val GOAL_LOCK_COOLDOWN_MS = 3_000L
        private const val FOCUS_BLOCK_COOLDOWN_MS = 2_000L
        private const val SYSTEM_UI_PACKAGE = "com.android.systemui"
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        Timber.tag("ShortsTracker").i("Service Connected & Ready")

        // Tracking is back on — end the "tracking off" reminder loop and settle any
        // points owed for the time it was switched off.
        ServiceReminderWorker.stop(this)
        notifier.cancel(Notifier.Ids.ACCESSIBILITY_OFF)
        offTracker.onServiceUp()

        serviceScope.launch(Dispatchers.Main.immediate) {
            trackerManager.triggerBlockEvent.collect {
                if (trackerManager.testMode.value) return@collect
                if (trackerManager.isYouTubeBanned()) enforceYouTubeBan()
                else triggerHardBlock()
            }
        }
        if (::shortsEffects.isInitialized) shortsEffects.stop()
        shortsEffects = ShortsGuardEffects(this, trackerManager, playbackStopper, notifier, serviceScope)
            .also { it.start() }
        serviceScope.launch(Dispatchers.Main.immediate) {
            trackerManager.awaitRestoration()
            if (rootInActiveWindow?.packageName?.toString() in ShortsRules.YOUTUBE_PACKAGES &&
                trackerManager.isYouTubeBanned()) {
                enforceYouTubeBan()
            }
        }

    }

    private fun triggerHardBlock() {
        playbackStopper.stopPlayback()
        // Prepare the intent to launch the BlockerActivity
        val intent = Intent(this, BlockerActivity::class.java).apply {
            // Required flags when starting an Activity from outside an Activity context
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            addFlags(Intent.FLAG_ACTIVITY_CLEAR_TASK)
            putExtra(BlockerActivity.EXTRA_FROM_YOUTUBE,
                rootInActiveWindow?.packageName?.toString() in ShortsRules.YOUTUBE_PACKAGES)
        }

        try {
            startActivity(intent)
        } catch (e: Exception) {
            // Fallback: If permission fails, we just force the Home button
            performGlobalAction(GLOBAL_ACTION_HOME)
        }
    }

    private fun enforceYouTubeBan() {
        playbackStopper.stopPlayback()
        performGlobalAction(GLOBAL_ACTION_HOME)
        val now = System.currentTimeMillis()
        if (now - lastBanToastAt >= 2_000L) {
            lastBanToastAt = now
            val remaining = ShortsRules.banRemaining(now, trackerManager.banUntil.value)
            Toast.makeText(this, "YouTube locked for $remaining", Toast.LENGTH_SHORT).show()
        }
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null) return
        if (::shortsEffects.isInitialized) shortsEffects.onEvent(event)

        val eventPackage = event.packageName?.toString() ?: return
        if (event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED &&
            rootInActiveWindow?.packageName?.toString() == eventPackage) {
            // Only the blocker counts as ours on top of YouTube; the rest of the app ends a visit.
            val blocker = eventPackage == packageName &&
                event.className?.toString() == BlockerActivity::class.java.name
            trackerManager.onForegroundPackage(eventPackage,
                overlay = blocker || eventPackage == SYSTEM_UI_PACKAGE)
        }
        // Ban enforcement precedes event filtering, detector throttling and other gates.
        if (eventPackage in ShortsRules.YOUTUBE_PACKAGES && trackerManager.isYouTubeBanned() &&
            (event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED ||
                rootInActiveWindow?.packageName?.toString() in ShortsRules.YOUTUBE_PACKAGES)) {
            enforceYouTubeBan()
            return
        }

        // 1. FILTER
        if (event.eventType != AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED &&
            event.eventType != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED &&
            event.eventType != AccessibilityEvent.TYPE_VIEW_SCROLLED) {
            return
        }

        // 2. PACKAGE CHECK
        val packageName = event.packageName?.toString() ?: return

        // Opening an app is when a laptop-started session matters: make sure we've joined it.
        if (event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
            remoteSessionJoiner.onAppOpened(packageName)
        }

        // Focus session: bounce blocked apps during a focus block (any package).
        if (focusSessionManager.shouldBlock(packageName)) {
            focusSessionManager.registerViolation()
            val now = System.currentTimeMillis()
            if (now - lastFocusBlockAt >= FOCUS_BLOCK_COOLDOWN_MS) {
                lastFocusBlockAt = now
                Toast.makeText(this, "Focus mode — stay on task.", Toast.LENGTH_SHORT).show()
                performGlobalAction(GLOBAL_ACTION_HOME)
            }
            return
        }

        if (packageName !in ScreenTimeNudger.WATCHED_PACKAGES) {
            return
        }

        // Piggyback the screen-time nudge check on the event stream (self-throttled)
        screenTimeNudger.maybeNudge()

        // Force-read mode: while a reading gate is owed, watched apps stay blocked
        screenTimeNudger.enforceGate()

        // Goal lock: no entertainment until today's commit is done. Applies to
        // every watched app (YouTube, Instagram, Netflix).
        if (gitHubGoalManager.entertainmentLocked.value) {
            val now = System.currentTimeMillis()
            if (now - lastGoalLockAt >= GOAL_LOCK_COOLDOWN_MS) {
                lastGoalLockAt = now
                Toast.makeText(
                    this,
                    "Locked — finish today's goals to unlock entertainment.",
                    Toast.LENGTH_SHORT
                ).show()
                performGlobalAction(GLOBAL_ACTION_HOME)
            }
            return
        }

        // Netflix is watch-time-only; no Shorts UI to analyze there
        if (packageName == "com.netflix.mediaclient") {
            return
        }

        // 3. THROTTLE
        val currentTime = System.currentTimeMillis()
        if (currentTime - lastAnalysisTime < ANALYSIS_COOLDOWN_MS) {
            return
        }
        lastAnalysisTime = currentTime

        // 4. CAPTURE
        val rootNode = rootInActiveWindow
        if (rootNode == null) {
            Timber.tag("ShortsTracker").w("rootNode was NULL")
            return
        }

        // 5. EXECUTE (DIRECTLY - NO COROUTINE)
        // We run this directly to ensure 'rootNode' is valid while we read it.
        try {
            // Ignore stale events whose active window already belongs to the blocker/Home.
            if (rootNode.packageName?.toString() == packageName) {
                trackerManager.processAccessibilityEvent(rootNode, packageName)
            }
        } catch (e: Exception) {
            Timber.tag("ShortsTracker").e(e, "Error processing event")
        } finally {
            // It is good practice to recycle if you aren't using a coroutine
            // rootNode.recycle()
        }
    }

    override fun onInterrupt() {
        Timber.w("Inspector Service Interrupted")
    }

    override fun onUnbind(intent: Intent?): Boolean {
        // Service switched off (or unbound) — start the recurring reminder as soon
        // as it goes off, independent of opening the app.
        offTracker.onServiceDown()
        ServiceReminderWorker.start(this)
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        super.onDestroy()
        if (::shortsEffects.isInitialized) shortsEffects.stop()
        serviceScope.cancel()
        // Backstop in case onUnbind didn't fire. If the system rebinds, onServiceConnected
        // cancels this again (self-correcting), so a transient restart won't spam.
        offTracker.onServiceDown()
        ServiceReminderWorker.start(this)
        Timber.tag("ShortsTracker").i("Service Destroyed")
    }
}
