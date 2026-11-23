package com.example.touchgrass.features.weeklyplan

import android.content.Context
import android.os.SystemClock
import android.provider.Settings
import com.example.touchgrass.core.data.SettingsRepository
import com.example.touchgrass.core.data.db.GoalDao
import com.example.touchgrass.core.discipline.PlanField
import com.example.touchgrass.core.discipline.UnlockRequest
import com.example.touchgrass.core.discipline.WeeklyLock
import com.example.touchgrass.core.discipline.WeeklyPlan
import com.example.touchgrass.core.discipline.effective
import com.example.touchgrass.core.discipline.forDay
import com.example.touchgrass.core.discipline.asDayOverrides
import com.example.touchgrass.core.discipline.editDays
import com.example.touchgrass.core.manager.ShortsTrackerManager
import com.example.touchgrass.core.remote.AuthRepository
import com.example.touchgrass.core.rewards.RewardsManager
import com.example.touchgrass.di.ApplicationScope
import dagger.hilt.android.qualifiers.ApplicationContext
import io.github.jan.supabase.SupabaseClient
import io.github.jan.supabase.auth.status.SessionStatus
import io.github.jan.supabase.postgrest.from
import io.github.jan.supabase.postgrest.postgrest
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.Json
import org.json.JSONObject
import timber.log.Timber
import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZoneId
import javax.inject.Inject
import javax.inject.Singleton

/**
 * The single gate for every weekly-lockable setting (force read, Shorts limit, blocked
 * apps, weekly reading pages, accessibility penalty, focus quotas). Every edit — from
 * the Weekly plan hub or from a feature's own screen — goes through [update], which
 * applies the tighten-only rule ([WeeklyLock]) while locked, then writes the result
 * into the real settings.
 *
 * Tamper resistance: the plan lives server-side (Supabase `weekly_plans`) so clearing
 * data restores it at sign-in; the lock is judged on SERVER time anchored to the
 * boot-relative clock, so changing the phone's clock can't bypass the lock.
 */
