package com.podlistener.playback

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin
import kotlin.math.sqrt

class VolumeNormalizerTest {
    private val rate = 16_000

    private fun sine(amplitude: Double, seconds: Double, channels: Int = 1): ShortArray {
        val frames = (rate * seconds).toInt()
        return ShortArray(frames * channels) { i -> (amplitude * 32767 * sin(2 * PI * 220 * (i / channels) / rate)).toInt().toShort() }
    }

    private fun bytes(samples: ShortArray): ByteBuffer =
        ByteBuffer.allocate(samples.size * 2).order(ByteOrder.LITTLE_ENDIAN).apply {
            samples.forEach { putShort(it) }
            flip()
        }

    /** Runs [samples] through in 4,096-byte buffers, like the player does, and returns the output. */
    private fun run(normalizer: VolumeNormalizer, samples: ShortArray): ShortArray {
        val input = bytes(samples)
        val out = ByteBuffer.allocate(samples.size * 2).order(ByteOrder.LITTLE_ENDIAN)
        while (input.hasRemaining()) {
            val chunk = input.slice().order(ByteOrder.LITTLE_ENDIAN)
            chunk.limit(minOf(4_096, input.remaining()))
            normalizer.process(chunk, out)
            input.position(input.position() + chunk.position())
        }
        out.flip()
        return ShortArray(samples.size) { out.short }
    }

    private fun rms(samples: ShortArray, from: Int = 0): Double {
        val tail = samples.copyOfRange(from, samples.size)
        return sqrt(tail.sumOf { it.toDouble() * it } / tail.size) / 32768
    }

    private fun normalizer(enabled: Boolean = true, channels: Int = 1) =
        VolumeNormalizer().apply {
            configure(rate, channels)
            this.enabled = enabled
        }

    @Test fun `quiet speech is turned up toward the target`() {
        // A -36 dBFS peak sine is about -39 dBFS RMS: far below the target, needs more than the cap.
        val out = run(normalizer(), sine(0.016, 6.0))
        val level = rms(out, from = out.size / 2)
        assertEquals(VolumeNormalizer.MAX_GAIN * 0.016 / sqrt(2.0), level, 0.002)
    }

    @Test fun `somewhat loud speech is turned down to the target`() {
        val out = run(normalizer(), sine(0.3, 6.0))
        assertEquals(VolumeNormalizer.TARGET_RMS, rms(out, from = out.size / 2), 0.01)
    }

    @Test fun `moderately quiet speech reaches the target`() {
        val out = run(normalizer(), sine(0.05, 6.0))
        assertEquals(VolumeNormalizer.TARGET_RMS, rms(out, from = out.size / 2), 0.01)
    }

    @Test fun `loud audio is turned down as far as the floor allows and never clips`() {
        val out = run(normalizer(), sine(0.99, 4.0))
        assertEquals(VolumeNormalizer.MIN_GAIN * 0.99 / sqrt(2.0), rms(out, from = out.size / 2), 0.01)
        val ceiling = (VolumeNormalizer.CEILING * Short.MAX_VALUE).toInt() + 1
        assertTrue(out.all { abs(it.toInt()) <= ceiling })
    }

    @Test fun `a loud burst after quiet speech does not clip`() {
        val normalizer = normalizer()
        run(normalizer, sine(0.03, 5.0)) // gain climbs to boost the quiet part
        val burst = run(normalizer, sine(0.9, 0.2))
        val ceiling = (VolumeNormalizer.CEILING * Short.MAX_VALUE).toInt() + 1
        assertTrue("peak ${burst.maxOf { abs(it.toInt()) }}", burst.all { abs(it.toInt()) <= ceiling })
    }

    @Test fun `silence does not raise the gain`() {
        val normalizer = normalizer()
        run(normalizer, sine(0.2, 3.0))
        val gainBefore = normalizer.currentGain
        // Room noise at about -66 dBFS for five seconds: below the gate.
        run(normalizer, ShortArray(rate * 5) { if (it % 2 == 0) 16 else -16 })
        assertEquals(gainBefore, normalizer.currentGain, 1e-9)
    }

    @Test fun `disabled passes audio through unchanged`() {
        val input = sine(0.05, 1.0)
        assertEquals(input.toList(), run(normalizer(enabled = false), input).toList())
    }

    @Test fun `switching off fades back to unity instead of jumping`() {
        val normalizer = normalizer()
        run(normalizer, sine(0.05, 4.0))
        val boosted = normalizer.currentGain
        assertTrue(boosted > 1.5)
        normalizer.enabled = false
        run(normalizer, sine(0.05, 0.01))
        assertEquals(boosted / VolumeNormalizer.MAX_STEP, normalizer.currentGain, 1e-6)
        run(normalizer, sine(0.05, 1.0))
        assertEquals(1.0, normalizer.currentGain, 1e-9)
    }

    @Test fun `off leaves even near-full-scale audio untouched`() {
        val input = sine(0.999, 1.0)
        assertEquals(input.toList(), run(normalizer(enabled = false), input).toList())
    }

    @Test fun `gain moves smoothly with no jump between neighbouring samples`() {
        // Quiet then loud speech: the turn-down must not step the waveform.
        val normalizer = normalizer()
        val quiet = run(normalizer, sine(0.02, 3.0))
        val loud = run(normalizer, sine(0.6, 2.0))
        val out = quiet + loud
        val ratios = (1 until out.size).map { i -> abs(out[i] - out[i - 1]) }
        // A 220 Hz sine at the output's largest level moves at most about this much per sample.
        val maxSlope = 2 * PI * 220 / rate * out.maxOf { abs(it.toInt()) }
        assertTrue("largest sample-to-sample step ${ratios.max()} > $maxSlope", ratios.max() <= maxSlope * 1.05)
    }

    @Test fun `a new episode is measured afresh but the gain fades from where it was`() {
        val normalizer = normalizer()
        run(normalizer, sine(0.02, 4.0)) // quiet show: boosted
        val before = normalizer.currentGain
        normalizer.requestReset()
        run(normalizer, sine(0.02, 0.5)) // the old episode's last buffers don't use up the reset
        normalizer.onFlush() // the new episode starts
        run(normalizer, sine(0.3, 0.01)) // louder show starts
        assertEquals(before / VolumeNormalizer.MAX_STEP, normalizer.currentGain, 1e-6)
        val out = run(normalizer, sine(0.3, 2.0))
        assertEquals(VolumeNormalizer.TARGET_RMS, rms(out, from = out.size / 2), 0.01)
    }

    @Test fun `stereo channels get the same gain`() {
        val out = run(normalizer(channels = 2), sine(0.05, 4.0, channels = 2))
        for (i in out.size / 2 until out.size step 2) assertEquals(out[i], out[i + 1])
    }

    @Test fun `output is the same length as the input`() {
        val input = bytes(sine(0.1, 0.0137))
        val out = ByteBuffer.allocate(input.remaining()).order(ByteOrder.LITTLE_ENDIAN)
        normalizer().process(input, out)
        assertEquals(0, input.remaining())
        assertEquals(out.capacity(), out.position())
    }
}
