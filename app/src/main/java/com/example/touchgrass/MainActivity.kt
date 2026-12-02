package com.example.touchgrass

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import com.example.touchgrass.core.goals.GoalEngine
import com.example.touchgrass.core.remote.AuthRepository
import com.example.touchgrass.core.remote.DeviceRegistrar
import com.example.touchgrass.presentation.navigation.RouteRequest
import com.example.touchgrass.presentation.navigation.TouchGrassAppRoot
import com.example.touchgrass.ui.theme.TouchGrassTheme
import dagger.hilt.android.AndroidEntryPoint
import io.github.jan.supabase.SupabaseClient
import io.github.jan.supabase.auth.handleDeeplinks
import kotlinx.coroutines.launch
import javax.inject.Inject

@AndroidEntryPoint
class MainActivity : ComponentActivity() {

    @Inject
    lateinit var goalEngine: GoalEngine

    @Inject
    lateinit var supabase: SupabaseClient

    @Inject
    lateinit var authRepository: AuthRepository

    // Injecting starts the sign-in → device-registration observer.
    @Inject
    lateinit var deviceRegistrar: DeviceRegistrar

    // Injecting starts cross-device sync (focus sessions push/pull + realtime).
    @Inject
    lateinit var syncManager: com.example.touchgrass.core.remote.SyncManager

    // Injecting starts recurring-schedule sync + arms the auto-start alarm.
    @Inject
    lateinit var focusScheduleRepository: com.example.touchgrass.features.focus.FocusScheduleRepository

    /** A fresh request per intent, so tapping the same notification twice still navigates. */
    private var routeRequest by mutableStateOf<RouteRequest?>(null)

    private val requestNotifications =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { /* result ignored */ }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        maybeRequestNotificationPermission()
        // Complete a magic-link sign-in if we were opened via touchgrass://auth-callback.
        if (authRepository.isConfigured) supabase.handleDeeplinks(intent)
        // Only on a fresh start: a rotation must not pull the user back to the deep link.
        if (savedInstanceState == null) routeRequest = intent.getStringExtra(EXTRA_START_ROUTE)?.let(::RouteRequest)
        setContent {
            TouchGrassTheme {
                TouchGrassAppRoot(routeRequest = routeRequest)
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (authRepository.isConfigured) supabase.handleDeeplinks(intent)
        // singleTop: a notification tapped while the app is open arrives here, not in onCreate.
        intent.getStringExtra(EXTRA_START_ROUTE)?.let { routeRequest = RouteRequest(it) }
    }

    override fun onResume() {
        super.onResume()
        // If the system flipped our service off and we hold WRITE_SECURE_SETTINGS
        // (adb grant), silently flip it back on.
        tryForceEnableAccessibility(this)
        // Settle anything that elapsed while we were away — one-shot deadlines and
        // recurring-goal period boundaries — so it's current the instant you open.
        lifecycleScope.launch {
            goalEngine.settleOverdue()
            goalEngine.settleRecurring()
        }
    }

    /** Android 13+ needs a runtime grant to post notifications; ask once. */
    private fun maybeRequestNotificationPermission() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
            != PackageManager.PERMISSION_GRANTED
        ) {
            requestNotifications.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }

    companion object {
        const val EXTRA_START_ROUTE = "start_route"

        /** Opens the app on [route] (e.g. "focus"), whether or not it is already running. */
        fun routeIntent(context: android.content.Context, route: String): Intent =
            Intent(context, MainActivity::class.java)
                .putExtra(EXTRA_START_ROUTE, route)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
    }
}
