package com.example.touchgrass.features.focus

import kotlin.math.abs

/** What the laptop-countdown notification should say. */
enum class NoticeMode { COUNTING, SKIPPING, FAILED }

data class CountdownNotice(val row: LaptopCountdown, val mode: NoticeMode) {
    val key: Pair<String, String> get() = row.deviceId to row.shownAt
}

/** Pure decisions for the phone notification mirroring a pending laptop auto-focus. */
object CountdownNoticeDecision {
    /** Same grace as [countdownText]: past this the row is left over from an offline agent. */
    const val STALE_AFTER_MS = 15_000L

    /** Server-time estimates wobble between refreshes; don't re-post for less than this. */
    const val END_JITTER_MS = 2_000L

    /**
     * The notice to show, or null to cancel it. Hidden once a laptop auto session is
     * running (the countdown did its job) or every row is stale. With several laptops
     * counting down, the one ending soonest wins.
     *
     * @param skipping skips sent from the notification and not yet confirmed
     * @param failed skips from the notification that couldn't reach the server
     */
    fun decide(
        rows: List<LaptopCountdown>,
        laptopSessionActive: Boolean,
        nowMs: Long,
        skipping: Set<Pair<String, String>>,
        failed: Set<Pair<String, String>>
    ): CountdownNotice? {
        if (laptopSessionActive) return null
        val row = rows
            .filter { it.endsAtMs > nowMs - STALE_AFTER_MS }
            .minByOrNull { it.endsAtMs } ?: return null
        val key = row.deviceId to row.shownAt
        val mode = when {
            row.skipRequested || key in skipping -> NoticeMode.SKIPPING
            key in failed -> NoticeMode.FAILED
            else -> NoticeMode.COUNTING
        }
        return CountdownNotice(row, mode)
    }

    /** Whether the posted notification must change (post, update, or cancel). */
    fun needsRepost(posted: CountdownNotice?, next: CountdownNotice?): Boolean {
        if (posted == null || next == null) return posted != next
        val a = posted.row
        val b = next.row
        return posted.key != next.key || posted.mode != next.mode || a.label != b.label ||
            a.focusMin != b.focusMin || a.deviceName != b.deviceName ||
            abs(a.endsAtMs - b.endsAtMs) > END_JITTER_MS
    }

    /** When [notice] goes stale by itself, so it's cancelled without waiting for a refresh. */
    fun staleAtMs(notice: CountdownNotice): Long = notice.row.endsAtMs + STALE_AFTER_MS
}
