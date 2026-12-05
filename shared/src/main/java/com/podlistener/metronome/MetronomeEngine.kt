package com.podlistener.metronome

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.os.Process
import android.util.Log
import java.util.concurrent.atomic.AtomicBoolean

/** Plays clicks; the [Metronome] owns one. An interface so tests can count beats without audio. */
interface ClickPlayer {
    /** Called from the audio thread when the sound stops on its own (e.g. the audio device went away). */
    var onFailed: () -> Unit

    /** False if no audio could be opened. */
    fun start(bpm: Int, volume: Float): Boolean
    fun setBpm(bpm: Int)
    fun setVolume(volume: Float)
    fun stop()
}

/**
 * Streams clicks to an [AudioTrack] from its own thread. Writing every frame, silence included,
 * keeps the beat exact over a long run (no timer drift). It never asks for audio focus, so it plays
 * over a podcast without pausing or ducking it.
 *
 * Only the audio thread touches its track (play, write, pause, release); [stop] just tells it to
 * finish, so the caller never waits on a blocked write. Each run has its own thread and flag, so a
 * quick stop-then-start can't revive the old one.
 */
class MetronomeEngine : ClickPlayer {
    @Volatile private var bpm = Metronome.DEFAULT_BPM
    @Volatile private var volume = 1f
    @Volatile override var onFailed: () -> Unit = {}
    private var run: Run? = null

    private class Run(val track: AudioTrack, val sampleRate: Int) {
        val alive = AtomicBoolean(true)
    }

    @Synchronized
    override fun start(bpm: Int, volume: Float): Boolean {
        this.bpm = bpm
        this.volume = volume
        run?.let {
            if (it.alive.get()) {
                it.track.setVolume(volume)
                return true
            }
        }
        val sampleRate = AudioTrack.getNativeOutputSampleRate(AudioManager.STREAM_MUSIC).takeIf { it > 0 } ?: 48_000
        val minBuffer = AudioTrack.getMinBufferSize(sampleRate, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT)
        val audio = try {
            AudioTrack.Builder()
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                        .build(),
                )
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setSampleRate(sampleRate)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                        .build(),
                )
                .setTransferMode(AudioTrack.MODE_STREAM)
                .setBufferSizeInBytes(minBuffer.coerceAtLeast(4_096) * 2)
                .build()
                .takeIf { it.state == AudioTrack.STATE_INITIALIZED }
        } catch (e: Exception) {
            Log.w(TAG, "Couldn't open audio for the metronome", e)
            null
        } ?: return false
        val next = Run(audio, sampleRate)
        run = next
        Thread({ loop(next) }, "metronome").start()
        return true
    }

    private fun loop(run: Run) {
        Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
        val audio = run.track
        val click = ClickTrack.click(run.sampleRate)
        val chunk = ShortArray(run.sampleRate / 100) // 10 ms
        var failed = false
        try {
            audio.setVolume(volume)
            audio.play()
            while (run.alive.get()) {
                // A new pace takes effect from the next beat.
                val beat = ClickTrack.framesPerBeat(bpm, run.sampleRate)
                var offset = 0
                while (offset < beat && run.alive.get()) {
                    val count = minOf(chunk.size, beat - offset)
                    ClickTrack.fill(chunk, count, offset, click)
                    val written = audio.write(chunk, 0, count)
                    when {
                        written < 0 -> {
                            Log.w(TAG, "Audio write failed: $written")
                            failed = true
                            run.alive.set(false)
                        }
                        written == 0 -> Thread.sleep(5) // interrupted; don't spin
                        else -> offset += written
                    }
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "Metronome audio stopped", e)
            failed = run.alive.get()
        } finally {
            run.alive.set(false)
            try {
                audio.pause()
                audio.flush()
            } catch (_: IllegalStateException) {
            }
            audio.release()
        }
        if (failed) onFailed()
    }

    override fun setBpm(bpm: Int) {
        this.bpm = bpm
    }

    @Synchronized
    override fun setVolume(volume: Float) {
        this.volume = volume
        run?.takeIf { it.alive.get() }?.let {
            try {
                it.track.setVolume(volume)
            } catch (_: IllegalStateException) {
            }
        }
    }

    @Synchronized
    override fun stop() {
        run?.alive?.set(false)
        run = null
    }

    private companion object {
        const val TAG = "MetronomeEngine"
    }
}
