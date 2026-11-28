package com.example.touchgrass.features.focus

import com.example.touchgrass.core.remote.AuthRepository
import io.github.jan.supabase.SupabaseClient
import io.github.jan.supabase.auth.status.SessionStatus
import io.github.jan.supabase.postgrest.from
import io.github.jan.supabase.postgrest.query.Order
import io.github.jan.supabase.postgrest.query.filter.FilterOperator
import io.github.jan.supabase.realtime.realtime
import io.github.jan.supabase.realtime.PostgresAction
import io.github.jan.supabase.realtime.channel
import io.github.jan.supabase.realtime.postgresChangeFlow
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.intOrNull
import timber.log.Timber
import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import javax.inject.Inject
import javax.inject.Singleton

@Serializable
private data class RemoteCountdown(
    val device_id: String,
    val updated_at: String,
    val ends_at: String,
    val label: String? = null,
    val focus_min: Int? = null,
    val skip_requested_at: String? = null,
    val remaining_secs: Int? = null,
    val server_written_at: String? = null,
    val alive_at: String? = null
)

@Serializable
private data class CountdownDevice(val id: String, val name: String? = null)

@Serializable
private data class RemoteAutoEvent(val id: Long, val kind: String, val at: String)

data class LaptopSessionStatus(val label: String, val endMs: Long)

@Serializable
private data class AutoLiveSession(
    val active: Boolean = false,
    val started_at: String? = null,
    val origin_device_id: String? = null,
    val config: JsonObject = JsonObject(emptyMap())
)

@Singleton
class AutoFocusRepository @Inject constructor(
    private val supabase: SupabaseClient,
    private val auth: AuthRepository
) {
    private val lock = Mutex()
    private var skipOwner: String? = null
    private val pendingSkips = mutableSetOf<Pair<String, String>>()
    private val _skipConfirmed = MutableSharedFlow<String>(extraBufferCapacity = 1)
    val skipConfirmed = _skipConfirmed.asSharedFlow()
    private val _countdowns = MutableStateFlow<List<LaptopCountdown>>(emptyList())
    val countdowns = _countdowns.asStateFlow()
    private val _laptopSession = MutableStateFlow<LaptopSessionStatus?>(null)
    val laptopSession = _laptopSession.asStateFlow()
    private val _week = MutableStateFlow(AutoFocusWeek())
    val week = _week.asStateFlow()

    /** Screen-owned subscription, refreshed on resume and periodically after missed changes. */
    suspend fun observe() {
        if (!auth.isConfigured) return
        auth.sessionStatus.collectLatest { status ->
            lock.withLock {
                val owner = auth.currentUserId()
                if (owner != skipOwner) { pendingSkips.clear(); skipOwner = owner }
            }
            _countdowns.value = emptyList()
            _week.value = AutoFocusWeek()
            _laptopSession.value = null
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
                                auth.currentUserId()?.let { filter("user_id", FilterOperator.EQ, it) }
                            }
                            val sessions = channel.postgresChangeFlow<PostgresAction>(schema = "public") {
                                table = "active_sessions"
                                auth.currentUserId()?.let { filter("user_id", FilterOperator.EQ, it) }
                            }
                            coroutineScope {
                                launch { sessions.collect { refresh() } }
                                channel.subscribe()
                                refresh()
                                changes.collect { refresh() }
                            }
                        } catch (e: Exception) {
                            if (e is CancellationException) throw e
                            Timber.tag("AutoFocus").w(e, "countdown realtime failed")
                        } finally {
                            withContext(NonCancellable) { runCatching { supabase.realtime.removeChannel(channel) } }
                        }
                        delay(5_000)
                    }
                }
            }
        }
    }

    private suspend fun refresh() = lock.withLock {
        try {
            val live = supabase.from("active_sessions").select().decodeList<AutoLiveSession>().firstOrNull()
            val start = live?.started_at?.let(::parseInstant)?.toEpochMilli()
            _laptopSession.value = if (live?.active == true && live.config["source"]?.jsonPrimitive?.content == "AUTO" && start != null) {
                val minutes = live.config["focusBlockMin"]?.jsonPrimitive?.intOrNull ?: 25
                LaptopSessionStatus(live.config["label"]?.jsonPrimitive?.content ?: "Focus", start + minutes * 60_000L)
            } else null
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            Timber.tag("AutoFocus").w(e, "live status refresh failed")
        }
        try {
            val devices = runCatching {
                supabase.from("devices").select().decodeList<CountdownDevice>().associate { it.id to it.name }
            }.getOrElse { if (it is CancellationException) throw it else emptyMap() }
            val before = System.currentTimeMillis()
            val result = supabase.from("autofocus_countdowns").select()
            val after = System.currentTimeMillis()
            // HTTP Date estimates server time at the request midpoint. Residual skew is
            // roughly half the RTT plus Date's one-second precision; no laptop clock used.
            // If Date is absent, fall back to the phone clock against server timestamps.
            val serverNow = result.headers["Date"]?.let {
                runCatching { ZonedDateTime.parse(it, DateTimeFormatter.RFC_1123_DATE_TIME).toInstant().toEpochMilli() }.getOrNull()
            }
            val offset = serverNow?.minus(before + (after - before) / 2) ?: 0L
            val rows = result.decodeList<RemoteCountdown>().mapNotNull { row ->
                val written = row.server_written_at?.let(::parseInstant)?.toEpochMilli()
                val end = if (row.remaining_secs != null && written != null) {
                    written + row.remaining_secs * 1000L - offset
                } else parseInstant(row.ends_at)?.toEpochMilli() ?: return@mapNotNull null
                LaptopCountdown(
                    row.device_id, row.updated_at, end, row.label.orEmpty(), row.focus_min ?: 0,
                    skipRequested = row.skip_requested_at != null,
                    aliveAtMs = row.alive_at?.let(::parseInstant)?.toEpochMilli()?.minus(offset) ?: 0L,
                    deviceName = devices[row.device_id]?.takeIf { it.isNotBlank() }
                )
            }
            val keys = rows.map { it.deviceId to it.shownAt }.toSet()
            val removed = pendingSkips - keys
            if (removed.isNotEmpty()) {
                // Read after the countdown snapshot: the laptop may have started between reads.
                // If this fails, keep pending skips for the next refresh instead of claiming success.
                val live = supabase.from("active_sessions").select().decodeList<AutoLiveSession>().firstOrNull()
                val started = live?.started_at?.let(::parseInstant)
                val tooLate = live?.active == true && removed.any { (device, shown) ->
                    device == live.origin_device_id && parseInstant(shown)?.let { started?.isBefore(it) == false } == true
                }
                _skipConfirmed.tryEmit(if (tooLate)
                    "Too late — focus already started on your laptop. End it from the laptop tray."
                else "Skipped on your laptop")
            }
            pendingSkips.removeAll(removed)
            _countdowns.value = rows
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

    suspend fun skip(row: LaptopCountdown) = lock.withLock {
        val updated = supabase.from("autofocus_countdowns").update({
            set("skip_requested_at", Instant.now().toString())
        }) {
            select()
            filter {
                eq("device_id", row.deviceId)
                eq("updated_at", row.shownAt)
            }
        }.decodeList<RemoteCountdown>()
        check(updated.isNotEmpty()) { "Countdown was replaced" }
        pendingSkips += row.deviceId to row.shownAt
    }

    private fun parseInstant(value: String): Instant? =
        runCatching { OffsetDateTime.parse(value).toInstant() }.getOrNull()
}
