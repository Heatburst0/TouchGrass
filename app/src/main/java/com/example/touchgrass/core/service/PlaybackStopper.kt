package com.example.touchgrass.core.service

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.Handler
import android.os.Looper
import dagger.hilt.android.qualifiers.ApplicationContext
import timber.log.Timber
import javax.inject.Inject
import javax.inject.Singleton

/** Permanent focus loss asks media players to pause, including Premium background play. */
@Singleton
class PlaybackStopper @Inject constructor(@ApplicationContext context: Context) {
    private val audioManager = context.getSystemService(AudioManager::class.java)
    private val handler = Handler(Looper.getMainLooper())
    private val request = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
        .setAudioAttributes(AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_MEDIA)
            .setContentType(AudioAttributes.CONTENT_TYPE_MOVIE)
            .build())
        .setOnAudioFocusChangeListener { change ->
            Timber.tag("PlaybackStopper").d("Audio focus changed: %d", change)
        }
        .build()
    private val release = Runnable {
        audioManager.abandonAudioFocusRequest(request)
        Timber.tag("PlaybackStopper").d("Released playback-stopping audio focus")
    }

    fun stopPlayback() {
        val stop = Runnable {
            handler.removeCallbacks(release)
            try {
                val result = audioManager.requestAudioFocus(request)
                Timber.tag("PlaybackStopper").i("Playback stop focus result: %d", result)
                handler.postDelayed(release, 2_500L)
            } catch (e: RuntimeException) {
                Timber.tag("PlaybackStopper").w(e, "Could not take audio focus")
            }
        }
        if (Looper.myLooper() == Looper.getMainLooper()) stop.run() else handler.post(stop)
    }
}
