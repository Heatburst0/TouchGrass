package com.example.touchgrass.features.focus

import java.time.DayOfWeek
import java.time.Instant
import java.time.ZoneId

data class LaptopCountdown(
    val deviceId: String,
    val shownAt: String,
    val endsAtMs: Long,
    val label: String,
    val focusMin: Int,
    val skipRequested: Boolean = false,
    val aliveAtMs: Long = Long.MAX_VALUE,
    val deviceName: String? = null,
    val blockPhone: Boolean = false
)

/** Null hides expired rows, including countdowns left behind by an offline agent. */
fun countdownText(row: LaptopCountdown, nowMs: Long): String? {
    if (row.endsAtMs <= nowMs - 15_000) return null
    val seconds = ((row.endsAtMs - nowMs + 999) / 1000).coerceAtLeast(0)
    return if (seconds == 0L) "starting…" else "in ${seconds / 60}:${(seconds % 60).toString().padStart(2, '0')}"
}

fun laptopQuiet(row: LaptopCountdown, nowMs: Long): Boolean =
    row.aliveAtMs != Long.MAX_VALUE && nowMs - row.aliveAtMs > CountdownNoticeDecision.QUIET_AFTER_MS

fun countdownDescription(row: LaptopCountdown, nowMs: Long): String {
    val seconds = ((row.endsAtMs - nowMs + 999) / 1000).coerceAtLeast(0)
    if (seconds == 0L) return "Starting focus"
    val minutes = seconds / 60
    val rest = seconds % 60
    return "Starts in " + listOfNotNull(
        minutes.takeIf { it > 0 }?.let { "$it minute${if (it == 1L) "" else "s"}" },
        rest.takeIf { it > 0 }?.let { "$it second${if (it == 1L) "" else "s"}" }
    ).joinToString(" ")
}

data class AutoFocusEvent(val kind: String, val at: Instant)
data class AutoFocusWeek(val kept: Int = 0, val skipped: Int = 0)

fun autoFocusWeekStart(now: Instant, zone: ZoneId): Instant =
    now.atZone(zone).toLocalDate().with(DayOfWeek.MONDAY).atStartOfDay(zone).toInstant()

fun aggregateAutoFocusWeek(events: List<AutoFocusEvent>, now: Instant, zone: ZoneId): AutoFocusWeek {
    val start = autoFocusWeekStart(now, zone)
    val end = start.atZone(zone).plusWeeks(1).toInstant()
    val week = events.filter { !it.at.isBefore(start) && it.at.isBefore(end) }
    return AutoFocusWeek(
        kept = week.count { it.kind == "auto_started" || it.kind == "started_now" },
        skipped = week.count { it.kind == "skipped" }
    )
}
