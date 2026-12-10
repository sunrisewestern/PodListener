package com.podlistener.playback

import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.audio.BaseAudioProcessor
import androidx.media3.common.util.UnstableApi
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sqrt

/**
 * Evens out loudness between and within episodes: quiet shows and quiet guests get louder, loud
 * ones get quieter. A slow automatic gain control on 16-bit PCM:
 *
 * - The level is a running mean square of 10 ms blocks; it rises fast (a loud voice is turned
 *   down within a fraction of a second) and falls slowly (quieter syllables don't pump).
 * - Blocks quieter than [GATE] are silence or room noise: they don't move the level, so a pause
 *   never makes the gain climb and hiss come up.
 * - The gain aims the level at [TARGET_RMS], stays within [MIN_GAIN]..[MAX_GAIN] and moves at most
 *   [MAX_STEP] per block, ramped sample by sample, so switching on or off fades in under a second.
 * - A limiter keeps peaks under [CEILING]: it cuts in at once for the block that would clip and
 *   lets go over [LIMITER_RELEASE_SECONDS], so a plosive doesn't make the gain jump around.
 *
 * Off, with the gain back at 1, audio passes through untouched. Pure Kotlin on ByteBuffers, so it's
 * unit-tested without a player; [VolumeNormalizerProcessor] puts it in Media3's chain.
 */
class VolumeNormalizer {
    @Volatile var enabled = false

    /** Set from any thread; applied at the audio thread's next flush (the new episode starting). */
    private val resetRequested = AtomicBoolean(false)

    private var channels = 1
    private var sampleRate = 16_000
    private var blockFrames = 160
    /** Mean square of the speech so far (0..1 full scale), or null before the first non-silent block. */
    private var level: Double? = null
    private var gain = 1.0
    private var limiter = 1.0

    /** Current gain (without the limiter), for tests. */
    val currentGain: Double get() = gain

    fun configure(sampleRate: Int, channelCount: Int) {
        channels = channelCount.coerceAtLeast(1)
        this.sampleRate = sampleRate.coerceAtLeast(1)
        blockFrames = (this.sampleRate / 100).coerceAtLeast(1)
    }

    /**
     * A new episode: measure its level afresh. The gain keeps its value and moves from there at
     * the usual rate, so the change is a fade, not a jump. A seek within an episode keeps the level.
     */
    fun requestReset() {
        resetRequested.set(true)
    }

    /** The stream was flushed (seek or new item): apply a pending [requestReset]. Audio thread only. */
    fun onFlush() {
        if (resetRequested.getAndSet(false)) level = null
    }

    /** Back to the initial state (the player was stopped or released). Audio thread only. */
    fun reset() {
        resetRequested.set(false)
        level = null
        gain = 1.0
        limiter = 1.0
    }

    /** Writes [input]'s remaining samples to [output] with the gain applied; advances [input]. */
    fun process(input: ByteBuffer, output: ByteBuffer) {
        val src = input.order(ByteOrder.nativeOrder())
        val dst = output.order(ByteOrder.nativeOrder())
        val frameBytes = 2 * channels
        while (src.remaining() >= frameBytes) {
            val frames = min(blockFrames, src.remaining() / frameBytes)
            processBlock(src, dst, frames)
        }
        // A stray odd byte can't be a whole sample; pass it through so the sizes still match.
        while (src.hasRemaining()) dst.put(src.get())
    }

