package com.podlistener.metronome

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * The running pacer: clicks at [MetronomeState.bpm] steps a minute until stopped, alongside
 * whatever else plays. The pace, volume, and the watch's sound/vibration choices are kept
 * between runs; whether it's running is not.
 */
data class MetronomeState(
    val running: Boolean = false,
    val bpm: Int = Metronome.DEFAULT_BPM,
    /** 0..1, relative to the media volume. */
    val volume: Float = 1f,
    /** Click sound on (the watch can pace by vibration alone). */
    val sound: Boolean = true,
    /** Vibrate on each beat (watch only). */
    val vibrate: Boolean = false,
)

/**
 * Starts and stops the clicks and keeps the settings. [onStarted] runs each time it starts
 * (the app starts its foreground service there, so the clicks go on with the screen off).
 */
class Metronome(
    context: Context,
    prefsName: String = "metronome",
    private val player: ClickPlayer = MetronomeEngine(),
) {
    private val prefs = context.applicationContext.getSharedPreferences(prefsName, Context.MODE_PRIVATE)
    private val _state = MutableStateFlow(read())
    val state: StateFlow<MetronomeState> = _state.asStateFlow()
    val current: MetronomeState get() = _state.value

    /** Called after starting; set by the app (foreground service). */
    @Volatile var onStarted: () -> Unit = {}

    init {
        // The sound stopped by itself (audio device gone): with nothing else pacing, stop showing it as running.
        player.onFailed = {
            synchronized(this) {
                val s = _state.value
                if (s.running && !s.vibrate) _state.value = s.copy(running = false)
            }
        }
    }

    fun start() {
        synchronized(this) {
            val s = _state.value
            if (s.running || (!s.sound && !s.vibrate)) return
            val playing = s.sound && player.start(s.bpm, s.volume)
            // No audio and nothing else to pace with: don't claim to be running.
            if (!playing && !s.vibrate) return
            _state.value = s.copy(running = true)
        }
        // Outside the lock: this starts a service.
        onStarted()
    }

    @Synchronized
    fun stop() {
        val s = _state.value
        if (!s.running) return
        _state.value = s.copy(running = false)
        player.stop()
    }

    fun toggle() = if (_state.value.running) stop() else start()

    @Synchronized
    fun setBpm(bpm: Int) {
        val clamped = bpm.coerceIn(MIN_BPM, MAX_BPM)
        _state.value = _state.value.copy(bpm = clamped)
        player.setBpm(clamped)
        save()
    }

    @Synchronized
    fun adjustBpm(delta: Int) = setBpm(_state.value.bpm + delta)

    /** [persist] false while a slider is dragged; the last value is saved when it's let go. */
    @Synchronized
    fun setVolume(volume: Float, persist: Boolean = true) {
        val v = volume.coerceIn(0.05f, 1f)
        _state.value = _state.value.copy(volume = v)
        player.setVolume(v)
        if (persist) save()
    }

    @Synchronized
    fun setSound(on: Boolean) {
        val s = _state.value
        _state.value = s.copy(sound = on)
        if (s.running) {
            if (on) player.start(s.bpm, s.volume) else player.stop()
        }
        save()
        stopIfSilent()
    }

    @Synchronized
    fun setVibrate(on: Boolean) {
        _state.value = _state.value.copy(vibrate = on)
        save()
        stopIfSilent()
    }

    /** Neither clicking nor buzzing: nothing left to pace with. */
    private fun stopIfSilent() {
        val s = _state.value
        if (s.running && !s.sound && !s.vibrate) stop()
    }

    private fun save() {
        val s = _state.value
        prefs.edit()
            .putInt(KEY_BPM, s.bpm)
            .putFloat(KEY_VOLUME, s.volume)
            .putBoolean(KEY_SOUND, s.sound)
            .putBoolean(KEY_VIBRATE, s.vibrate)
            .apply()
    }

    private fun read(): MetronomeState {
        val d = MetronomeState()
        return MetronomeState(
            running = false,
            bpm = prefs.getInt(KEY_BPM, d.bpm).coerceIn(MIN_BPM, MAX_BPM),
            volume = prefs.getFloat(KEY_VOLUME, d.volume).coerceIn(0.05f, 1f),
            sound = prefs.getBoolean(KEY_SOUND, d.sound),
            vibrate = prefs.getBoolean(KEY_VIBRATE, d.vibrate),
        )
    }

    companion object {
        const val MIN_BPM = 40
        const val MAX_BPM = 240
        /** A common running cadence. */
        const val DEFAULT_BPM = 170
        val PRESETS = listOf(150, 160, 170, 180, 190)
        private const val KEY_BPM = "bpm"
        private const val KEY_VOLUME = "volume"
        private const val KEY_SOUND = "sound"
        private const val KEY_VIBRATE = "vibrate"

        /** Nanoseconds from one beat to the next, exact (no rounding to whole milliseconds). */
        fun beatNanos(bpm: Int): Long = 60_000_000_000L / bpm.coerceIn(MIN_BPM, MAX_BPM)
    }
}
