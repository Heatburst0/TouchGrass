package com.example.touchgrass.core.remote

import io.github.jan.supabase.SupabaseClient
import io.github.jan.supabase.postgrest.query.filter.FilterOperator
import io.github.jan.supabase.realtime.PostgresAction
import io.github.jan.supabase.realtime.Realtime
import io.github.jan.supabase.realtime.RealtimeChannel
import io.github.jan.supabase.realtime.channel
import io.github.jan.supabase.realtime.postgresChangeFlow
import io.github.jan.supabase.realtime.realtime
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import timber.log.Timber

/** Pure: how long to wait before rebuilding a realtime channel that went down. */
object RealtimeBackoff {
    const val BASE_MS = 5_000L
    const val MAX_MS = 60_000L

    /** 5 s, 10 s, 20 s, 40 s, then 60 s for every further consecutive failure. */
    fun delayMs(attempt: Int): Long = (BASE_MS shl attempt.coerceIn(0, 4)).coerceAtMost(MAX_MS)
}

/** A channel that stays un-joined (or on a dead socket) this long is rebuilt. */
private const val STALL_MS = 30_000L

private class ChannelStalled(topic: String) : Exception("realtime channel $topic stalled")

/**
 * Keeps exactly one realtime channel ([topic]) on [table] alive for as long as the caller
 * runs. Calls [onChange] for every change and after every (re)join — the library re-joins
 * channels itself after a socket reconnect, and changes made meanwhile were never delivered.
 * A channel that stays down for [STALL_MS] is torn down and rebuilt with [RealtimeBackoff].
 * [healthy] is true only while the channel is joined on a connected socket; callers use it
 * to decide how often to poll as a fallback.
 */
suspend fun SupabaseClient.watchTable(
    topic: String,
    table: String,
    userId: () -> String?,
    healthy: MutableStateFlow<Boolean>,
    onChange: suspend () -> Unit
) {
    var attempt = 0
    while (true) {
        val channel = channel(topic)
        try {
            val changes = channel.postgresChangeFlow<PostgresAction>(schema = "public") {
                this.table = table
                userId()?.let { filter("user_id", FilterOperator.EQ, it) }
            }
            coroutineScope {
                launch(start = CoroutineStart.UNDISPATCHED) { changes.collect { onChange() } }
                channel.subscribe()
                combine(channel.status, realtime.status) { joined, socket ->
                    joined == RealtimeChannel.Status.SUBSCRIBED && socket == Realtime.Status.CONNECTED
                }.distinctUntilChanged().collectLatest { up ->
                    healthy.value = up
                    if (up) {
                        attempt = 0
                        onChange()
                    } else {
                        delay(STALL_MS)
                        throw ChannelStalled(topic)
                    }
                }
            }
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            Timber.tag("Realtime").w(e, "%s realtime down; rebuilding", topic)
        } finally {
            healthy.value = false
            withContext(NonCancellable) { runCatching { realtime.removeChannel(channel) } }
        }
        delay(RealtimeBackoff.delayMs(attempt++))
    }
}