@Singleton
class WeeklyPlanRepository @Inject constructor(
    @ApplicationContext private val context: Context,
    private val supabase: SupabaseClient,
    private val auth: AuthRepository,
    private val settings: SettingsRepository,
    private val shorts: ShortsTrackerManager,
    private val goalDao: GoalDao,
    private val rewards: RewardsManager,
    private val goals: WeeklyPlanGoals,
    @ApplicationScope private val scope: CoroutineScope
) {
    private val lock = Mutex()
    private var appliedDate: java.time.LocalDate? = null

    /** Nothing may read or write the plan before the cached one is loaded (it'd clobber it). */
    private val loaded = CompletableDeferred<Unit>()

    private var snapshot = Snapshot(committed = false, plan = WeeklyPlan(), unlocks = emptyList(), anchor = null)
    private val _state = MutableStateFlow(stateOf(snapshot))
    val state: StateFlow<WeeklyPlanState> = _state.asStateFlow()

    /** Live plan, for enforcement code that just needs a value (e.g. the penalty switch). */
    val plan: WeeklyPlan get() = snapshot.plan

    init {
        scope.launch {
            lock.withLock {
                snapshot = loadCache() ?: Snapshot(false, draftFromSettings(), emptyList(), null)
                publish()
                applyToSettings(snapshot.plan)
            }
            loaded.complete(Unit)
            // Repository-owned clock: expires locks, switches day rules and
            // retries unpushed changes even when no weekly-plan screen is open.
            while (true) {
                delay(TICK_MS)
                locked { tick() }
            }
        }
        if (auth.isConfigured) {
            scope.launch {
                auth.sessionStatus.collect { if (it is SessionStatus.Authenticated) syncFromServer() }
            }
        }
    }

    /** Pages read so far toward the plan's weekly reading goal (null when there's no target). */
    val readingProgress: Flow<Int?> = goalDao.observeAll().map { goals ->
        goals.firstOrNull { it.active && JSONObject(it.configJson).optBoolean(PLAN_GOAL_MARKER) }?.progress
    }

    /** Re-evaluate the lock (call from a UI ticker so the countdown/unlock state stays fresh). */
    fun refresh() = scope.launch { locked { publish() } }

    /** Fresh lock state for enforcement code (never a stale StateFlow value). */
    fun currentState(): WeeklyPlanState = stateOf(snapshot)

    /**
     * Apply [transform] to the plan. Unlocked: saved
     * as-is. Locked: only same-or-stricter fields are applied, plus fields whose paid
     * unlock is ready (each ready unlock is used up by the loosening it allows).
     */
    suspend fun update(transform: (WeeklyPlan) -> WeeklyPlan): PlanUpdate = locked {
        val current = snapshot.plan
        val proposed = transform(current)
        val st = stateOf(snapshot)
        val window = st.window
        // Tightening is reversible up to the bound pinned when the lock was taken.
        val ceiling = st.ceiling
        val loosening = if (window.locked) WeeklyLock.looseningFields(ceiling, proposed, window.coveredDays) else emptySet()
        val saved = WeeklyLock.applyChange(ceiling, proposed, window, st.readyUnlocks)
        val usedUnlocks = loosening intersect st.readyUnlocks
        // Keep the original bound when a paid unlock widens selected fields.
        val pinned = if (window.locked) {
            if (usedUnlocks.isEmpty()) ceiling else WeeklyLock.widen(ceiling, saved, usedUnlocks, window.coveredDays)
        } else null
        snapshot = snapshot.copy(
            plan = saved,
            unlocks = snapshot.unlocks.filter { unlockLive(it, st) && it.field !in usedUnlocks },
            ceiling = pinned,
            ceilingWeekEndMs = if (pinned == null) null else window.lockedUntil?.toEpochMilli() ?: snapshot.ceilingWeekEndMs
        )
        persistAndApply()
        PlanUpdate(saved, refused = loosening - st.readyUnlocks)
    }

    /** Pin the plan to a manual lock; there is no automatic re-lock. */
    suspend fun lockPlan(throughWeekend: Boolean) = locked {
        publish()
        if (stateOf(snapshot).locked) return@locked
        val zone = ZoneId.systemDefault()
        val until = WeeklyLock.lockUntil(Instant.ofEpochMilli(trustedNow()), zone, throughWeekend).toEpochMilli()
        snapshot = snapshot.copy(
            committed = true, zoneId = zone.id, ownerId = auth.currentUserId(),
            lockedUntilMs = until, ceiling = snapshot.plan, ceilingWeekEndMs = until, unlocks = emptyList()
        )
        persistAndApply()
    }

    suspend fun extendThroughWeekend() = locked {
        val st = stateOf(snapshot)
        if (!st.locked || st.window.coversWeekend) return@locked
        val oldUntil = st.window.lockedUntil ?: return@locked
        val until = WeeklyLock.lockUntil(oldUntil, st.zone, true).toEpochMilli()
        snapshot = snapshot.copy(
            lockedUntilMs = until, ceilingWeekEndMs = until,
            ceiling = st.ceiling.copy(dayOverrides = st.ceiling.dayOverrides +
                java.time.DayOfWeek.values().filter { it !in st.window.coveredDays }.associateWith {
                    snapshot.plan.forDay(it).asDayOverrides()
                })
        )
        persistAndApply()
    }

    /** Feature controls edit today's daily rules and leave other days alone. */
    suspend fun updateEffective(transform: (WeeklyPlan) -> WeeklyPlan): PlanUpdate = update { plan ->
        plan.editDays(setOf(stateOf(snapshot).today.dayOfWeek), transform = transform)
    }

    /**
     * Pay [WeeklyLock.UNLOCK_COST_POINTS] to loosen [field] after a 24 h cool-off. Fails
     * if not locked, already requested, or the balance can't cover it (debt blocks it).
     */
    suspend fun requestUnlock(field: PlanField): Boolean = locked {
        publish()
        val st = stateOf(snapshot)
        if (!st.fieldLocked(field) || !clockTrusted(snapshot) || snapshot.unlocks.any { it.field == field }) return@locked false
        if (!rewards.spend(WeeklyLock.UNLOCK_COST_POINTS, "weekly_unlock:$field")) return@locked false
        snapshot = snapshot.copy(unlocks = snapshot.unlocks + UnlockRequest(field, trustedNow()))
        persistAndApply()
        true
    }

    // ---------------------------------------------------------------- internals

    private suspend fun <T> locked(block: suspend () -> T): T {
        loaded.await()
        return lock.withLock { block() }
    }

    /**
     * Saved locally first and marked unpushed, so an offline change isn't later
     * overwritten by the older server row (see [syncFromServer]).
     */
    private suspend fun persistAndApply() {
        snapshot = snapshot.copy(pendingPush = true)
        saveCache(snapshot)
        publish()
        applyToSettings(snapshot.plan)
        if (pushToServer(snapshot)) {
            snapshot = snapshot.copy(pendingPush = false)
            saveCache(snapshot)
        }
    }

    private suspend fun publish() {
        val before = snapshot
        val st = stateOf(snapshot)
        // Paid unlocks expire with their manual lock.
        snapshot = snapshot.copy(unlocks = snapshot.unlocks.filter { unlockLive(it, st) })
        // The commitment zone can only change while unlocked, so hopping timezones
        // mid-week can't switch daily rules.
        if (!st.locked && snapshot.zoneId != ZoneId.systemDefault().id) {
            snapshot = snapshot.copy(zoneId = ZoneId.systemDefault().id)
        }
        // Keep the ceiling for this manual lock; drop it when the lock ends.
        val weekEnd = st.window.lockedUntil?.toEpochMilli()
        snapshot = when {
            !st.locked -> snapshot.copy(lockedUntilMs = null, ceiling = null, ceilingWeekEndMs = null)
            weekEnd != null && snapshot.ceilingWeekEndMs != weekEnd ->
                snapshot.copy(ceiling = st.ceiling, ceilingWeekEndMs = weekEnd)
            else -> snapshot
        }
        if (snapshot != before) saveCache(snapshot)
        _state.value = stateOf(snapshot)
    }

    private suspend fun tick() {
        publish()
        if (appliedDate != stateOf(snapshot).today) applyToSettings(snapshot.plan)
        if (snapshot.pendingPush && pushToServer(snapshot)) {
            snapshot = snapshot.copy(pendingPush = false)
            saveCache(snapshot)
        }
        // Detector test mode stops real counting/blocking, so it's off while locked.
        if (stateOf(snapshot).locked && shorts.testMode.value) shorts.setTestMode(false)
    }

    private fun unlockLive(u: UnlockRequest, st: WeeklyPlanState): Boolean {
        return WeeklyLock.unlockLive(u, st.window)
    }

    private fun stateOf(s: Snapshot): WeeklyPlanState {
        // After reboot, don't switch to another day's rules using an untrusted date.
        val now = if (s.lockedUntilMs != null && !clockTrusted(s)) s.anchor?.serverMs ?: trustedNow(s)
        else trustedNow(s)
        val commitmentZone = s.zoneId?.let { runCatching { ZoneId.of(it) }.getOrNull() } ?: ZoneId.systemDefault()
        val until = s.lockedUntilMs?.let(Instant::ofEpochMilli)
        val window = WeeklyLock.lockWindow(Instant.ofEpochMilli(now), commitmentZone, until, clockTrusted(s))
        val zone = if (window.locked) commitmentZone else ZoneId.systemDefault()
        val ceiling = WeeklyLock.ceilingFor(s.ceiling, s.ceilingWeekEndMs, s.plan, window)
        val base = WeeklyPlanState(s.committed, s.plan, window, emptyMap(), emptySet(), now, ceiling, zone)
        val live = s.unlocks.filter { unlockLive(it, base) }
        return base.copy(
            pendingUnlocks = live.associate { it.field to WeeklyLock.unlockReadyAt(it) },
            readyUnlocks = live.filter { clockTrusted(s) && WeeklyLock.isUnlockReady(it, now) }.map { it.field }.toSet()
        )
    }

    /** Server time carried forward on the boot clock; device time only as a fallback. */
    private fun trustedNow(s: Snapshot = snapshot): Long {
        val a = s.anchor ?: return System.currentTimeMillis()
        return if (a.boot == bootCount()) a.serverMs + (SystemClock.elapsedRealtime() - a.elapsedMs)
        else System.currentTimeMillis() // rebooted since the last server sync; resync soon
    }

    /** True with a same-boot server anchor, or when there's no server at all to ask. */
    private fun clockTrusted(s: Snapshot): Boolean =
        !auth.isConfigured || s.anchor?.boot == bootCount()

    /** Write the effective plan into the settings the enforcement code already reads. */
    private suspend fun applyToSettings(base: WeeklyPlan) {
        val st = stateOf(snapshot)
        val plan = base.effective(Instant.ofEpochMilli(st.asOfMs), st.zone)
        shorts.updateShortsLimit(plan.shortsDailyLimit)
        settings.setReadingGateEnabled(plan.forceReadEnabled)
        if (!plan.forceReadEnabled) settings.setReadingGatePending(false)
        settings.setNudgeIntervalMinutes(plan.forceReadEveryMin)
        settings.setFocusBlockedPackages(plan.blockedPackages)
        goals.syncReadingGoal(plan.weeklyReadingPages)
        goals.syncQuotaGoals(plan.focusQuotaMinutes)
        appliedDate = st.today
    }

    /** First run: describe what the user already has, so the draft plan changes nothing. */
    private suspend fun draftFromSettings() = WeeklyPlan(
        forceReadEnabled = settings.readingGateEnabled.first(),
        forceReadEveryMin = settings.nudgeIntervalMinutes.first(),
        shortsDailyLimit = settings.shortsLimit.first(),
        blockedPackages = settings.focusBlockedPackages.first(),
        weeklyReadingPages = 0,
        accessibilityPenaltyEnabled = true
    )

    // ---------------------------------------------------------------- server

    // Fetch and apply under the same lock as edits, so a response can't land on top
    // of a newer local change.
    private suspend fun syncFromServer() = locked {
        runCatching {
            val serverMs = OffsetDateTime.parse(
                supabase.postgrest.rpc("server_now").decodeAs<String>()
            ).toInstant().toEpochMilli()
            val anchor = Anchor(serverMs, SystemClock.elapsedRealtime(), bootCount())
            val remote = supabase.from("weekly_plans").select().decodeList<RemoteWeeklyPlan>().firstOrNull()
            val user = auth.currentUserId()
            if (snapshot.ownerId != null && snapshot.ownerId != user) {
                // Another account's cached plan: never carry its lock or unlocks over.
                snapshot = Snapshot(false, snapshot.plan, emptyList(), null)
            }
            run {
                // A pending local change only beats the server if this install has synced
                // before; a fresh install (cleared data) always takes the server's plan.
                val keepLocal = snapshot.pendingPush && snapshot.anchor != null
                snapshot = if (remote?.plan != null && !keepLocal) {
                    // Server wins: clearing data / reinstalling must not reset a committed lock.
                    Snapshot(
                        remote.committed, remote.plan.toDomain(),
                        remote.unlock_requests.flatMap { it.toDomain() }, anchor,
                        zoneId = remote.timezone, ownerId = user,
                        lockedUntilMs = remote.locked_until?.let { OffsetDateTime.parse(it).toInstant().toEpochMilli() },
                        ceiling = remote.plan.lockCeiling?.toDomain(),
                        ceilingWeekEndMs = remote.plan.lockCeilingUntilMs
                    )
                } else {
                    // No row yet, or a local change never reached the server: keep local, push it.
                    snapshot.copy(anchor = anchor, ownerId = user)
                }
                if (snapshot.pendingPush || remote?.plan == null) {
                    if (pushToServer(snapshot)) snapshot = snapshot.copy(pendingPush = false)
                }
                saveCache(snapshot)
                publish()
                applyToSettings(snapshot.plan)
            }
        }.onFailure {
            if (it is CancellationException) throw it
            Timber.tag("WeeklyPlan").w(it, "server sync failed (offline or migration not applied)")
        }
    }

    /** True when the server now holds [s]. */
    private suspend fun pushToServer(s: Snapshot): Boolean {
        if (!auth.isConfigured || auth.sessionStatus.value !is SessionStatus.Authenticated) return false
        return runCatching {
            supabase.from("weekly_plans").upsert(
                RemoteWeeklyPlan(
                    plan = s.plan.toDto().copy(lockCeiling = s.ceiling?.toDto(), lockCeilingUntilMs = s.ceilingWeekEndMs),
                    committed = s.committed,
                    unlock_requests = s.unlocks.map { it.toDto() },
                    timezone = s.zoneId,
                    locked_until = s.lockedUntilMs?.let { Instant.ofEpochMilli(it).toString() }
                )
            )
        }.onFailure {
            if (it is CancellationException) throw it
            Timber.tag("WeeklyPlan").w(it, "push failed; kept locally")
        }.isSuccess
    }

    // ---------------------------------------------------------------- cache

    private suspend fun loadCache(): Snapshot? {
        val raw = settings.getWeeklyPlanCacheJson()
        if (raw.isBlank()) return null
        return runCatching { json.decodeFromString<CacheDto>(raw).toDomain() }.getOrNull()
    }

    private suspend fun saveCache(s: Snapshot) {
        settings.setWeeklyPlanCacheJson(json.encodeToString(CacheDto.serializer(), s.toCache()))
    }

    private fun bootCount(): Int =
        Settings.Global.getInt(context.contentResolver, Settings.Global.BOOT_COUNT, 0)

    companion object {
        private const val TICK_MS = 60_000L
        private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    }
}
