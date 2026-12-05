package com.podlistener.metronome

import kotlin.math.PI
import kotlin.math.exp
import kotlin.math.roundToInt
import kotlin.math.sin

/** The sound of the running metronome, as 16-bit mono PCM. Pure functions, so they can be unit-tested. */
object ClickTrack {
    const val CLICK_MS = 30
    private const val CLICK_HZ = 1_600.0

    /** Frames from one click to the next at [bpm], rounded to the nearest frame. */
    fun framesPerBeat(bpm: Int, sampleRate: Int): Int =
        (sampleRate * 60.0 / bpm.coerceIn(Metronome.MIN_BPM, Metronome.MAX_BPM)).roundToInt()

    /** A short, bright tick (a decaying sine), loud enough to hear over speech. */
    fun click(sampleRate: Int): ShortArray {
        val frames = sampleRate * CLICK_MS / 1_000
        return ShortArray(frames) { i ->
            val t = i.toDouble() / sampleRate
            // Fast attack over the first millisecond, then an exponential decay.
            val attack = (i / (sampleRate / 1_000.0)).coerceAtMost(1.0)
            val envelope = attack * exp(-t * 160)
            (sin(2 * PI * CLICK_HZ * t) * envelope * Short.MAX_VALUE * 0.9).roundToInt().toShort()
        }
    }

    /**
     * Fills the first [count] frames of [out] with the beat from [offset] frames in: the click,
     * then silence.
     */
    fun fill(out: ShortArray, count: Int, offset: Int, click: ShortArray) {
        for (i in 0 until count) {
            val pos = offset + i
            out[i] = if (pos < click.size) click[pos] else 0
        }
    }
}
