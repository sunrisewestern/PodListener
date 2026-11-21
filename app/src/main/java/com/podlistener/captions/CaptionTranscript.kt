package com.podlistener.captions

/** One finished caption line. [positionMs] is roughly where in the episode it was spoken. */
data class CaptionLine(val text: String, val positionMs: Long?)

/**
 * Lines and the in-progress hypothesis for the episode being captioned. Pure, so the merge rules
 * are unit-testable without ML Kit.
 *
 * Positions are estimates: the player position when the first partial of an utterance arrived,
 * minus [RECOGNITION_LAG_MS]. Good enough to tap a line and hear it again, not for word sync.
 */
data class CaptionTranscript(
    val lines: List<CaptionLine> = emptyList(),
    val partial: String = "",
    private val utteranceStartMs: Long? = null,
) {
    fun onPartial(text: String, playerPositionMs: Long?): CaptionTranscript {
        val start = utteranceStartMs ?: playerPositionMs?.let { (it - RECOGNITION_LAG_MS).coerceAtLeast(0) }
        return copy(partial = text.trim(), utteranceStartMs = start)
    }

    fun onFinal(text: String, playerPositionMs: Long?): CaptionTranscript {
        val clean = text.trim()
        val start = utteranceStartMs ?: playerPositionMs?.let { (it - RECOGNITION_LAG_MS).coerceAtLeast(0) }
        val next = if (clean.isEmpty()) lines else (lines + CaptionLine(clean, start)).takeLast(MAX_LINES)
        return CaptionTranscript(lines = next)
    }

    /** A seek or session end: drop the unfinished hypothesis, keep the lines. */
    fun endUtterance(): CaptionTranscript = CaptionTranscript(lines = lines)

    companion object {
        const val RECOGNITION_LAG_MS = 1_500L
        const val MAX_LINES = 1_000
    }
}
