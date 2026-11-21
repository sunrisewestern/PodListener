package com.podlistener.captions

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.util.Log
import com.google.mlkit.genai.common.DownloadStatus
import com.google.mlkit.genai.common.FeatureStatus
import com.google.mlkit.genai.common.audio.AudioSource
import com.google.mlkit.genai.speechrecognition.SpeechRecognition
import com.google.mlkit.genai.speechrecognition.SpeechRecognizer
import com.google.mlkit.genai.speechrecognition.SpeechRecognizerOptions
import com.google.mlkit.genai.speechrecognition.SpeechRecognizerResponse
import com.google.mlkit.genai.speechrecognition.speechRecognizerOptions
import com.google.mlkit.genai.speechrecognition.speechRecognizerRequest
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.io.IOException
import java.util.Locale

sealed interface CaptionStatus {
    data object Off : CaptionStatus
    data object Checking : CaptionStatus
    data class Unavailable(val reason: String) : CaptionStatus
    data object Downloadable : CaptionStatus
    data class Downloading(val downloadedBytes: Long, val totalBytes: Long) : CaptionStatus
    data object Listening : CaptionStatus
    /** The speech service requires RECORD_AUDIO even though the mic is never opened. */
    data object NeedsPermission : CaptionStatus
    data class Error(val message: String) : CaptionStatus
}

data class LiveCaptionsState(
    val status: CaptionStatus = CaptionStatus.Off,
    val episodeId: Long? = null,
    val transcript: CaptionTranscript = CaptionTranscript(),
)

/**
 * Near-real-time captions of whatever the player is playing, from ML Kit GenAI speech recognition
 * (Gemini Nano on devices that have it, the platform recognizer otherwise). Nothing leaves the
 * device and nothing is saved: lines live in memory for the current episode.
 *
 * Runs only while the captions page is visible ([setVisible]). Audio comes from [tap], which the
 * player feeds; it's written to ML Kit through a pipe, one recognition session per stretch of
 * continuous audio (a pause, seek or episode change ends the session).
 */
