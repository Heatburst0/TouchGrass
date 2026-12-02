package com.example.touchgrass.features.focus

import kotlin.math.abs

/** What the laptop-countdown notification should say. */
enum class NoticeMode { COUNTING, SKIPPING, FAILED, STARTING, QUIET }

data class CountdownNotice(val row: LaptopCountdown, val mode: NoticeMode) {
    val key: Pair<String, String> get() = row.deviceId to row.shownAt
}

/**
 * Everything the notification depends on besides the clock.
 *
 * @param screenVisible the Focus tab is in front and already shows the countdown card
 * @param skipping skips sent (from the notification or the app) and not yet confirmed
 * @param failed skips from the notification that couldn't reach the server
 */
data class NoticeInputs(
    val rows: List<LaptopCountdown>,
    val laptopSessionActive: Boolean = false,
    val screenVisible: Boolean = false,
    val skipping: Set<Pair<String, String>> = emptySet(),
    val failed: Set<Pair<String, String>> = emptySet()
)

/** Pure decisions for the phone notification mirroring a pending laptop auto-focus. */
object CountdownNoticeDecision {
    /** Same grace as [countdownText]: past this the row is left over from an offline agent. */
    const val STALE_AFTER_MS = 15_000L

    /** Server-time estimates wobble between refreshes; don't re-post for less than this. */
    const val END_JITTER_MS = 2_000L

    /** Same rule as the in-app card ([laptopQuiet]). */
    const val QUIET_AFTER_MS = 45_000L

    /**
     * The notice to show, or null to cancel it. Hidden while the Focus tab shows the
     * card itself, once a laptop auto session is running (the countdown did its job),
     * or when every row is stale. With several laptops counting down, the soonest wins.
     */
    fun decide(inputs: NoticeInputs, nowMs: Long): CountdownNotice? {
        if (inputs.laptopSessionActive || inputs.screenVisible) return null
        val row = inputs.rows
            .filter { it.endsAtMs > nowMs - STALE_AFTER_MS }
            .minByOrNull { it.endsAtMs } ?: return null
        val key = row.deviceId to row.shownAt
        val mode = when {
            row.skipRequested || key in inputs.skipping -> NoticeMode.SKIPPING
            nowMs >= row.endsAtMs -> NoticeMode.STARTING
            key in inputs.failed -> NoticeMode.FAILED
            laptopQuiet(row, nowMs) -> NoticeMode.QUIET
            else -> NoticeMode.COUNTING
        }
        return CountdownNotice(row, mode)
    }

    /** Whether the posted notification must change (post, update, or cancel). */
    fun needsRepost(posted: CountdownNotice?, next: CountdownNotice?): Boolean {
        if (posted == null || next == null) return posted != next
        val a = posted.row
        val b = next.row
        if (posted.key != next.key || posted.mode != next.mode) return true
        // "Starting now" times out by itself; reposting would revive it.
        if (next.mode == NoticeMode.STARTING) return false
        return a.label != b.label || a.focusMin != b.focusMin || a.deviceName != b.deviceName ||
            a.blockPhone != b.blockPhone || abs(a.endsAtMs - b.endsAtMs) > END_JITTER_MS
    }

    /**
     * When [notice] changes by itself (countdown reaches zero, the laptop goes quiet,
     * the row goes stale), so it's re-evaluated without waiting for a refresh.
     */
    fun nextChangeAtMs(notice: CountdownNotice, nowMs: Long): Long {
        val row = notice.row
        val quietAt = if (row.aliveAtMs == Long.MAX_VALUE) Long.MAX_VALUE else row.aliveAtMs + QUIET_AFTER_MS + 1
        return listOf(row.endsAtMs, quietAt, staleAtMs(notice)).filter { it > nowMs }.minOrNull() ?: staleAtMs(notice)
    }

    /** When [notice] goes stale by itself, so it's cancelled without waiting for a refresh. */
    fun staleAtMs(notice: CountdownNotice): Long = notice.row.endsAtMs + STALE_AFTER_MS

    /** "Thesis · 50 min focus · locks this phone too". */
    fun summary(row: LaptopCountdown): String =
        listOfNotNull(
            row.label.ifBlank { null },
            row.focusMin.takeIf { it > 0 }?.let { "$it min focus" },
            "locks this phone too".takeIf { row.blockPhone }
        ).joinToString(" · ")

    /** Notification body lines (first line is the collapsed text). */
    fun body(notice: CountdownNotice): List<String> = when (notice.mode) {
        NoticeMode.COUNTING -> listOf(summary(notice.row), SKIP_EXPLAINER)
        NoticeMode.SKIPPING -> listOf("Skipping…")
        NoticeMode.FAILED -> listOf("Couldn't reach your laptop. Check your connection, or press Skip on the laptop.")
        NoticeMode.STARTING -> listOf("Starting focus now…", summary(notice.row))
        NoticeMode.QUIET -> listOf("Laptop not responding — the countdown may not start", summary(notice.row))
    }.filter { it.isNotBlank() }

    /** Live chronometer only while the countdown is believed to be running. */
    fun showsChronometer(mode: NoticeMode): Boolean =
        mode == NoticeMode.COUNTING || mode == NoticeMode.SKIPPING || mode == NoticeMode.FAILED

    /** Skip while it can still matter; a quiet laptop applies it when it's back. */
    fun offersSkip(mode: NoticeMode): Boolean =
        mode == NoticeMode.COUNTING || mode == NoticeMode.FAILED || mode == NoticeMode.QUIET

    const val SKIP_EXPLAINER = "Skipping pauses auto-focus until a 15-min break."
}
