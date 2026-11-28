package com.example.touchgrass.core.remote

import com.example.touchgrass.core.sync.DeviceIdentity
import com.example.touchgrass.di.ApplicationScope
import io.github.jan.supabase.SupabaseClient
import io.github.jan.supabase.postgrest.from
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import kotlinx.serialization.Serializable
import timber.log.Timber
import java.time.Instant
import javax.inject.Inject
import javax.inject.Singleton

@Serializable
private data class ActiveClear(val active: Boolean)

/**
 * The live "start this session everywhere" broadcast. When the phone starts a
 * session with sync-to-laptop on, it upserts the account's single active_sessions
 * row; the laptop agent's run loop joins it. Cleared (active=false) on end so a
 * later device doesn't join a stale session.
 */
@Singleton
class ActiveSessionRepository @Inject constructor(
    private val supabase: SupabaseClient,
    private val auth: AuthRepository,
    private val deviceIdentity: DeviceIdentity,
    @ApplicationScope private val scope: CoroutineScope
) {
    // Starting/broadcasting lives in FocusSessionBroadcast, which writes the exact
    // session start that clear() matches on.

    fun clear(startAt: Long) {
        if (!auth.isConfigured) return
        scope.launch {
            runCatching {
                supabase.from("active_sessions").update(ActiveClear(false)) {
                    filter { activeSessionClearFilters(startAt).forEach { (column, value) -> eq(column, value) } }
                }
            }
                .onFailure { Timber.tag("Sync").w(it, "active session clear failed") }
        }
    }
}

/** Exact start identity prevents a delayed clear from touching a replacement session. */
internal fun activeSessionClearFilters(startAt: Long): Map<String, String> =
    mapOf("started_at" to Instant.ofEpochMilli(startAt).toString())
