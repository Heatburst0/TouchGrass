package com.example.touchgrass.core.manager

/** Day-scoped reminder and over-limit ladder rules, independent of Android. */
object ShortsRules {
    const val BAN_DURATION_MS = 30 * 60_000L

    /**
     * After the over-limit Shorts player is (re)paused, focus losses and new Shorts inside
     * this window are YouTube autoplaying / re-reading the screen, not the user.
     */
    const val INTENT_ARM_MS = 4_000L
    val YOUTUBE_PACKAGES = setOf("com.google.android.youtube")

    fun shouldWarn(remaining: Int, threshold: Int, alreadyWarnedToday: Boolean, testMode: Boolean = false): Boolean =
        !testMode && threshold in 1..10 && remaining == threshold && !alreadyWarnedToday

    /** LANDING = Shorts shown over the limit; INTENT = the user pressed play / swiped anyway. */
    enum class LadderEvent { LANDING, INTENT }

    enum class LadderOutcome { NONE, OFFER, IMPULSE_UNLOCK, START_BAN, BLOCK_BAN }

    /**
     * Over the daily limit: landing only ever offers a choice (no charge, no timer). The
     * first intent of the day buys an impulse unlock if affordable; any other intent
     * locks all of YouTube. An active ban blocks and is never extended.
     */
    fun ladderDecision(
        overLimit: Boolean,
        impulseUsedToday: Boolean,
        canAffordImpulse: Boolean,
        banUntil: Long,
        now: Long,
        event: LadderEvent,
        testMode: Boolean = false
    ): LadderOutcome = when {
        testMode -> LadderOutcome.NONE
        now < banUntil -> LadderOutcome.BLOCK_BAN
        !overLimit -> LadderOutcome.NONE
        event == LadderEvent.LANDING -> LadderOutcome.OFFER
        !impulseUsedToday && canAffordImpulse -> LadderOutcome.IMPULSE_UNLOCK
        else -> LadderOutcome.START_BAN
    }

    /**
     * Intent only counts once the pause has held for [INTENT_ARM_MS] AND the user touched
     * YouTube since it started (play and swipe are touches; autoplay is not). 0 = never.
     */
    fun intentArmed(now: Long, holdSince: Long, lastTouchAt: Long): Boolean =
        holdSince > 0L && lastTouchAt >= holdSince && now - holdSince >= INTENT_ARM_MS

    fun banRemaining(now: Long, banUntil: Long): String {
        val seconds = ((banUntil - now).coerceAtLeast(0L) + 999L) / 1000L
        return "${(seconds / 60).toString().padStart(2, '0')}:${(seconds % 60).toString().padStart(2, '0')}"
    }
}
