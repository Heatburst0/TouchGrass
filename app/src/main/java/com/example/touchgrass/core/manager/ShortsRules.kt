package com.example.touchgrass.core.manager

/** Day-scoped reminder and repeat-attempt rules, independent of Android. */
object ShortsRules {
    const val BAN_DURATION_MS = 30 * 60_000L
    val YOUTUBE_PACKAGES = setOf("com.google.android.youtube")

    fun shouldWarn(remaining: Int, threshold: Int, alreadyWarnedToday: Boolean, testMode: Boolean = false): Boolean =
        !testMode && threshold in 1..10 && remaining == threshold && !alreadyWarnedToday

    enum class BanDecision { NONE, KICK, START_BAN, BLOCK_BAN }

    fun banDecision(
        overLimit: Boolean,
        kickedOutToday: Boolean,
        now: Long,
        banUntil: Long,
        testMode: Boolean = false,
        awaitingExit: Boolean = false
    ): BanDecision = when {
        testMode -> BanDecision.NONE
        now < banUntil -> BanDecision.BLOCK_BAN
        !overLimit || awaitingExit -> BanDecision.NONE
        kickedOutToday -> BanDecision.START_BAN
        else -> BanDecision.KICK
    }

    fun banRemaining(now: Long, banUntil: Long): String {
        val seconds = ((banUntil - now).coerceAtLeast(0L) + 999L) / 1000L
        return "${(seconds / 60).toString().padStart(2, '0')}:${(seconds % 60).toString().padStart(2, '0')}"
    }
}
