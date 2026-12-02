package com.example.touchgrass.features.focus

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import dagger.hilt.android.AndroidEntryPoint
import javax.inject.Inject

/** "Skip" on the laptop-countdown notification: asks the laptop to skip this auto-focus. */
@AndroidEntryPoint
class CountdownSkipReceiver : BroadcastReceiver() {

    @Inject
    lateinit var countdownNotifier: LaptopCountdownNotifier

    override fun onReceive(context: Context, intent: Intent) {
        val deviceId = intent.getStringExtra(EXTRA_DEVICE) ?: return
        val shownAt = intent.getStringExtra(EXTRA_SHOWN_AT) ?: return
        val pending = goAsync()
        countdownNotifier.skipFromNotification(deviceId, shownAt) { pending.finish() }
    }

    companion object {
        const val EXTRA_DEVICE = "device_id"
        const val EXTRA_SHOWN_AT = "shown_at"
    }
}