    private fun processBlock(src: ByteBuffer, dst: ByteBuffer, frames: Int) {
        val start = src.position()
        val samples = frames * channels
        var sumSquares = 0.0
        var peak = 0
        for (i in 0 until samples) {
            val sample = src.getShort(start + 2 * i).toInt()
            sumSquares += sample.toDouble() * sample
            peak = max(peak, abs(sample))
        }
        // Time constants scale with the block's length (a buffer's tail block can be short).
        val blockSeconds = frames.toDouble() / sampleRate
        val meanSquare = sumSquares / samples / FULL_SCALE_SQUARED
        if (meanSquare >= GATE * GATE) {
            val previous = level
            level = when {
                previous == null -> meanSquare
                meanSquare > previous -> previous + (1 - exp(-blockSeconds / RISE_SECONDS)) * (meanSquare - previous)
                else -> previous + (1 - exp(-blockSeconds / FALL_SECONDS)) * (meanSquare - previous)
            }
        }
        val isEnabled = enabled
        val wanted = if (isEnabled) level?.let { (TARGET_RMS / sqrt(it)).coerceIn(MIN_GAIN, MAX_GAIN) } ?: gain else 1.0
        val step = MAX_STEP.pow(blockSeconds * 100)
        val nextGain = wanted.coerceIn(gain / step, gain * step)

        if (!isEnabled && gain == 1.0 && nextGain == 1.0 && limiter == 1.0) {
            // Off and settled: leave the audio exactly as decoded.
            limiter = 1.0
            for (i in 0 until 2 * samples) dst.put(src.get(start + i))
            src.position(start + 2 * samples)
            return
        }

        // The loudest the block could get, before the limiter.
        val ceiling = CEILING * Short.MAX_VALUE
        val loudest = max(gain, nextGain)
        // Off and fading back to unity from below: nothing to protect, so don't limit.
        val needed = if (peak > 0 && (isEnabled || loudest > 1.0)) min(1.0, ceiling / (peak * loudest)) else 1.0
        val limiterFrom: Double
        val limiterTo: Double
        if (needed < limiter) {
            // Cut in for the whole block: the clipping sample could be the first one.
            limiterFrom = needed
            limiterTo = needed
        } else {
            limiterFrom = limiter
            val released = limiter + (1 - limiter) * (1 - exp(-blockSeconds / LIMITER_RELEASE_SECONDS))
            limiterTo = min(needed, if (1 - released < 1e-3) 1.0 else released)
        }

        for (frame in 0 until frames) {
            val t = (frame + 1).toDouble() / frames
            val frameGain = (gain + (nextGain - gain) * t) * (limiterFrom + (limiterTo - limiterFrom) * t)
            for (channel in 0 until channels) {
                val sample = src.getShort(start + 2 * (frame * channels + channel))
                val scaled = (sample * frameGain).toInt()
                dst.putShort(scaled.coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort())
            }
        }
        src.position(start + 2 * samples)
        gain = nextGain
        limiter = limiterTo
    }

    companion object {
        private const val FULL_SCALE_SQUARED = 32768.0 * 32768.0
        /** About -20 dBFS RMS: roughly where well-mastered speech podcasts sit. */
        const val TARGET_RMS = 0.1
        /** About -50 dBFS: anything quieter is treated as silence. */
        const val GATE = 0.0032
        /** +15 dB at most, so very quiet recordings don't bring up their noise floor too far. */
        const val MAX_GAIN = 5.6
        /** -10 dB at most. */
        const val MIN_GAIN = 0.32
        /** Peaks stay below about -0.5 dBFS. */
        const val CEILING = 0.94
        /** Gain change per 10 ms block, at most: 0.25 dB, so 25 dB a second. */
        val MAX_STEP = 10.0.pow(0.25 / 20)
        const val LIMITER_RELEASE_SECONDS = 0.15
        private const val RISE_SECONDS = 0.4
        private const val FALL_SECONDS = 1.5
    }
}

/** [VolumeNormalizer] as a Media3 audio processor. Handles 16-bit PCM; other encodings pass by. */
@OptIn(UnstableApi::class)
class VolumeNormalizerProcessor(val normalizer: VolumeNormalizer) : BaseAudioProcessor() {
    override fun onConfigure(inputAudioFormat: AudioProcessor.AudioFormat): AudioProcessor.AudioFormat {
        if (inputAudioFormat.encoding != C.ENCODING_PCM_16BIT) return AudioProcessor.AudioFormat.NOT_SET
        return inputAudioFormat
    }

    override fun onFlush(streamMetadata: AudioProcessor.StreamMetadata) {
        // Media3 calls flush with the (possibly new) format; reconfigure the block size. The level
        // is kept across a seek and dropped for a new episode.
        normalizer.configure(inputAudioFormat.sampleRate, inputAudioFormat.channelCount)
        normalizer.onFlush()
    }

    override fun onReset() {
        normalizer.reset()
    }

    override fun queueInput(inputBuffer: ByteBuffer) {
        val remaining = inputBuffer.remaining()
        if (remaining == 0) return
        val output = replaceOutputBuffer(remaining)
        normalizer.process(inputBuffer, output)
        output.flip()
    }
}
