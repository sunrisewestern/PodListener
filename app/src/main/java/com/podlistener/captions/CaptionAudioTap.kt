package com.podlistener.captions

import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.audio.TeeAudioProcessor
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import java.nio.ByteBuffer

sealed interface CaptionAudio {
    /** [positionMs]: where the player was when this audio was decoded (a little ahead of what's heard). */
    class Pcm(val samples: ShortArray, val positionMs: Long?) : CaptionAudio

    /** Seek, new episode or format change: the next audio doesn't follow the previous audio. */
    data object Discontinuity : CaptionAudio
}

/**
 * Copies what the player decodes (before the speed change, so always 1x audio) to the captions
 * engine as 16 kHz mono PCM. Runs on the playback thread, so it never blocks: when the engine
 * falls behind, the oldest audio is dropped.
 *
 * Two modes. While [capturing] (the full player is open) it keeps the last [BACKLOG_MS] of audio,
 * so when the captions page opens, [startStreaming] hands the recognizer what was just said and
 * text shows up at once instead of only for speech that starts after the page opened. While
 * streaming, audio goes straight to [audio].
 */
@OptIn(UnstableApi::class)
class CaptionAudioTap(private val positionMs: () -> Long? = { null }) : TeeAudioProcessor.AudioBufferSink {
    /** Keep a short backlog while the full player is open. */
    @Volatile var capturing = false
        set(value) {
            field = value
            if (!value) synchronized(lock) { clearBacklog() }
        }

    /** Copying to [audio]: the captions page is showing and a session is running. */
    @Volatile private var active = false

    /** About 20 s of live audio even with 10 ms codec frames at 2x speed. */
    val audio = Channel<CaptionAudio>(capacity = 2_048, onBufferOverflow = BufferOverflow.DROP_OLDEST)

    private val lock = Any()
    private val backlog = ArrayDeque<CaptionAudio.Pcm>()
    private var backlogSamples = 0

    private val downsampler = PcmDownsampler(SAMPLE_RATE)
    @Volatile private var supported = false
    /**
     * The position read at the last flush. Right after a seek the player's reported position can
     * still be the old one for a moment; audio is left unstamped until it moves on.
     */
    private var positionAtFlush: Long? = null
    private var positionSettled = true

    override fun flush(sampleRateHz: Int, channelCount: Int, encoding: Int) {
        supported = encoding == C.ENCODING_PCM_16BIT && sampleRateHz > 0 && channelCount > 0
        if (supported) downsampler.configure(sampleRateHz, channelCount)
        positionAtFlush = positionMs()
        positionSettled = false
        synchronized(lock) {
            // Audio from before a seek would be captioned at the wrong place.
            clearBacklog()
            if (active) audio.trySend(CaptionAudio.Discontinuity)
        }
    }

    override fun handleBuffer(buffer: ByteBuffer) {
        if (!supported || (!active && !capturing)) return
        val samples = downsampler.process(buffer)
        if (samples.isEmpty()) return
        val position = positionMs()
        if (!positionSettled && position != positionAtFlush) positionSettled = true
        val pcm = CaptionAudio.Pcm(samples, if (positionSettled) position else null)
        synchronized(lock) {
            if (active) {
                audio.trySend(pcm)
            } else if (capturing) {
                backlog.addLast(pcm)
                backlogSamples += samples.size
                while (backlogSamples > BACKLOG_SAMPLES && backlog.size > 1) {
                    backlogSamples -= backlog.removeFirst().samples.size
                }
            }
        }
    }

    /**
     * Starts copying to [audio], beginning with the backlog (merged into a few large chunks so it
     * can't crowd out live audio). Anything already queued is dropped.
     */
    fun startStreaming() = synchronized(lock) {
        drain()
        var chunk = ArrayList<CaptionAudio.Pcm>()
        var chunkSamples = 0
        fun send() {
            if (chunk.isEmpty()) return
            val merged = ShortArray(chunkSamples)
            var at = 0
            for (pcm in chunk) {
                pcm.samples.copyInto(merged, at)
                at += pcm.samples.size
            }
            audio.trySend(CaptionAudio.Pcm(merged, chunk.first().positionMs ?: chunk.firstNotNullOfOrNull { it.positionMs }))
            chunk = ArrayList()
            chunkSamples = 0
        }
        for (pcm in backlog) {
            chunk += pcm
            chunkSamples += pcm.samples.size
            if (chunkSamples >= BACKLOG_CHUNK_SAMPLES) send()
        }
        send()
        clearBacklog()
        active = true
    }

    fun stopStreaming() = synchronized(lock) {
        active = false
    }

    /** Audio (or a discontinuity) is waiting in [audio]. */
    @kotlin.OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    fun hasAudio(): Boolean = !audio.isEmpty

    fun drain() {
        @Suppress("ControlFlowWithEmptyBody")
        while (audio.tryReceive().isSuccess) {}
    }

    private fun clearBacklog() {
        backlog.clear()
        backlogSamples = 0
    }

    companion object {
        const val SAMPLE_RATE = 16_000
        /** About two sentences: enough for something to read as soon as the page opens. */
        const val BACKLOG_MS = 8_000L
        private const val BACKLOG_SAMPLES = (SAMPLE_RATE * BACKLOG_MS / 1_000).toInt()
        private const val BACKLOG_CHUNK_SAMPLES = SAMPLE_RATE / 4
    }
}
