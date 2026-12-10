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
import com.google.mlkit.genai.common.GenAiException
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
import kotlin.math.min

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
    /** Audio is going to the recognizer: words may be on their way even with nothing shown yet. */
    val hearingAudio: Boolean = false,
)

/** How a recognition session ended. [error] is null for a normal end. */
private class SessionEnd(val error: String? = null, val overflow: Boolean = false, val segmentCut: Boolean = false)

/**
 * Near-real-time captions of whatever the player is playing, from ML Kit GenAI speech recognition
 * in basic mode (the phone's on-device recognizer). Basic mode streams words as they're spoken and
 * corrects them as it hears more; advanced mode (Gemini Nano) was tried and only returned text
 * after each segment, seconds behind. Nothing leaves the device and nothing is saved: lines live
 * in memory for the current episode.
 *
 * Recognizes only while the captions page is visible ([setVisible]). While the full player is open
 * ([setPlayerOpen]) it gets ready: the recognizer is checked ahead of time and [tap] keeps a few
 * seconds of audio, so text appears as soon as the page is swiped to. Audio is written to ML Kit
 * through a pipe, one recognition session per stretch of continuous audio (a pause, seek or
 * episode change ends the session).
 */
class LiveCaptions(
    private val context: Context,
    private val playerPositionMs: () -> Long?,
) {
    val tap = CaptionAudioTap(playerPositionMs)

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
    private var playerOpen = false
    private var warmJob: Job? = null
    /** What checkStatus() last said was AVAILABLE, so the next start can skip the check. */
    private var availableLocale: Locale? = null
    /** Player position of the audio last written to the recognizer, for line timestamps. */
    @Volatile private var streamPositionMs: Long? = null
    /**
     * How much faster than real time queued audio is fed. ML Kit wants roughly real-time input
     * and says AUDIO_BUFFER_OVERFLOW when it's fed too fast; each overflow slows this down.
     */
    @Volatile private var catchUpSpeed = INITIAL_CATCH_UP_SPEED

    /** Called by the captions page. A different [episodeId] clears the lines. */
    fun setVisible(visible: Boolean, episodeId: Long?) {
        if (episodeId != _state.value.episodeId) {
            _state.update { it.copy(episodeId = episodeId, transcript = CaptionTranscript()) }
        }
        this.visible = visible
        if (visible) start() else stop()
    }

    /**
     * Called while the full player is showing (either page, app resumed) and captions are on. Keeps
     * a short audio backlog and checks the recognizer ahead of time, so the captions page starts fast.
     */
    fun setPlayerOpen(open: Boolean) {
        if (open == playerOpen) return
        playerOpen = open
        tap.capturing = open
        if (open) {
            warmUp()
        } else {
            warmJob?.cancel()
            releaseWhenIdle()
        }
    }

    private fun warmUp() {
        // Something is using (or still unwinding from) the recognizer: it's warm enough.
        if (warmJob?.isCompleted == false || lastRun?.isCompleted == false) return
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return
        if (context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) return
        val locale = Locale.getDefault()
        if (availableLocale == locale) return
        warmJob = scope.launch {
            try {
                if (client(locale).checkStatus() == FeatureStatus.AVAILABLE) availableLocale = locale
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // The captions page runs the full check and shows what's wrong.
                Log.w(TAG, "Speech recognition warm-up failed", e)
            }
        }
    }

    fun downloadModel() {
        if (downloadJob?.isActive == true) return
        downloadJob = scope.launch {
            val rec = client(Locale.getDefault())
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
        availableLocale = null // check again: the model may have gone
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
        tap.stopStreaming()
        running.cancel()
        _state.update { it.copy(transcript = it.transcript.endUtterance(), hearingAudio = false) }
        if (_state.value.status == CaptionStatus.Listening || _state.value.status == CaptionStatus.Checking) {
            setStatus(CaptionStatus.Off)
        }
        releaseWhenIdle()
    }

    /**
     * Releases the ML Kit / AICore binding once no warm-up or session is using it (or unwinding)
     * and neither the page nor the player is showing. A download keeps it.
     */
    private fun releaseWhenIdle() {
        scope.launch {
            while (true) {
                val pending = listOfNotNull(warmJob, lastRun).firstOrNull { !it.isCompleted } ?: break
                pending.join()
            }
            if (job == null && !playerOpen) releaseRecognizer()
        }
    }

    /** Only when nothing else is using the recognizer (see [releaseWhenIdle]). */
    private fun releaseRecognizer() {
        if (downloadJob?.isActive == true) return
        recognizer?.close()
        recognizer = null
        recognizerLocale = null
    }

    private fun setStatus(status: CaptionStatus) = _state.update { it.copy(status = status) }

    private fun client(locale: Locale): SpeechRecognizer {
        recognizer?.let { if (locale == recognizerLocale) return it else it.close() }
        return SpeechRecognition.getClient(
            speechRecognizerOptions {
                this.locale = locale
                preferredMode = SpeechRecognizerOptions.Mode.MODE_BASIC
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
        // Warmed up while the player page was showing: skip the check (and the spinner).
        warmJob?.join()
        val locale = Locale.getDefault()
        if (availableLocale != locale) setStatus(CaptionStatus.Checking)
        try {
            if (availableLocale != locale && !awaitAvailable(client(locale))) return
            availableLocale = locale
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "Speech recognition not available", e)
            setStatus(CaptionStatus.Unavailable("On-device speech recognition isn't available here (${e.message})."))
            return
        }

        tap.startStreaming()
        setStatus(CaptionStatus.Listening)
        catchUpSpeed = INITIAL_CATCH_UP_SPEED
        var failures = 0
        try {
            while (true) {
                // Paused for a while: let go of the speech service until audio returns.
                val first = withTimeoutOrNull(IDLE_END_MS) { nextPcm() } ?: run {
                    // No more audio after all (paused right after a cut): nothing is on its way.
                    _state.update { it.copy(hearingAudio = false) }
                    withTimeoutOrNull(RELEASE_WHEN_IDLE_MS - IDLE_END_MS) { nextPcm() }
                } ?: run {
                    releaseRecognizer()
                    nextPcm()
                }
                val end = session(client(locale), first)
                val error = end.error
                _state.update {
                    // A cut segment whose final text didn't come keeps the words that were showing.
                    // After a seek or an error the half-heard line is dropped. More audio is on its
                    // way only after a cut (the stream otherwise ended: pause, seek, error).
                    val transcript = if (end.segmentCut) it.transcript.commitPartial() else it.transcript.endUtterance()
                    it.copy(transcript = transcript, hearingAudio = end.segmentCut)
                }
                if (end.overflow && catchUpSpeed > MIN_CATCH_UP_SPEED) {
                    // Fed too fast: slow down and carry on with the audio that's waiting.
                    catchUpSpeed = (catchUpSpeed / 1.6).coerceAtLeast(MIN_CATCH_UP_SPEED)
                    Log.i(TAG, "Audio buffer overflow; catch-up speed now ${catchUpSpeed}x")
                    continue
                }
                // Something went wrong: check the model again before the next start.
                if (error != null) availableLocale = null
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
            if (job == null || job == currentCoroutineContext()[Job]) {
                tap.stopStreaming()
                _state.update { it.copy(hearingAudio = false) }
            }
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

    private suspend fun nextPcm(): CaptionAudio.Pcm {
        while (true) {
            val item = tap.audio.receive()
            if (item is CaptionAudio.Pcm) return item
        }
    }

    /** One recognition session over a pipe. */
    private suspend fun session(rec: SpeechRecognizer, first: CaptionAudio.Pcm): SessionEnd = coroutineScope {
        val (readSide, writeSide) = ParcelFileDescriptor.createPipe()
        val source = AudioSource.fromPfd(readSide)
        var error: String? = null
        var overflow = false
        var seeked = false
        var segmentCut = false
        val segmenter = CaptionSegmenter()
        val startedAt = SystemClock.elapsedRealtime()
        streamPositionMs = first.positionMs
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
                            segmenter.onPartial(r.text)
                            if (_state.value.transcript.partial.isEmpty()) {
                                Log.d(TAG, "First partial after ${segmenter.audioSinceFinalMs} ms of audio (session ${now - startedAt} ms)")
                            }
                            if (_state.value.transcript.partial.isEmpty() || now - lastPartialAt >= PARTIAL_INTERVAL_MS) {
                                lastPartialAt = now
                                _state.update { it.copy(transcript = it.transcript.onPartial(r.text, streamPositionMs)) }
                            }
                        }
                        is SpeechRecognizerResponse.FinalTextResponse -> {
                            Log.d(TAG, "Final text (${r.text.length} chars) after ${segmenter.audioSinceFinalMs} ms of audio")
                            segmenter.onFinal(SystemClock.elapsedRealtime())
                            _state.update { it.copy(transcript = it.transcript.onFinal(r.text, streamPositionMs)) }
                        }
                        is SpeechRecognizerResponse.ErrorResponse -> if (isActive) {
                            Log.w(TAG, "Recognition error ${r.e.errorCode}", r.e)
                            if (r.e.errorCode == GenAiException.ErrorCode.AUDIO_BUFFER_OVERFLOW) overflow = true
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
        var writer: Job? = null
        // The recognizer is done: stop writing (a pending receive or pacing delay won't notice).
        collector.invokeOnCompletion {
            closeAll()
            writer?.cancel()
        }

        // Blocking pipe writes run off the main thread. Ending the stream (idle, seek, new episode)
        // closes the pipe, which tells ML Kit to finalize what it heard.
        // A backlog or a queue that built up (while the last session finalized) is fed a little
        // faster than real time, not all at once: ML Kit wants about real-time input, and the
        // position of the audio written stays close to what the recognizer is working on.
        val speed = catchUpSpeed
        writer = launch(Dispatchers.IO) {
            // A token bucket: up to [lead] ms ahead at once, refilled at [speed] x. After an overflow
            // (speed lowered) there's no head start either.
            val lead = if (speed >= INITIAL_CATCH_UP_SPEED) CATCH_UP_LEAD_MS.toDouble() else SLOW_LEAD_MS.toDouble()
            var budgetMs = lead
            var lastAt = SystemClock.elapsedRealtime()
            suspend fun pace(samples: Int) {
                val now = SystemClock.elapsedRealtime()
                budgetMs = min(lead, budgetMs + (now - lastAt) * speed)
                lastAt = now
                budgetMs -= samples * 1_000.0 / CaptionAudioTap.SAMPLE_RATE
                if (budgetMs < 0) delay((-budgetMs / speed).toLong())
            }
            // Long speech with no final text: end the session so the recognizer finalizes it.
            fun shouldCut(samples: ShortArray): Boolean {
                if (!segmenter.onAudio(samples, SystemClock.elapsedRealtime())) return false
                Log.d(TAG, "Ending a segment after ${segmenter.audioSinceFinalMs} ms of audio with no final text")
                segmentCut = true
                return true
            }
            try {
                ParcelFileDescriptor.AutoCloseOutputStream(writeSide).use { out ->
                    out.write(first.samples.toLeBytes())
                    if (isActive) _state.update { it.copy(hearingAudio = true) }
                    segmenter.onAudio(first.samples, SystemClock.elapsedRealtime())
                    pace(first.samples.size)
                    while (isActive && collector.isActive) {
                        val item = withTimeoutOrNull(IDLE_END_MS) { tap.audio.receive() } ?: break
                        when (item) {
                            is CaptionAudio.Pcm -> {
                                out.write(item.samples.toLeBytes())
                                item.positionMs?.let { streamPositionMs = it }
                                if (shouldCut(item.samples)) break
                                pace(item.samples.size)
                            }
                            CaptionAudio.Discontinuity -> {
                                seeked = true
                                break
                            }
                        }
                    }
                }
            } catch (e: IOException) {
                // The recognizer closed its end first.
            }
        }

        writer?.join()
        // After a seek with audio already waiting, the listener wants text for the new spot now:
        // the line cut off by the seek gets a moment to finish, not the full wait. (The end of an
        // episode also flushes, but nothing follows it, so it gets the full wait.)
        val cutShort = seeked && withTimeoutOrNull(SEEK_FINALIZE_MS) { collector.join() } == null && tap.hasAudio()
        if (cutShort) {
            collector.cancel()
        } else if (withTimeoutOrNull(FINALIZE_MS) { collector.join() } == null) {
            try {
                // It can suspend too when the recognizer is stuck: don't wait on it forever.
                withTimeoutOrNull(FINALIZE_MS) { rec.stopRecognition() }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "stopRecognition failed", e)
            }
            if (withTimeoutOrNull(FINALIZE_MS) { collector.join() } == null) collector.cancel()
        }
        closer.cancel()
        Log.d(
            TAG,
            "Session ended after ${SystemClock.elapsedRealtime() - startedAt} ms" +
                (if (segmentCut) ", segment cut" else "") + (if (seeked) ", seek" else "") + (error?.let { ", error: $it" } ?: ""),
        )
        SessionEnd(error, overflow, segmentCut)
    }

    companion object {
        private const val TAG = "LiveCaptions"
        /** No audio for this long (paused, buffering) ends the session so the last words get finalized. */
        private const val IDLE_END_MS = 1_500L
        private const val FINALIZE_MS = 4_000L
        private const val SEEK_FINALIZE_MS = 800L
        private const val INITIAL_CATCH_UP_SPEED = 2.0
        private const val CATCH_UP_LEAD_MS = 1_000L
        private const val MIN_CATCH_UP_SPEED = 1.25
        private const val SLOW_LEAD_MS = 200L
        private const val RETRY_DELAY_MS = 3_000L
        private const val MAX_FAILURES = 5
        private const val PARTIAL_INTERVAL_MS = 200L
        private const val RELEASE_WHEN_IDLE_MS = 30_000L
        private const val PERMISSION_ERROR = "INSUFFICIENT_PERMISSION"
    }
}
