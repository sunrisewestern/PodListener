package com.podlistener.wear.ui

import java.text.DateFormat
import java.util.Date

/** "1:02:03" or "2:03". */
fun formatClock(ms: Long): String {
    val total = (ms / 1000).coerceAtLeast(0)
    val h = total / 3600
    val m = (total % 3600) / 60
    val s = total % 60
    return if (h > 0) "%d:%02d:%02d".format(h, m, s) else "%d:%02d".format(m, s)
}

/** "45 min left", "1 h 5 min", or "" when the duration is unknown. */
fun formatRemaining(durationMs: Long, positionMs: Long): String {
    if (durationMs <= 0) return ""
    val minutes = ((durationMs - positionMs).coerceAtLeast(0) + 59_999) / 60_000
    val text = if (minutes >= 60) "${minutes / 60} h ${minutes % 60} min" else "$minutes min"
    return if (positionMs > 0) "$text left" else text
}

fun formatDate(epochMs: Long?): String =
    epochMs?.let { DateFormat.getDateInstance(DateFormat.MEDIUM).format(Date(it)) }.orEmpty()
