package com.podlistener.ui.common

/** Finds "12:34" / "1:02:03" timestamps in show notes, so they can link to that point in the episode. */
object Timestamps {
    private val pattern = Regex("""(?<![\d:])(?:(\d{1,2}):)?(\d{1,2}):(\d{2})(?![\d:])""")

    data class Match(val range: IntRange, val positionMs: Long)

    /** Only timestamps inside the episode (when its duration is known) count. */
    fun find(text: String, durationMs: Long): List<Match> = pattern.findAll(text).mapNotNull { m ->
        val hours = m.groupValues[1].toLongOrNull() ?: 0
        val minutes = m.groupValues[2].toLong()
        val seconds = m.groupValues[3].toLong()
        if (seconds >= 60 || (m.groupValues[1].isNotEmpty() && minutes >= 60)) return@mapNotNull null
        val ms = ((hours * 60 + minutes) * 60 + seconds) * 1_000
        if (durationMs > 0 && ms >= durationMs) null else Match(m.range, ms)
    }.toList()
}
