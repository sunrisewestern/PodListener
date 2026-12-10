package com.podlistener.captions

import kotlin.math.exp
import kotlin.math.sqrt

/**
 * Decides when to end a recognition session during long stretches of speech.
 *
 * The recognizer finalizes text when it hears the end of an utterance. Two people talking over
 * each other, or a music bed under the voices, can keep an utterance going for minutes. If no text
 * at all has come [SOFT_MS] after the last final, the session ends at the next quiet moment (a gap
 * between words), and after [HARD_MS] regardless; closing the stream makes the recognizer finalize
 * what it heard. Once partial text is streaming the limits are longer ([PARTIAL_SOFT_MS],
 * [PARTIAL_HARD_MS]): words are on screen, and the cut only keeps lines from growing too long.
 *
 * Limits are wall-clock time, not audio written: when queued audio is fed faster than real time,
 * the recognizer still gets the same time to answer before a cut. Nothing is cut before
 * [MIN_AUDIO_MS] of audio, or while there's only silence.
 *
 * Pure and synchronized: the writer thread feeds audio, the collector reports text. Times come in
 * as arguments so tests don't need a clock.
 */
class CaptionSegmenter(private val sampleRate: Int = CaptionAudioTap.SAMPLE_RATE) {
    private var samplesSinceFinal = 0L
    private var sinceMs: Long? = null
    private var partialSeen = false
    /** The text runs on with no punctuation: lines break at pauses instead. */
    private var unpunctuated = false
    private var heardSpeech = false
    /** Typical loudness of what's playing (RMS, 0..1), or 0 before any. */
    private var level = 0.0

    /** Audio written since the last final text (or the session start). */
    @get:Synchronized val audioSinceFinalMs: Long get() = samplesSinceFinal * 1_000 / sampleRate

    @Synchronized fun onPartial(text: String) {
        if (text.isNotBlank()) {
            partialSeen = true
            // Each time: a recognizer may add the commas to a later hypothesis of the same words.
            unpunctuated = isUnpunctuatedChinese(text)
        }
    }

    @Synchronized fun onFinal(nowMs: Long) {
        samplesSinceFinal = 0
        sinceMs = nowMs
        partialSeen = false
        unpunctuated = false
        heardSpeech = false
    }

    /** Called after each chunk is written, at [nowMs]. True means: end the session now. */
    @Synchronized fun onAudio(samples: ShortArray, nowMs: Long): Boolean {
        if (samples.isEmpty()) return false
        val chunkSeconds = samples.size.toDouble() / sampleRate
        if (sinceMs == null) sinceMs = nowMs - (chunkSeconds * 1_000).toLong()
        samplesSinceFinal += samples.size

        var sumSquares = 0.0
        for (sample in samples) sumSquares += sample.toDouble() * sample
        val rms = sqrt(sumSquares / samples.size) / 32_768
        val quiet = rms < QUIET_FLOOR || (level > 0 && rms < level * QUIET_RATIO)
        if (!quiet) heardSpeech = true
        if (rms >= QUIET_FLOOR) {
            // Follows the speaker up and down (a louder host doesn't make a quieter guest "quiet").
            level = if (level == 0.0) rms else level + (rms - level) * (1 - exp(-chunkSeconds / LEVEL_SECONDS))
        }

        if (!heardSpeech || audioSinceFinalMs < MIN_AUDIO_MS) return false
        val waited = nowMs - (sinceMs ?: nowMs)
        val soft = when {
            unpunctuated -> UNPUNCTUATED_SOFT_MS
            partialSeen -> PARTIAL_SOFT_MS
            else -> SOFT_MS
        }
        val hard = when {
            unpunctuated -> UNPUNCTUATED_HARD_MS
            partialSeen -> PARTIAL_HARD_MS
            else -> HARD_MS
        }
        return waited >= hard || (waited >= soft && quiet)
    }

    companion object {
        const val SOFT_MS = 3_000L
        const val HARD_MS = 6_000L
        const val PARTIAL_SOFT_MS = 15_000L
        const val PARTIAL_HARD_MS = 25_000L
        /** Unpunctuated Chinese: a line per pause, about a phrase or two. */
        const val UNPUNCTUATED_SOFT_MS = 5_000L
        const val UNPUNCTUATED_HARD_MS = 12_000L
        /** Chinese characters in a partial with no punctuation that mark it unpunctuated. */
        const val UNPUNCTUATED_CHARS = 24
        const val PUNCTUATION = ",.?!;:，。？！；：、"

        /**
         * Chinese long enough to have punctuation, with none: a recognizer that leaves it out
         * (Google's online Cantonese). The "." in "3.5" or ":" in "10:30" isn't punctuation.
         */
        fun isUnpunctuatedChinese(text: String): Boolean {
            // Code points: Cantonese characters such as 𨋢 are outside the 16-bit range.
            val han = text.codePoints().filter { Character.UnicodeScript.of(it) == Character.UnicodeScript.HAN }.count()
            if (han < UNPUNCTUATED_CHARS) return false
            return text.indices.none { i ->
                val char = text[i]
                val inNumber = char in ".,:" && text.getOrNull(i - 1)?.isDigit() == true && text.getOrNull(i + 1)?.isDigit() == true
                char in PUNCTUATION && !inNumber
            }
        }
        const val MIN_AUDIO_MS = 1_500L
        /** A chunk at under a third of the usual level is a gap between words. */
        const val QUIET_RATIO = 0.35
        /** About -50 dBFS: silence whatever the speech level. */
        const val QUIET_FLOOR = 0.0032
        private const val LEVEL_SECONDS = 2.0
    }
}
