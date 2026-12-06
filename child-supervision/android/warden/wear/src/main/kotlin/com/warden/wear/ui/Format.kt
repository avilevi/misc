package com.warden.wear.ui

internal fun formatClock(startedAt: Long, now: Long): String {
    if (startedAt == 0L) return "00:00"
    val elapsed = ((now - startedAt) / 1000).toInt().coerceAtLeast(0)
    return formatDuration(elapsed)
}

internal fun formatDuration(seconds: Int): String {
    val safe = seconds.coerceAtLeast(0)
    return "%02d:%02d".format(safe / 60, safe % 60)
}