class LiveCaptions(
    private val context: Context,
    private val playerPositionMs: () -> Long?,
) {
    val tap = CaptionAudioTap()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val _state = MutableStateFlow(LiveCaptionsState())
    val state: StateFlow<LiveCaptionsState> = _state.asStateFlow()

    private var job: Job? = null
    /** The latest run, kept after stop() so the next start can wait for it to unwind. */
    private var lastRun: Job? = null
    private var visible = false
    private var downloadJob: Job? = null
    private var recognizer: SpeechRecognizer? = null
    private var recognizerLocale: Locale? = null

    /** Called by the captions page. A different [episodeId] clears the lines. */
    fun setVisible(visible: Boolean, episodeId: Long?) {
        if (episodeId != _state.value.episodeId) {
            _state.update { it.copy(episodeId = episodeId, transcript = CaptionTranscript()) }
        }
        this.visible = visible
        if (visible) start() else stop()
    }

    fun downloadModel() {
        if (downloadJob?.isActive == true) return
        downloadJob = scope.launch {
            val rec = client()
            var total = 0L
            try {
                rec.download().collect { s ->
                    when (s) {
                        is DownloadStatus.DownloadStarted -> {
                            total = s.bytesToDownload
                            setStatus(CaptionStatus.Downloading(0, total))
                        }
                        is DownloadStatus.DownloadProgress -> setStatus(CaptionStatus.Downloading(s.totalBytesDownloaded, total))
                        is DownloadStatus.DownloadFailed -> setStatus(CaptionStatus.Error("Download failed: ${s.e.message}"))
                        else -> Unit // DownloadCompleted
                    }
                }
                if (_state.value.status !is CaptionStatus.Error) {
                    setStatus(CaptionStatus.Off)
                    if (visible) start()
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                setStatus(CaptionStatus.Error("Download failed: ${e.message}"))
            }
        }
    }

    /** After an error: start over if the page is showing. */
    fun retry() {
        setStatus(CaptionStatus.Off)
        if (visible) {
            stop()
            start()
        }
    }

    private fun start() {
        if (job?.isActive == true) return
        // A stop() just before (episode change) may still be unwinding; never run two sessions at once.
        val previous = lastRun
        job = scope.launch {
            previous?.cancelAndJoin()
            run()
        }.also { lastRun = it }
    }

    private fun stop() {
        val running = job ?: return
        job = null
        tap.active = false
        running.cancel()
        _state.update { it.copy(transcript = it.transcript.endUtterance()) }
        if (_state.value.status == CaptionStatus.Listening || _state.value.status == CaptionStatus.Checking) {
            setStatus(CaptionStatus.Off)
        }
        // Release the ML Kit / AICore binding once the session is gone (unless a download needs it).
        scope.launch {
            running.join()
            if (job == null) releaseRecognizer()
        }
    }

    private fun releaseRecognizer() {
        if (downloadJob?.isActive == true) return
        recognizer?.close()
        recognizer = null
        recognizerLocale = null
    }

    private fun setStatus(status: CaptionStatus) = _state.update { it.copy(status = status) }

    private fun client(): SpeechRecognizer {
        val locale = Locale.getDefault()
        recognizer?.let { if (locale == recognizerLocale) return it else it.close() }
        return SpeechRecognition.getClient(
            speechRecognizerOptions {
                this.locale = locale
                preferredMode = SpeechRecognizerOptions.Mode.MODE_ADVANCED
            },
        ).also {
            recognizer = it
            recognizerLocale = locale
        }
    }

    private suspend fun run() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) {
            setStatus(CaptionStatus.Unavailable("Live captions need Android 12 or newer."))
            return
        }
        if (context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            setStatus(CaptionStatus.NeedsPermission)
            return
        }
        setStatus(CaptionStatus.Checking)
        try {
            if (!awaitAvailable(client())) return
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "Speech recognition not available", e)
            setStatus(CaptionStatus.Unavailable("On-device speech recognition isn't available here (${e.message})."))
            return
        }

        tap.drain()
        tap.active = true
        setStatus(CaptionStatus.Listening)
        var failures = 0
        try {
            while (true) {
                // Paused for a while: let go of the speech service (and Gemini Nano) until audio returns.
                val first = withTimeoutOrNull(RELEASE_WHEN_IDLE_MS) { nextPcm() } ?: run {
                    releaseRecognizer()
                    nextPcm()
                }
                val error = session(client(), first)
                _state.update { it.copy(transcript = it.transcript.endUtterance()) }
                if (error == null) {
                    failures = 0
                    if (_state.value.status != CaptionStatus.Listening) setStatus(CaptionStatus.Listening)
                } else if (PERMISSION_ERROR in error) {
                    // Retrying can't help; say what's missing.
                    setStatus(CaptionStatus.NeedsPermission)
                    return
                } else if (++failures >= MAX_FAILURES) {
                    setStatus(CaptionStatus.Error(error))
                    return
                } else {
                    delay(RETRY_DELAY_MS)
                    tap.drain() // don't burst seconds of stale audio into the next session
                }
            }
        } finally {
            // Only the current run owns the tap; a cancelled older one must not switch it off.
            if (job == null || job == currentCoroutineContext()[Job]) tap.active = false
        }
    }

    /** False when the page should show a status instead of listening. */
    private suspend fun awaitAvailable(rec: SpeechRecognizer): Boolean {
        while (true) {
            when (rec.checkStatus()) {
                FeatureStatus.AVAILABLE -> return true
                FeatureStatus.DOWNLOADABLE -> {
                    setStatus(CaptionStatus.Downloadable)
                    return false
                }
                FeatureStatus.DOWNLOADING -> {
                    if (_state.value.status !is CaptionStatus.Downloading) setStatus(CaptionStatus.Downloading(0, 0))
                    delay(2_000)
                }
                else -> {
                    setStatus(CaptionStatus.Unavailable("This device doesn't support on-device speech recognition for ${Locale.getDefault().displayLanguage}."))
                    return false
                }
            }
        }
    }

    private suspend fun nextPcm(): ShortArray {
        while (true) {
            val item = tap.audio.receive()
            if (item is CaptionAudio.Pcm) return item.samples
        }
    }

    /** One recognition session over a pipe. Returns an error message, or null when it ended normally. */
    private suspend fun session(rec: SpeechRecognizer, first: ShortArray): String? = coroutineScope {
        val (readSide, writeSide) = ParcelFileDescriptor.createPipe()
        val source = AudioSource.fromPfd(readSide)
        var error: String? = null
        // Closing both ends is the only way to unblock a pipe write (it isn't cancellable), so it
        // happens as soon as the recognizer finishes or the session is cancelled.
        val closeAll = {
            runCatching { source.close() }
            runCatching { readSide.close() }
            runCatching { writeSide.close() }
            Unit
        }
        val closer = launch {
            try {
                awaitCancellation()
            } finally {
                closeAll()
            }
        }

        var lastPartialAt = 0L
        val collector = launch {
            try {
                rec.startRecognition(speechRecognizerRequest { audioSource = source }).collect { r ->
                    when (r) {
                        is SpeechRecognizerResponse.PartialTextResponse -> {
                            // Hypotheses arrive many times a second; redrawing each one costs more
                            // than it shows. The first of an utterance always goes through (it fixes
                            // the line's position); the final text replaces whatever was skipped.
                            val now = SystemClock.elapsedRealtime()
                            if (_state.value.transcript.partial.isEmpty() || now - lastPartialAt >= PARTIAL_INTERVAL_MS) {
                                lastPartialAt = now
                                _state.update { it.copy(transcript = it.transcript.onPartial(r.text, playerPositionMs())) }
                            }
                        }
                        is SpeechRecognizerResponse.FinalTextResponse -> _state.update {
                            it.copy(transcript = it.transcript.onFinal(r.text, playerPositionMs()))
                        }
                        is SpeechRecognizerResponse.ErrorResponse -> if (isActive) {
                            Log.w(TAG, "Recognition error ${r.e.errorCode}", r.e)
                            error = r.e.message ?: "Speech recognition error ${r.e.errorCode}"
                        }
                        else -> Unit // CompletedResponse, AudioLevelResponse
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "Recognition failed", e)
                error = e.message ?: e.javaClass.simpleName
            }
        }
        collector.invokeOnCompletion { closeAll() }

        // Blocking pipe writes run off the main thread. Ending the stream (idle, seek, new episode)
        // closes the pipe, which tells ML Kit to finalize what it heard.
        val writer = launch(Dispatchers.IO) {
            try {
                ParcelFileDescriptor.AutoCloseOutputStream(writeSide).use { out ->
                    out.write(first.toLeBytes())
                    while (isActive && collector.isActive) {
                        val item = withTimeoutOrNull(IDLE_END_MS) { tap.audio.receive() } ?: break
                        when (item) {
                            is CaptionAudio.Pcm -> out.write(item.samples.toLeBytes())
                            CaptionAudio.Discontinuity -> break
                        }
                    }
                }
            } catch (e: IOException) {
                // The recognizer closed its end first.
            }
        }

        writer.join()
        if (withTimeoutOrNull(FINALIZE_MS) { collector.join() } == null) {
            runCatching { rec.stopRecognition() }
            if (withTimeoutOrNull(FINALIZE_MS) { collector.join() } == null) collector.cancel()
        }
        closer.cancel()
        error
    }

    companion object {
        private const val TAG = "LiveCaptions"
        /** No audio for this long (paused, buffering) ends the session so the last words get finalized. */
        private const val IDLE_END_MS = 1_500L
        private const val FINALIZE_MS = 4_000L
        private const val RETRY_DELAY_MS = 3_000L
        private const val MAX_FAILURES = 5
        private const val PARTIAL_INTERVAL_MS = 300L
        private const val RELEASE_WHEN_IDLE_MS = 30_000L
        private const val PERMISSION_ERROR = "INSUFFICIENT_PERMISSION"
    }
}
