package com.example.touchgrass.features.focus.ui

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import com.example.touchgrass.core.notifications.NotifChannel
import com.example.touchgrass.ui.theme.GrassGreen
import com.example.touchgrass.ui.theme.TextSecondary

/**
 * One line under "Automatic focus" when laptop-countdown notifications can't appear
 * (permission denied, app notifications off, or the channel blocked). [onChanged]
 * re-checks after the permission dialog; settings changes are re-checked on resume.
 */
@Composable
internal fun CountdownNotificationsPrompt(onChanged: () -> Unit) {
    val context = LocalContext.current
    val request = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        // Denied for good: the dialog no longer shows, so settings is the only way.
        if (!granted) openNotificationSettings(context)
        onChanged()
    }
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Text(
            "Turn on notifications to see laptop countdowns and skip them without opening the app",
            color = TextSecondary,
            fontSize = 13.sp,
            modifier = Modifier.weight(1f)
        )
        TextButton(onClick = {
            if (needsRuntimePermission(context)) request.launch(Manifest.permission.POST_NOTIFICATIONS)
            else openNotificationSettings(context)
        }) {
            Text("Turn on", color = GrassGreen)
        }
    }
}

private fun needsRuntimePermission(context: Context): Boolean =
    Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
        ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) !=
        PackageManager.PERMISSION_GRANTED

/** The auto-focus channel's settings when only it is blocked, else the app's notification settings. */
private fun openNotificationSettings(context: Context) {
    val appOn = NotificationManagerCompat.from(context).areNotificationsEnabled() && !needsRuntimePermission(context)
    val intent = if (appOn) {
        Intent(Settings.ACTION_CHANNEL_NOTIFICATION_SETTINGS)
            .putExtra(Settings.EXTRA_CHANNEL_ID, NotifChannel.AUTOFOCUS.id)
    } else {
        Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
    }
    runCatching {
        context.startActivity(intent.putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName))
    }
}
