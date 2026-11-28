package com.example.touchgrass.features.focus

import com.example.touchgrass.core.remote.AuthRepository
import com.example.touchgrass.core.sync.DeviceIdentity
import io.github.jan.supabase.SupabaseClient
import io.github.jan.supabase.postgrest.from
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import timber.log.Timber
import java.time.Instant
import javax.inject.Inject
import javax.inject.Singleton

@Serializable
private data class FocusBroadcastRow(
    val active: Boolean,
    val started_at: String,
    val origin_device_id: String,
    val config: JsonObject
)

/** Uses the local session's exact start token so remote endings can identify it. */
@Singleton
class FocusSessionBroadcast @Inject constructor(
    private val supabase: SupabaseClient,
    private val auth: AuthRepository,
    private val deviceIdentity: DeviceIdentity
) {
    suspend fun publish(config: FocusConfig, blockSites: Boolean, startAt: Long) {
        if (!auth.isConfigured) return
        try {
            val device = deviceIdentity.current()
            supabase.from("active_sessions").upsert(
                FocusBroadcastRow(true, Instant.ofEpochMilli(startAt).toString(), device.id, buildJsonObject {
                    put("focusBlockMin", config.focusBlockMin)
                    put("breakMin", config.breakMin)
                    put("cycles", config.cycles)
                    put("blockSites", blockSites)
                    put("strict", config.strict)
                })
            )
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            Timber.tag("Focus").w(e, "active session broadcast failed")
        }
    }
}
