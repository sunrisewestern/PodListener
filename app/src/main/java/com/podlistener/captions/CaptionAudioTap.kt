package com.podlistener.captions

import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.audio.TeeAudioProcessor
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import java.nio.ByteBuffer

sealed interface CaptionAudio {
    class Pcm(val samples: ShortArray) : CaptionAudio

    /** Seek, new episode or format change: the next audio doesn't follow the previous audio. */
    data object Discontinuity : CaptionAudio
}

/**
 * Copies what the player decodes (before the speed change, so always 1x audio) to the captions
 * engine as 16 kHz mono PCM. Runs on the playback thread, so it never blocks: when the engine
 * falls behind, the oldest audio is dropped.
 */
@OptIn(UnstableApi::class)
class CaptionAudioTap : TeeAudioProcessor.AudioBufferSink {
    /** Only copy audio while the captions page is showing. */
    @Volatile var active = false

    val audio = Channel<CaptionAudio>(capacity = 512, onBufferOverflow = BufferOverflow.DROP_OLDEST)

    private val downsampler = PcmDownsampler(SAMPLE_RATE)
    @Volatile private var supported = false

    override fun flush(sampleRateHz: Int, channelCount: Int, encoding: Int) {
        supported = encoding == C.ENCODING_PCM_16BIT && sampleRateHz > 0 && channelCount > 0
        if (supported) downsampler.configure(sampleRateHz, channelCount)
        if (active) audio.trySend(CaptionAudio.Discontinuity)
    }

    override fun handleBuffer(buffer: ByteBuffer) {
        if (!active || !supported) return
        val samples = downsampler.process(buffer)
        if (samples.isNotEmpty()) audio.trySend(CaptionAudio.Pcm(samples))
    }

    fun drain() {
        @Suppress("ControlFlowWithEmptyBody")
        while (audio.tryReceive().isSuccess) {}
    }

    companion object {
        const val SAMPLE_RATE = 16_000
    }
}
