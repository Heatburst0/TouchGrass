package com.example.touchgrass.core.data

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import java.time.LocalDate
import javax.inject.Inject
import javax.inject.Singleton

private val Context.dataStore: DataStore<Preferences> by preferencesDataStore(name = "touchgrass_settings")

/** Snapshot of one day's persisted usage. */
data class PersistedDay(
    val dateKey: String,
    val count: Int,
    val timeMillis: Long
)

@Singleton
class SettingsRepository @Inject constructor(
    @ApplicationContext private val context: Context
) {
    private object Keys {
        val SHORTS_REMINDER = intPreferencesKey("shorts_reminder_threshold")
        val SHORTS_GUARD_DAY = stringPreferencesKey("shorts_guard_day")
        val SHORTS_IMPULSE_USED = booleanPreferencesKey("shorts_impulse_used")
        val SHORTS_WARNED = stringPreferencesKey("shorts_warned_thresholds")
        val YOUTUBE_BAN_UNTIL = longPreferencesKey("youtube_ban_until")
        val SHORTS_LIMIT = intPreferencesKey("shorts_limit")
        val DAY_KEY = stringPreferencesKey("day_key")
        val DAY_COUNT = intPreferencesKey("day_count")
        val DAY_TIME_MILLIS = longPreferencesKey("day_time_millis")
        val EXTRA_SHORTS_DAY = stringPreferencesKey("extra_shorts_day")
        val EXTRA_SHORTS_COUNT = intPreferencesKey("extra_shorts_count")
        val NUDGE_DAY = stringPreferencesKey("nudge_day")
        val NUDGE_BUCKET = intPreferencesKey("nudge_bucket")
        val FORCE_READ_BOOK_ID = longPreferencesKey("force_read_book_id")
        val READING_GATE_ENABLED = booleanPreferencesKey("reading_gate_enabled")
        val READING_GATE_PENDING = booleanPreferencesKey("reading_gate_pending")
        val PENALTY_SHORTS_DAY = stringPreferencesKey("penalty_shorts_day")
        val PENALTY_SHORTS_COUNT = intPreferencesKey("penalty_shorts_count")
        val GITHUB_TOKEN = stringPreferencesKey("github_token")
        val NUDGE_INTERVAL_MIN = intPreferencesKey("nudge_interval_min")
        val GOAL_LOCK_ENABLED = booleanPreferencesKey("goal_lock_enabled")
        val SHORTS_TEST_MODE = booleanPreferencesKey("shorts_test_mode")
        val GITHUB_RECURRING_MIGRATED = booleanPreferencesKey("github_recurring_migrated")
        val ACTIVE_FOCUS = stringPreferencesKey("active_focus")
        val FOCUS_BLOCKED_PACKAGES = stringPreferencesKey("focus_blocked_packages")
        val DEVICE_ID = stringPreferencesKey("device_id")
        val SCHEDULE_CACHE = stringPreferencesKey("focus_schedule_cache")
        val SCHEDULED_PENDING = stringPreferencesKey("focus_scheduled_pending")
        val SYNC_FOCUS_TO_LAPTOP = booleanPreferencesKey("sync_focus_to_laptop")
        val BLOCK_SITES_ON_LAPTOP = booleanPreferencesKey("block_sites_on_laptop")
        // Open "accessibility switched off" spell being billed ("" = none). JSON.
        val ACCESS_OFF_STATE = stringPreferencesKey("access_off_state")
        // Offline copy of the weekly plan + lock (server is the source of truth). JSON.
        val WEEKLY_PLAN_CACHE = stringPreferencesKey("weekly_plan_cache")
    }

    val shortsLimit: Flow<Int> = context.dataStore.data
        .map { it[Keys.SHORTS_LIMIT] ?: DEFAULT_LIMIT }

    suspend fun setShortsLimit(limit: Int) {
        context.dataStore.edit { it[Keys.SHORTS_LIMIT] = limit.coerceIn(MIN_LIMIT, MAX_LIMIT) }
    }

    val shortsReminderThreshold: Flow<Int> = context.dataStore.data
        .map { (it[Keys.SHORTS_REMINDER] ?: 2).coerceIn(0, 10) }

    suspend fun setShortsReminderThreshold(value: Int) {
        context.dataStore.edit { it[Keys.SHORTS_REMINDER] = value.coerceIn(0, 10) }
    }

    val youtubeBanUntil: Flow<Long> = context.dataStore.data
        .map { it[Keys.YOUTUBE_BAN_UNTIL] ?: 0L }

    /** Per-day Shorts ladder state; [banUntil] is absolute so a ban outlives the day reset. */
    data class ShortsGuardState(val impulseUsed: Boolean, val warned: Set<Int>, val banUntil: Long)

    suspend fun loadShortsGuard(day: String): ShortsGuardState {
        val prefs = context.dataStore.data.first()
        val sameDay = prefs[Keys.SHORTS_GUARD_DAY] == day
        return ShortsGuardState(
            sameDay && prefs[Keys.SHORTS_IMPULSE_USED] == true,
            if (sameDay) prefs[Keys.SHORTS_WARNED].orEmpty().split(',').mapNotNull { it.toIntOrNull() }.toSet()
            else emptySet(),
            prefs[Keys.YOUTUBE_BAN_UNTIL] ?: 0L
        )
    }

    suspend fun saveShortsGuard(day: String, impulseUsed: Boolean, warned: Set<Int>, banUntil: Long) {
        context.dataStore.edit {
            it[Keys.SHORTS_GUARD_DAY] = day
            it[Keys.SHORTS_IMPULSE_USED] = impulseUsed
            it[Keys.SHORTS_WARNED] = warned.sorted().joinToString(",")
            it[Keys.YOUTUBE_BAN_UNTIL] = banUntil
        }
    }

    /** Returns today's stats, or a zeroed snapshot if the stored day is stale. */
    suspend fun loadToday(): PersistedDay {
        val prefs = context.dataStore.data.first()
        val today = LocalDate.now().toString()
        return if (prefs[Keys.DAY_KEY] == today) {
            PersistedDay(today, prefs[Keys.DAY_COUNT] ?: 0, prefs[Keys.DAY_TIME_MILLIS] ?: 0L)
        } else {
            PersistedDay(today, 0, 0L)
        }
    }

    suspend fun saveToday(count: Int, timeMillis: Long) {
        context.dataStore.edit {
            it[Keys.DAY_KEY] = LocalDate.now().toString()
            it[Keys.DAY_COUNT] = count
            it[Keys.DAY_TIME_MILLIS] = timeMillis
        }
    }

    // ---- Earned extra shorts (redeemed with reading points; day-scoped) ----

    val extraShortsToday: Flow<Int> = context.dataStore.data.map {
        if (it[Keys.EXTRA_SHORTS_DAY] == LocalDate.now().toString()) {
            it[Keys.EXTRA_SHORTS_COUNT] ?: 0
        } else 0
    }

    suspend fun addExtraShorts(amount: Int) {
        context.dataStore.edit {
            val today = LocalDate.now().toString()
            if (it[Keys.EXTRA_SHORTS_DAY] != today) {
                it[Keys.EXTRA_SHORTS_DAY] = today
                it[Keys.EXTRA_SHORTS_COUNT] = amount
            } else {
                it[Keys.EXTRA_SHORTS_COUNT] = (it[Keys.EXTRA_SHORTS_COUNT] ?: 0) + amount
            }
        }
    }

    // ---- Screen-time nudge bookkeeping (which 3h bucket we last nudged for) ----

    suspend fun getNudgeBucket(dayKey: String): Int {
        val prefs = context.dataStore.data.first()
        return if (prefs[Keys.NUDGE_DAY] == dayKey) prefs[Keys.NUDGE_BUCKET] ?: 0 else 0
    }

    suspend fun setNudgeBucket(dayKey: String, bucket: Int) {
        context.dataStore.edit {
            it[Keys.NUDGE_DAY] = dayKey
            it[Keys.NUDGE_BUCKET] = bucket
        }
    }

    // ---- Penalty shorts (missed-commitment punishment; day-scoped) ----

    val penaltyShortsToday: Flow<Int> = context.dataStore.data.map {
        if (it[Keys.PENALTY_SHORTS_DAY] == LocalDate.now().toString()) {
            it[Keys.PENALTY_SHORTS_COUNT] ?: 0
        } else 0
    }

    suspend fun addPenaltyShorts(amount: Int) {
        context.dataStore.edit {
            val today = LocalDate.now().toString()
            if (it[Keys.PENALTY_SHORTS_DAY] != today) {
                it[Keys.PENALTY_SHORTS_DAY] = today
                it[Keys.PENALTY_SHORTS_COUNT] = amount
            } else {
                it[Keys.PENALTY_SHORTS_COUNT] = (it[Keys.PENALTY_SHORTS_COUNT] ?: 0) + amount
            }
        }
    }

    // ---- Screen-time nudge / force-read interval (minutes of watch time) ----

    val nudgeIntervalMinutes: Flow<Int> = context.dataStore.data
        .map { it[Keys.NUDGE_INTERVAL_MIN] ?: DEFAULT_NUDGE_MINUTES }

    suspend fun setNudgeIntervalMinutes(minutes: Int) {
        context.dataStore.edit { it[Keys.NUDGE_INTERVAL_MIN] = minutes.coerceAtLeast(15) }
    }

    // ---- Goal lock: block entertainment until today's commit is done ----

    val goalLockEnabled: Flow<Boolean> = context.dataStore.data
        .map { it[Keys.GOAL_LOCK_ENABLED] ?: false }

    suspend fun setGoalLockEnabled(enabled: Boolean) {
        context.dataStore.edit { it[Keys.GOAL_LOCK_ENABLED] = enabled }
    }

    // ---- Detector test mode: count tracked shorts WITHOUT touching the real limit ----

    val shortsTestMode: Flow<Boolean> = context.dataStore.data
        .map { it[Keys.SHORTS_TEST_MODE] ?: false }

    suspend fun setShortsTestMode(enabled: Boolean) {
        context.dataStore.edit { it[Keys.SHORTS_TEST_MODE] = enabled }
    }

    // ---- Focus session (raw JSON; the focus layer (de)serializes it) ----

    val activeFocusJson: Flow<String> = context.dataStore.data
        .map { it[Keys.ACTIVE_FOCUS] ?: "" }

    suspend fun setActiveFocusJson(json: String) {
        context.dataStore.edit { it[Keys.ACTIVE_FOCUS] = json }
    }

    /** The user's remembered focus blocklist (package names). Empty = fall back to
     *  the default watched-apps seed at session start. */
    val focusBlockedPackages: Flow<Set<String>> = context.dataStore.data.map { prefs ->
        prefs[Keys.FOCUS_BLOCKED_PACKAGES]
            ?.split(',')
            ?.filter { it.isNotBlank() }
            ?.toSet()
            ?: emptySet()
    }

    suspend fun setFocusBlockedPackages(packages: Set<String>) {
        context.dataStore.edit { it[Keys.FOCUS_BLOCKED_PACKAGES] = packages.joinToString(",") }
    }

    // ---- Cross-device focus (sync a manual session to the laptop) ----

    val syncFocusToLaptop: Flow<Boolean> = context.dataStore.data
        .map { it[Keys.SYNC_FOCUS_TO_LAPTOP] ?: false }

    suspend fun setSyncFocusToLaptop(enabled: Boolean) {
        context.dataStore.edit { it[Keys.SYNC_FOCUS_TO_LAPTOP] = enabled }
    }

    val blockSitesOnLaptop: Flow<Boolean> = context.dataStore.data
        .map { it[Keys.BLOCK_SITES_ON_LAPTOP] ?: false }

    suspend fun setBlockSitesOnLaptop(enabled: Boolean) {
        context.dataStore.edit { it[Keys.BLOCK_SITES_ON_LAPTOP] = enabled }
    }

    // ---- Focus schedules (recurring sessions) ----

    /** Cached schedule list JSON so the alarm scheduler works offline. */
    val scheduleCacheJson: Flow<String> = context.dataStore.data.map { it[Keys.SCHEDULE_CACHE] ?: "" }

    suspend fun setScheduleCacheJson(json: String) {
        context.dataStore.edit { it[Keys.SCHEDULE_CACHE] = json }
    }

    suspend fun getScheduleCacheJson(): String =
        context.dataStore.data.first()[Keys.SCHEDULE_CACHE] ?: ""

    /** The next scheduled session to auto-start ({fireAt, config}), read by the alarm. */
    suspend fun getScheduledPending(): String =
        context.dataStore.data.first()[Keys.SCHEDULED_PENDING] ?: ""

    suspend fun setScheduledPending(json: String) {
        context.dataStore.edit { it[Keys.SCHEDULED_PENDING] = json }
    }

    // ---- Stable per-install device id (for cross-device sync) ----

    /** Returns the persisted device id, creating one on first read. */
    suspend fun getOrCreateDeviceId(): String {
        val existing = context.dataStore.data.first()[Keys.DEVICE_ID]
        if (!existing.isNullOrBlank()) return existing
        val fresh = java.util.UUID.randomUUID().toString()
        context.dataStore.edit { it[Keys.DEVICE_ID] = fresh }
        return fresh
    }

    val githubRecurringMigrated: Flow<Boolean> = context.dataStore.data
        .map { it[Keys.GITHUB_RECURRING_MIGRATED] ?: false }

    suspend fun setGithubRecurringMigrated(done: Boolean) {
        context.dataStore.edit { it[Keys.GITHUB_RECURRING_MIGRATED] = done }
    }

    // ---- GitHub (optional PAT for private repos / higher rate limit) ----

    val githubToken: Flow<String> = context.dataStore.data
        .map { it[Keys.GITHUB_TOKEN] ?: "" }

    suspend fun setGithubToken(token: String) {
        context.dataStore.edit { it[Keys.GITHUB_TOKEN] = token.trim() }
    }

    // ---- Force-read gate (screen-time balance) ----

    val forceReadBookId: Flow<Long?> = context.dataStore.data
        .map { it[Keys.FORCE_READ_BOOK_ID] }

    suspend fun setForceReadBookId(bookId: Long?) {
        context.dataStore.edit {
            if (bookId == null) it.remove(Keys.FORCE_READ_BOOK_ID)
            else it[Keys.FORCE_READ_BOOK_ID] = bookId
        }
    }

    /** User opted into hard-blocking watch apps until a page is verified. */
    val readingGateEnabled: Flow<Boolean> = context.dataStore.data
        .map { it[Keys.READING_GATE_ENABLED] ?: false }

    /** A gate is currently owed — watch apps stay blocked until cleared. */
    val readingGatePending: Flow<Boolean> = context.dataStore.data
        .map { it[Keys.READING_GATE_PENDING] ?: false }

    suspend fun setReadingGateEnabled(enabled: Boolean) {
        context.dataStore.edit { it[Keys.READING_GATE_ENABLED] = enabled }
    }

    suspend fun setReadingGatePending(pending: Boolean) {
        context.dataStore.edit { it[Keys.READING_GATE_PENDING] = pending }
    }

    /** The accessibility-off billing spell, as JSON ("" when none is open). */
    suspend fun getAccessOffStateJson(): String =
        context.dataStore.data.first()[Keys.ACCESS_OFF_STATE] ?: ""

    suspend fun setAccessOffStateJson(json: String) {
        context.dataStore.edit { it[Keys.ACCESS_OFF_STATE] = json }
    }

    /** The weekly plan's offline cache, as JSON ("" when none). */
    suspend fun getWeeklyPlanCacheJson(): String =
        context.dataStore.data.first()[Keys.WEEKLY_PLAN_CACHE] ?: ""

    suspend fun setWeeklyPlanCacheJson(json: String) {
        context.dataStore.edit { it[Keys.WEEKLY_PLAN_CACHE] = json }
    }

    companion object {
        const val DEFAULT_LIMIT = 10
        const val MIN_LIMIT = 1
        const val MAX_LIMIT = 50
        const val DEFAULT_NUDGE_MINUTES = 180
    }
}
