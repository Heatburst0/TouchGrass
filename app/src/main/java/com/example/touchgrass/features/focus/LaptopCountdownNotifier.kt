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
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import timber.log.Timber
import javax.inject.Inject
import javax.inject.Singleton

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
    private val skipping = MutableStateFlow<Set<Pair<String, String>>>(emptySet())
    private val failed = MutableStateFlow<Set<Pair<String, String>>>(emptySet())
    @Volatile private var posted: CountdownNotice? = null

    init {
        scope.launch {
            combine(autoFocus.countdowns, autoFocus.laptopSession, skipping, failed) { rows, session, s, f ->
                Inputs(rows, session != null, s, f)
            }.collectLatest { render(it) }
        }
        scope.launch {
            autoFocus.skipConfirmed.collect { message ->
                // Only speak up for skips sent from the notification; the screen toasts its own.
                if (skipping.value.isEmpty()) return@collect
                skipping.value = emptySet()
                if (message.startsWith("Too late")) {
                    notifier.post(NotifChannel.AUTOFOCUS, Notifier.Ids.LAPTOP_COUNTDOWN_RESULT, "Couldn't skip", message)
                }
            }
        }
    }

    private data class Inputs(
        val rows: List<LaptopCountdown>,
        val sessionActive: Boolean,
        val skipping: Set<Pair<String, String>>,
        val failed: Set<Pair<String, String>>
    )

    /** Re-evaluates when the shown row goes stale, even if no refresh arrives. */
    private suspend fun render(inputs: Inputs) {
        while (true) {
            val now = System.currentTimeMillis()
            val next = CountdownNoticeDecision.decide(inputs.rows, inputs.sessionActive, now, inputs.skipping, inputs.failed)
            if (CountdownNoticeDecision.needsRepost(posted, next)) show(next)
            if (next == null) return
            delay((CountdownNoticeDecision.staleAtMs(next) - now).coerceAtLeast(0) + 1)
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
                val live = autoFocus.countdowns.value.map { it.deviceId to it.shownAt }.toSet()
                failed.update { (it intersect live) - key }
                skipping.update { (it intersect live) + key }
                withTimeout(SKIP_TIMEOUT_MS) { autoFocus.skip(row) }
            } catch (e: Exception) {
                if (e is CancellationException && e !is TimeoutCancellationException) throw e
                Timber.tag("AutoFocus").w(e, "skip from notification failed")
                skipping.update { it - key }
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
        NotificationManagerCompat.from(context).notify(Notifier.Ids.LAPTOP_COUNTDOWN, build(notice))
        posted = notice
    }

    private fun build(notice: CountdownNotice): android.app.Notification {
        val row = notice.row
        val body = when (notice.mode) {
            NoticeMode.COUNTING -> "${row.label} · ${row.focusMin} min"
            NoticeMode.SKIPPING -> "Skipping…"
            NoticeMode.FAILED -> "Couldn't reach your laptop. Check your connection, or press Skip on the laptop."
        }
        val tap = PendingIntent.getActivity(
            context, Notifier.Ids.LAPTOP_COUNTDOWN,
            Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val builder = NotificationCompat.Builder(context, NotifChannel.AUTOFOCUS.id)
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentTitle("Auto-focus starting on ${row.deviceName ?: "your laptop"}")
            .setContentText(body)
            .setStyle(NotificationCompat.BigTextStyle().bigText(body))
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setShowWhen(true)
            .setWhen(row.endsAtMs)
            .setUsesChronometer(true)
            .setChronometerCountDown(true)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setAutoCancel(false)
            .setContentIntent(tap)
            // Backstop if the process dies before it can cancel a finished countdown.
            .setTimeoutAfter((CountdownNoticeDecision.staleAtMs(notice) - System.currentTimeMillis()).coerceAtLeast(1))
        if (notice.mode != NoticeMode.SKIPPING) {
            builder.addAction(0, "Skip", skipIntent(row))
        }
        return builder.build()
    }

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
    }
}
