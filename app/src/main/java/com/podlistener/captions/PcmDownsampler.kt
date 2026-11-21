package com.podlistener.captions

import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.roundToInt

/**
 * Turns interleaved 16-bit PCM at any rate and channel count into 16-bit mono at [outRate]
 * (16 kHz for ML Kit speech recognition), one buffer at a time.
 *
 * Channels are averaged. The rate is changed by area-averaging each output sample's input window,
 * which doubles as a cheap low-pass filter, so 44.1/48 kHz music beds don't alias into the speech
 * band. State carries across buffers, so splitting the input differently gives the same output.
 */
class PcmDownsampler(private val outRate: Int = 16_000) {
    private var channels = 1
    private var step = 1.0 // input frames per output sample
    private var acc = 0.0
    private var phase = 0.0

    fun configure(inRate: Int, channelCount: Int) {
        channels = channelCount.coerceAtLeast(1)
        step = inRate.coerceAtLeast(1).toDouble() / outRate
        acc = 0.0
        phase = 0.0
    }

    /** Reads [buffer] without changing its position. */
    fun process(buffer: ByteBuffer): ShortArray {
        val src = buffer.duplicate().order(ByteOrder.LITTLE_ENDIAN)
        val frames = src.remaining() / (2 * channels)
        val out = ShortArray((frames / step).toInt() + 2)
        var n = 0
        var pos = src.position()
        repeat(frames) {
            var sum = 0
            for (c in 0 until channels) {
                sum += src.getShort(pos).toInt()
                pos += 2
            }
            val x = sum.toDouble() / channels
            var weight = 1.0
            while (weight > 0.0) {
                val need = step - phase
                if (weight < need) {
                    acc += x * weight
                    phase += weight
                    weight = 0.0
                } else {
                    acc += x * need
                    if (n == out.size) return@repeat // can't happen with the +2 slack; guards rounding
                    out[n++] = (acc / step).roundToInt().coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort()
                    acc = 0.0
                    phase = 0.0
                    weight -= need
                }
            }
        }
        return if (n == out.size) out else out.copyOf(n)
    }
}

/** Little-endian bytes, the layout AudioSource.fromPfd expects. */
internal fun ShortArray.toLeBytes(): ByteArray {
    val bytes = ByteArray(size * 2)
    for (i in indices) {
        val v = this[i].toInt()
        bytes[2 * i] = v.toByte()
        bytes[2 * i + 1] = (v shr 8).toByte()
    }
    return bytes
}
