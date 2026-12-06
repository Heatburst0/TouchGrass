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

/**
 * Permanent focus loss asks media players to pause, including Premium background play.
 * [stopPlayback] takes focus briefly; [holdPaused] keeps it until [releaseHold], and
 * reports when another player takes it over for good (i.e. playback resumed).
 * One request object for both, so re-requesting never makes us lose focus to ourselves.
 */
@Singleton
class PlaybackStopper @Inject constructor(@ApplicationContext context: Context) {
    private val audioManager = context.getSystemService(AudioManager::class.java)
    private val handler = Handler(Looper.getMainLooper())
    private var holding = false
    private var onResumed: ((byMedia: Boolean) -> Unit)? = null

    private val request = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
        .setAudioAttributes(AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_MEDIA)
            .setContentType(AudioAttributes.CONTENT_TYPE_MOVIE)
            .build())
        .setOnAudioFocusChangeListener({ change -> onFocusChange(change) }, handler)
        .build()
    private val release = Runnable {
        audioManager.abandonAudioFocusRequest(request)
        Timber.tag("PlaybackStopper").d("Released playback-stopping audio focus")
    }

    private fun onFocusChange(change: Int) {
        Timber.tag("PlaybackStopper").d("Audio focus changed: %d", change)
        // Only a permanent loss means another player took over (YouTube's play requests GAIN).
        // Transient losses (alarms, assistant, voice typing, nav prompts) give focus back later.
        if (change != AudioManager.AUDIOFOCUS_LOSS) return
        val callback = if (holding) onResumed else null
        holding = false
        onResumed = null
        // A call / ringtone also takes focus; only a normal audio mode means media resumed.
        callback?.invoke(audioManager.mode == AudioManager.MODE_NORMAL)
    }

    fun stopPlayback() = onMain {
        handler.removeCallbacks(release)
        if (requestFocus() && !holding) handler.postDelayed(release, 2_500L)
    }

    /** Pause and keep media paused; [resumed] fires once if another player takes focus. */
    fun holdPaused(resumed: (byMedia: Boolean) -> Unit) = onMain {
        handler.removeCallbacks(release)
        holding = requestFocus()
        onResumed = if (holding) resumed else null
    }

    fun releaseHold() = onMain {
        if (!holding) return@onMain
        holding = false
        onResumed = null
        audioManager.abandonAudioFocusRequest(request)
        Timber.tag("PlaybackStopper").d("Released held audio focus")
    }

    private fun requestFocus(): Boolean = try {
        val result = audioManager.requestAudioFocus(request)
        Timber.tag("PlaybackStopper").i("Playback stop focus result: %d", result)
        result == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
    } catch (e: RuntimeException) {
        Timber.tag("PlaybackStopper").w(e, "Could not take audio focus")
        false
    }

    private fun onMain(block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) block() else handler.post(block)
    }
}
