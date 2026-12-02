package com.example.touchgrass.features.focus

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import com.example.touchgrass.MainActivity
import com.example.touchgrass.R
import com.example.touchgrass.core.notifications.NotifChannel
import com.example.touchgrass.core.notifications.Notifier
import com.example.touchgrass.di.ApplicationScope
import com.example.touchgrass.presentation.navigation.Routes
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import timber.log.Timber
import javax.inject.Inject
import javax.inject.Singleton

private typealias CountdownKey = Pair<String, String>

/**
 * Mirrors a pending laptop auto-focus countdown as a phone notification with a live
 * chronometer and a Skip action, so it can be skipped without opening the app.
 */
@Singleton
class LaptopCountdownNotifier @Inject constructor(
    @ApplicationContext private val context: Context,
    private val autoFocus: AutoFocusRepository,
    private val notifier: Notifier,
    @ApplicationScope private val scope: CoroutineScope
) {
    private val skipping = MutableStateFlow<Set<CountdownKey>>(emptySet())
    private val failed = MutableStateFlow<Set<CountdownKey>>(emptySet())
    /** Skips sent from the notification, with the laptop name for the result message. */
    private val notificationSkips = MutableStateFlow<Map<CountdownKey, String>>(emptyMap())
    private val _focusScreenVisible = MutableStateFlow(false)

    /** True while the Focus tab is resumed: its own card shows the countdown, so no notification. */
    val focusScreenVisible: StateFlow<Boolean> = _focusScreenVisible.asStateFlow()

    @Volatile private var posted: CountdownNotice? = null
    /** Countdowns that already made a sound; re-posts after a cancel stay silent. */
    @Volatile private var alerted: Set<CountdownKey> = emptySet()

    init {
        scope.launch {
            combine(autoFocus.countdowns, autoFocus.laptopSession, _focusScreenVisible, skipping, failed) { rows, session, visible, s, f ->
                NoticeInputs(rows, session != null, visible, s, f)
            }.collectLatest { render(it) }
        }
        scope.launch { autoFocus.skipConfirmed.collect { onSkipSettled(it) } }
    }

    fun setFocusScreenVisible(visible: Boolean) {
        _focusScreenVisible.value = visible
    }

    /** A skip started in the app: a visible notification flips to "Skipping…" at once. */
    fun markSkipping(row: LaptopCountdown) {
        val key = row.deviceId to row.shownAt
        val live = liveKeys()
        failed.update { (it intersect live) - key }
        skipping.update { (it intersect live) + key }
    }

    /** The app's skip failed; the app shows its own error. */
    fun clearSkipping(row: LaptopCountdown) {
        skipping.update { it - (row.deviceId to row.shownAt) }
    }

    private fun liveKeys(): Set<CountdownKey> = autoFocus.countdowns.value.map { it.deviceId to it.shownAt }.toSet()

    private fun onSkipSettled(outcome: SkipOutcome) {
        skipping.update { it - outcome.keys }
        // Only speak up for skips sent from the notification; the screen reports its own.
        val mine = notificationSkips.value.filterKeys { it in outcome.keys }
        if (mine.isEmpty()) return
        notificationSkips.update { it - outcome.keys }
        if (outcome.tooLate) {
            postResult("Couldn't skip", outcome.message, timeoutMs = null)
        } else {
            postResult("Skipped on ${mine.values.first()}", "Auto-focus paused until you take a 15-min break", RESULT_TIMEOUT_MS)
        }
    }

    /** Re-evaluates when the shown notice changes by itself, even if no refresh arrives. */
    private suspend fun render(inputs: NoticeInputs) {
        while (true) {
            val now = System.currentTimeMillis()
            val next = CountdownNoticeDecision.decide(inputs, now)
            if (CountdownNoticeDecision.needsRepost(posted, next)) show(next)
            if (next == null) return
            delay((CountdownNoticeDecision.nextChangeAtMs(next, now) - now).coerceAtLeast(0) + 1)
        }
    }

    /** From the notification's Skip action. [done] always runs (finishes the broadcast). */
    fun skipFromNotification(deviceId: String, shownAt: String, done: () -> Unit) {
        val key = deviceId to shownAt
        scope.launch {
            try {
                val row = autoFocus.countdowns.value.firstOrNull { it.deviceId == deviceId && it.shownAt == shownAt }
                if (row == null) {
                    autoFocus.requestRefresh() // already gone or replaced: the refresh settles the notice
                    return@launch
                }
                val live = liveKeys()
                failed.update { (it intersect live) - key }
                skipping.update { (it intersect live) + key }
                notificationSkips.update { (it.filterKeys { k -> k in live }) + (key to (row.deviceName ?: "your laptop")) }
                withTimeout(SKIP_TIMEOUT_MS) { autoFocus.skip(row) }
            } catch (e: Exception) {
                if (e is CancellationException && e !is TimeoutCancellationException) throw e
                Timber.tag("AutoFocus").w(e, "skip from notification failed")
                skipping.update { it - key }
                notificationSkips.update { it - key }
                failed.update { it + key }
            } finally {
                done()
            }
        }
    }

    private fun show(notice: CountdownNotice?) {
        if (notice == null) {
            notifier.cancel(Notifier.Ids.LAPTOP_COUNTDOWN)
            posted = null
            return
        }
        if (!notifier.hasPermission()) return
        val live = liveKeys()
        val silent = notice.key in alerted
        alerted = (alerted intersect live) + notice.key
        NotificationManagerCompat.from(context).notify(Notifier.Ids.LAPTOP_COUNTDOWN, build(notice, silent))
        posted = notice
    }

    private fun build(notice: CountdownNotice, silent: Boolean): android.app.Notification {
        val row = notice.row
        val lines = CountdownNoticeDecision.body(notice)
        val timeout = if (notice.mode == NoticeMode.STARTING) STARTING_VISIBLE_MS
        // Backstop if the process dies before it can cancel a finished countdown.
        else (CountdownNoticeDecision.staleAtMs(notice) - System.currentTimeMillis()).coerceAtLeast(1)
        val builder = NotificationCompat.Builder(context, NotifChannel.AUTOFOCUS.id)
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentTitle("Auto-focus starting on ${row.deviceName ?: "your laptop"}")
            .setContentText(lines.firstOrNull().orEmpty())
            .setStyle(NotificationCompat.BigTextStyle().bigText(lines.joinToString("\n")))
            .setPriority(NotificationCompat.PRIORITY_DEFAULT)
            .setCategory(NotificationCompat.CATEGORY_REMINDER)
            .setOnlyAlertOnce(true)
            .setSilent(silent)
            .setAutoCancel(false)
            .setContentIntent(focusIntent(Notifier.Ids.LAPTOP_COUNTDOWN))
            .setTimeoutAfter(timeout)
        if (CountdownNoticeDecision.showsChronometer(notice.mode)) {
            builder.setShowWhen(true)
                .setWhen(row.endsAtMs)
                .setUsesChronometer(true)
                .setChronometerCountDown(true)
        } else {
            builder.setShowWhen(false)
        }
        if (CountdownNoticeDecision.offersSkip(notice.mode)) {
            builder.addAction(
                NotificationCompat.Action.Builder(0, "Skip this time", skipIntent(row))
                    // API 31+: unlock first, so a locked phone in someone else's hand can't skip.
                    .setAuthenticationRequired(true)
                    .build()
            )
        }
        return builder.build()
    }

    private fun postResult(title: String, body: String, timeoutMs: Long?) {
        if (!notifier.hasPermission()) return
        val builder = NotificationCompat.Builder(context, NotifChannel.AUTOFOCUS.id)
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentTitle(title)
            .setContentText(body)
            .setStyle(NotificationCompat.BigTextStyle().bigText(body))
            .setPriority(NotificationCompat.PRIORITY_DEFAULT)
            .setAutoCancel(true)
            .setContentIntent(focusIntent(Notifier.Ids.LAPTOP_COUNTDOWN_RESULT))
        timeoutMs?.let(builder::setTimeoutAfter)
        NotificationManagerCompat.from(context).notify(Notifier.Ids.LAPTOP_COUNTDOWN_RESULT, builder.build())
    }

    private fun focusIntent(requestCode: Int): PendingIntent = PendingIntent.getActivity(
        context, requestCode,
        MainActivity.routeIntent(context, Routes.FOCUS),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
    )

    private fun skipIntent(row: LaptopCountdown): PendingIntent = PendingIntent.getBroadcast(
        context, Notifier.Ids.LAPTOP_COUNTDOWN,
        Intent(context, CountdownSkipReceiver::class.java)
            .putExtra(CountdownSkipReceiver.EXTRA_DEVICE, row.deviceId)
            .putExtra(CountdownSkipReceiver.EXTRA_SHOWN_AT, row.shownAt),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
    )

    private companion object {
        /** Broadcast receivers get ~10 s; give up (and offer a retry) before that. */
        const val SKIP_TIMEOUT_MS = 8_000L
        /** "Starting focus now…" clears itself after this. */
        const val STARTING_VISIBLE_MS = 5_000L
        const val RESULT_TIMEOUT_MS = 8_000L
    }
}
