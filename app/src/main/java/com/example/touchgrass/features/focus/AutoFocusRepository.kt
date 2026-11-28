package com.example.touchgrass.features.focus

import com.example.touchgrass.core.remote.AuthRepository
import io.github.jan.supabase.SupabaseClient
import io.github.jan.supabase.auth.status.SessionStatus
import io.github.jan.supabase.postgrest.from
import io.github.jan.supabase.postgrest.query.Order
import io.github.jan.supabase.realtime.PostgresAction
import io.github.jan.supabase.realtime.channel
import io.github.jan.supabase.realtime.postgresChangeFlow
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import timber.log.Timber
import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZoneId
import javax.inject.Inject
import javax.inject.Singleton

@Serializable
private data class RemoteCountdown(
    val device_id: String,
    val updated_at: String,
    val ends_at: String,
    val label: String? = null,
    val focus_min: Int? = null,
    val skip_requested_at: String? = null
)

@Serializable
private data class RemoteAutoEvent(val id: Long, val kind: String, val at: String)

@Singleton
class AutoFocusRepository @Inject constructor(
    private val supabase: SupabaseClient,
    private val auth: AuthRepository
) {
    private val lock = Mutex()
    private val _countdowns = MutableStateFlow<List<LaptopCountdown>>(emptyList())
    val countdowns = _countdowns.asStateFlow()
    private val _week = MutableStateFlow(AutoFocusWeek())
    val week = _week.asStateFlow()

    /** Screen-owned subscription, refreshed on resume and periodically after missed changes. */
    suspend fun observe() {
        if (!auth.isConfigured) return
        auth.sessionStatus.collectLatest { status ->
            _countdowns.value = emptyList()
            _week.value = AutoFocusWeek()
            if (status is SessionStatus.Authenticated) coroutineScope {
                launch {
                    while (true) {
                        refresh()
                        delay(20_000)
                    }
                }
                launch {
                    while (true) {
                        val channel = supabase.channel("autofocus-status")
                        try {
                            val changes = channel.postgresChangeFlow<PostgresAction>(schema = "public") {
                                table = "autofocus_countdowns"
                            }
                            channel.subscribe()
                            refresh()
                            changes.collect { refresh() }
                        } catch (e: Exception) {
                            if (e is CancellationException) throw e
                            Timber.tag("AutoFocus").w(e, "countdown realtime failed")
                        } finally {
                            withContext(NonCancellable) { runCatching { channel.unsubscribe() } }
                        }
                        delay(5_000)
                    }
                }
            }
        }
    }

    private suspend fun refresh() = lock.withLock {
        try {
            _countdowns.value = supabase.from("autofocus_countdowns").select()
                .decodeList<RemoteCountdown>().mapNotNull { row ->
                    val end = parseInstant(row.ends_at) ?: return@mapNotNull null
                    val shown = parseInstant(row.updated_at)
                    val skipped = row.skip_requested_at?.let(::parseInstant)
                    LaptopCountdown(
                        row.device_id, row.updated_at, end.toEpochMilli(), row.label.orEmpty(), row.focus_min ?: 0,
                        skipRequested = shown != null && skipped?.isAfter(shown) == true
                    )
                }
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            Timber.tag("AutoFocus").w(e, "countdown refresh failed")
        }
        try {
            val now = Instant.now()
            val zone = ZoneId.systemDefault()
            val start = autoFocusWeekStart(now, zone)
            val end = start.atZone(zone).plusWeeks(1).toInstant()
            val events = mutableListOf<AutoFocusEvent>()
            var after = 0L
            while (true) {
                val page = supabase.from("autofocus_events").select {
                    filter {
                        gte("at", start.toString())
                        lt("at", end.toString())
                        gt("id", after)
                    }
                    order("id", Order.ASCENDING)
                    limit(500)
                }.decodeList<RemoteAutoEvent>()
                events += page.mapNotNull { row -> parseInstant(row.at)?.let { AutoFocusEvent(row.kind, it) } }
                if (page.isEmpty()) break
                after = page.last().id
            }
            _week.value = aggregateAutoFocusWeek(events, now, zone)
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            Timber.tag("AutoFocus").w(e, "weekly events refresh failed")
        }
    }

    suspend fun skip(row: LaptopCountdown) {
        supabase.from("autofocus_countdowns").update({
            set("skip_requested_at", Instant.now().toString())
        }) {
            filter {
                eq("device_id", row.deviceId)
                eq("updated_at", row.shownAt)
            }
        }
    }

    private fun parseInstant(value: String): Instant? =
        runCatching { OffsetDateTime.parse(value).toInstant() }.getOrNull()
}
