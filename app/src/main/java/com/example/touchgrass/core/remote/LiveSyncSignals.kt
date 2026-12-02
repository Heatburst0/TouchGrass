package com.example.touchgrass.core.remote

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.ConnectivityManager
import android.net.Network
import android.os.PowerManager
import androidx.core.content.ContextCompat
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import timber.log.Timber
import javax.inject.Inject
import javax.inject.Singleton

/** Pure: how often to poll a realtime-backed table as a fallback (null = don't poll). */
object FallbackPoll {
    const val UNHEALTHY_MS = 20_000L
    const val HEALTHY_MS = 60_000L

    /**
     * Screen off: no polling — nobody is looking, and the screen-on wake-up re-fetches.
     * Screen on: every 20 s while realtime isn't confirmed joined, otherwise a slow
     * safety net in case the socket died without the library noticing yet.
     */
    fun intervalMs(interactive: Boolean, realtimeHealthy: Boolean): Long? = when {
        !interactive -> null
        realtimeHealthy -> HEALTHY_MS
        else -> UNHEALTHY_MS
    }
}

/**
 * Moments when cross-device state may have changed unseen: the network came back, or
 * the user turned the screen on / unlocked. A backgrounded app's realtime socket often
 * sleeps through changes, so these trigger an immediate re-fetch. Registered for the
 * lifetime of the process (kept alive by the accessibility service).
 */
@Singleton
class LiveSyncSignals @Inject constructor(
    @ApplicationContext context: Context
) {
    private val _interactive = MutableStateFlow(
        context.getSystemService(PowerManager::class.java)?.isInteractive ?: true
    )
    val interactive: StateFlow<Boolean> = _interactive.asStateFlow()

    private val _wakeups = MutableSharedFlow<Unit>(
        extraBufferCapacity = 1, onBufferOverflow = BufferOverflow.DROP_OLDEST
    )
    val wakeups: SharedFlow<Unit> = _wakeups.asSharedFlow()

    init {
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_SCREEN_OFF)
            addAction(Intent.ACTION_USER_PRESENT)
        }
        // System broadcasts still arrive with NOT_EXPORTED; it only keeps other apps out.
        ContextCompat.registerReceiver(context, object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                when (intent.action) {
                    Intent.ACTION_SCREEN_OFF -> _interactive.value = false
                    Intent.ACTION_SCREEN_ON, Intent.ACTION_USER_PRESENT -> {
                        _interactive.value = true
                        _wakeups.tryEmit(Unit)
                    }
                }
            }
        }, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
        runCatching {
            context.getSystemService(ConnectivityManager::class.java)?.registerDefaultNetworkCallback(
                object : ConnectivityManager.NetworkCallback() {
                    override fun onAvailable(network: Network) { _wakeups.tryEmit(Unit) }
                }
            )
        }.onFailure { Timber.tag("Realtime").w(it, "network callback unavailable") }
    }

    /**
     * Runs [refresh] on every wake-up and on the [FallbackPoll] schedule. Wake-ups that
     * pile up during a refresh collapse into one. Never returns; cancel to stop.
     */
    suspend fun pollFallback(healthy: StateFlow<Boolean>, refresh: suspend () -> Unit): Unit = coroutineScope {
        launch { wakeups.conflate().collect { refresh() } }
        while (true) {
            val wait = FallbackPoll.intervalMs(interactive.value, healthy.value)
            if (wait == null) {
                interactive.first { it } // screen-on is also a wake-up, which refreshes
                continue
            }
            delay(wait)
            if (interactive.value) refresh()
        }
    }
}
