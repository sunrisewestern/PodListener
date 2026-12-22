package com.podlistener.ui.common

import androidx.core.text.HtmlCompat
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

object Format {
    private val sameYear = DateTimeFormatter.ofPattern("MMM d", Locale.getDefault())
    private val otherYear = DateTimeFormatter.ofPattern("MMM d, yyyy", Locale.getDefault())

    /** "1:02:03" or "45:07"; empty when unknown. */
    fun duration(ms: Long): String {
        if (ms <= 0) return ""
        val total = ms / 1000
        val h = total / 3600
        val m = (total % 3600) / 60
        val s = total % 60
        return if (h > 0) "%d:%02d:%02d".format(h, m, s) else "%d:%02d".format(m, s)
    }

    /** Like [duration] but "0:00" for zero, for player clocks. */
    fun clock(ms: Long): String = duration(ms).ifEmpty { "0:00" }

    /** "12 h 30 min", "3 h", "45 min"; "Under 1 min" for less than a minute. */
    fun hoursAndMinutes(ms: Long): String {
        val minutes = ms / 60_000
        val h = minutes / 60
        val m = minutes % 60
        return when {
            minutes < 1 -> "Under 1 min"
            h == 0L -> "$m min"
            m == 0L -> "$h h"
            else -> "$h h $m min"
        }
    }

    /** "1.5×", "1×", "0.75×" */
    fun speed(speed: Float): String {
        val text = if (speed == speed.toInt().toFloat()) speed.toInt().toString() else speed.toString()
        return "$text×"
    }

    fun date(epochMs: Long?, zone: ZoneId = ZoneId.systemDefault(), now: Instant = Instant.now()): String {
        if (epochMs == null) return ""
        val date = Instant.ofEpochMilli(epochMs).atZone(zone).toLocalDate()
        val thisYear = now.atZone(zone).year
        return date.format(if (date.year == thisYear) sameYear else otherYear)
    }

    /** Show notes are HTML; lists and previews want plain text. */
    fun plainText(html: String?): String {
        if (html.isNullOrBlank()) return ""
        return HtmlCompat.fromHtml(html, HtmlCompat.FROM_HTML_MODE_COMPACT)
            .toString()
            .replace('￼', ' ') // object replacement chars left by <img>
            .replace(Regex("[ \\t\\x0B\\f\\r]+"), " ")
            .replace(Regex("\\n\\s*\\n+"), "\n\n")
            .trim()
    }
}
