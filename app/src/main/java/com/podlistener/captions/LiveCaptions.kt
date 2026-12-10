package com.podlistener.captions

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import android.util.Log
import com.google.mlkit.genai.speechrecognition.SpeechRecognizerOptions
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
import kotlinx.coroutines.cancel
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.io.FileDescriptor
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean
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
    /** The recognizer is online (Cantonese): the audio goes to Google. */
    val online: Boolean = false,
)

/** How a recognition session ended. [error] is null for a normal end. */
private class SessionEnd(
    val error: String? = null,
    val overflow: Boolean = false,
    val segmentCut: Boolean = false,
    val languageMissing: Boolean = false,
    val heardText: Boolean = false,
    val durationMs: Long = 0,
    /** Auto heard a language this session can't recognize (Cantonese): check again and switch. */
    val switchLanguage: Boolean = false,
)

/**
 * Near-real-time captions of whatever the player is playing, from an on-device speech engine
 * chosen in settings ([SpeechEngine]): Android's own recognizer ([PlatformRecognizer], streams
 * words and can switch between English and Mandarin), or ML Kit in basic or advanced (Gemini Nano)
 * mode ([MlKitEngine]). Nothing is saved: lines live in memory for the current episode. Nothing
 * leaves the device either, except with Cantonese, which only Google's online recognizer offers:
 * then the audio goes to Google.
 *
 * Recognizes only while the captions page is visible ([setVisible]). While the full player is open
 * ([setPlayerOpen]) it gets ready: the engine is checked ahead of time and [tap] keeps a few
 * seconds of audio, so text appears as soon as the page is swiped to. Audio is written to the
 * engine through a pipe, one recognition session per stretch of continuous audio (a pause, seek or
 * episode change ends the session).
 */
class LiveCaptions(
    private val context: Context,
    private val playerPositionMs: () -> Long?,
    /** The caption engine setting: [ENGINE_ANDROID], [ENGINE_MLKIT_BASIC] or [ENGINE_MLKIT_ADVANCED]. */
    private val captionEngine: () -> String = { ENGINE_ANDROID },
    /** The caption language setting: [LANGUAGE_AUTO], [LANGUAGE_ENGLISH], [LANGUAGE_CHINESE] or [LANGUAGE_CANTONESE]. */
    private val captionLanguage: () -> String = { LANGUAGE_AUTO },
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
    private var engine: SpeechEngine? = null
    private var engineName: String? = null
    private var playerOpen = false
    private var warmJob: Job? = null
    /** The settings ([settingsKey]) whose models were last found installed, so the next start can skip the check. */
    private var availableKey: String? = null
    /** The languages those settings resolved to (the engine's own tags). */
    private var availableLanguages: CaptionLanguages? = null
    /** Models the last check found missing, for [downloadModel], and the settings they're for. */
    private var missingLanguages: List<String> = emptyList()
    private var missingKey: String? = null
    /** The settings the running (or last) download is for. */
    private var downloadKey: String? = null
    /** The settings the running (or last) warm-up checks. */
    private var warmKey: String? = null
    /** The settings the current (or last) run started with. */
    private var runningKey: String? = null
    /** The language family ("en", "zh") last heard with confidence, which Auto starts in. */
    @Volatile private var lastDetected: String? = null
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
            lastDetected = null
            // A run keeps its languages (Auto's switch to Cantonese, say): start over for this episode.
            if (job?.isActive == true) stop()
        }
        this.visible = visible
        if (visible) start() else stop()
    }

    /**
     * Called while the full player is showing (either page, app resumed) and captions are on. Keeps
     * a short audio backlog and checks the engine ahead of time, so the captions page starts fast.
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

    private fun settingsKey() = "${captionEngine()}/${captionLanguage()}"

    private fun supported(engine: String = captionEngine()): Boolean = Build.VERSION.SDK_INT >= minSdk(engine)

    private fun minSdk(engine: String) =
        if (engine == ENGINE_ANDROID) Build.VERSION_CODES.TIRAMISU else Build.VERSION_CODES.S

    private fun warmUp() {
        // Something is using (or still unwinding from) the engine: it's warm enough.
        if (warmJob?.isCompleted == false || lastRun?.isCompleted == false || downloadJob?.isCompleted == false) return
        val engineSetting = captionEngine()
        val languageSetting = captionLanguage()
        if (!supported(engineSetting)) return
        if (context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) return
        val key = "$engineSetting/$languageSetting"
        if (availableKey == key) return
        warmKey = key
        warmJob = scope.launch {
            try {
                val check = engine(engineSetting).check(languageSetting, lastDetected)
                if (check is EngineCheck.Available) {
                    remember(key, check.languages)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // The captions page runs the full check and shows what's wrong.
                Log.w(TAG, "Speech recognition warm-up failed", e)
            }
        }
    }

    fun downloadModel() {
        // Only from the offer (a stale tap after the page moved on does nothing), and never beside
        // a run that's using the engine.
        if (_state.value.status != CaptionStatus.Downloadable) return
        if (downloadJob?.isCompleted == false || lastRun?.isCompleted == false) return
        val engineSetting = captionEngine()
        val key = settingsKey()
        // The offer was for other settings (changed since): check afresh.
        if (key != missingKey || !supported(engineSetting)) {
            retry()
            return
        }
        val languages = missingLanguages
        downloadKey = key
        downloadJob = scope.launch {
            var scheduled = false
            try {
                setStatus(CaptionStatus.Downloading(0, 0))
                // A warm-up check on the same engine could drop the connection mid-download.
                warmJob?.cancelAndJoin()
                coroutineScope {
                    var lastNewsAt = SystemClock.elapsedRealtime()
                    // A service that dies mid-download never says so: give up when nothing comes.
                    val watchdog = launch {
                        while (true) {
                            delay(5_000)
                            if (SystemClock.elapsedRealtime() - lastNewsAt > DOWNLOAD_STALL_MS) {
                                throw IOException("The download stopped. Try again.")
                            }
                        }
                    }
                    engine(engineSetting).download(languages).collect { d ->
                        lastNewsAt = SystemClock.elapsedRealtime()
                        when (d) {
                            is EngineDownload.Progress -> setStatus(CaptionStatus.Downloading(d.done, d.total))
                            EngineDownload.Scheduled -> scheduled = true
                        }
                    }
                    watchdog.cancel()
                }
                Log.d(TAG, "Model download ${if (scheduled) "scheduled" else "done"}")
                setStatus(CaptionStatus.Off)
                availableKey = null
                // A scheduled download shows as downloading until the models are in.
                if (visible) start()
            } catch (e: CancellationException) {
                // Stopped for other settings: don't leave its progress showing.
                if (_state.value.status is CaptionStatus.Downloading) setStatus(CaptionStatus.Off)
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "Model download failed", e)
                // The service may have died: reconnect next time. (Nothing else uses the engine
                // during a download: runs wait for it.)
                dropEngine()
                setStatus(CaptionStatus.Error(e.message ?: "Download failed"))
            } finally {
                releaseWhenIdle()
            }
        }
    }

    /** The caption engine or language setting changed: a showing captions page switches now. */
    fun onSettingsChanged() {
        val key = settingsKey()
        // Auto's switch to Cantonese doesn't outlast a settings change: listen on-device first again.
        if (lastDetected == "yue") lastDetected = null
        // A check or download for other settings is moot now.
        if (warmJob?.isActive == true && warmKey != key) warmJob?.cancel()
        if (downloadJob?.isCompleted == false && downloadKey != key) downloadJob?.cancel()
        if (!visible || runningKey == null || runningKey == key) return
        // Running, or stopped on a status for the old settings (download offer, error): start over.
        stop()
        setStatus(CaptionStatus.Off)
        start()
    }

    /** After an error: start over if the page is showing. */
    fun retry() {
        availableKey = null // check again: the model may have gone
        if (lastDetected == "yue") lastDetected = null // and listen on-device first again
        setStatus(CaptionStatus.Off)
        if (visible) {
            stop()
            start(fresh = true)
        }
    }

    /** [fresh]: reconnect to the speech service (it may have died) once nothing uses it. */
    private fun start(fresh: Boolean = false) {
        if (job?.isActive == true) return
        // A stop() just before (episode change) may still be unwinding; never run two sessions at once.
        val previous = lastRun
        job = scope.launch {
            previous?.cancelAndJoin()
            if (fresh) {
                warmJob?.cancelAndJoin()
                releaseEngine() // a running download keeps its connection
            }
            run()
        }.also { lastRun = it }
    }

    private fun stop() {
        val running = job ?: return
        job = null
        tap.stopStreaming()
        running.cancel()
        _state.update { it.copy(transcript = it.transcript.endUtterance(), hearingAudio = false) }
        val status = _state.value.status
        val polling = status is CaptionStatus.Downloading && downloadJob?.isCompleted != false
        if (status == CaptionStatus.Listening || status == CaptionStatus.Checking || polling) {
            setStatus(CaptionStatus.Off)
        }
        releaseWhenIdle()
    }

    /**
     * Releases the speech service binding once no warm-up or session is using it (or unwinding)
     * and neither the page nor the player is showing. A download keeps it.
     */
    private fun releaseWhenIdle() {
        scope.launch {
            while (true) {
                val pending = listOfNotNull(warmJob, lastRun, downloadJob).firstOrNull { !it.isCompleted } ?: break
                pending.join()
            }
            if (job == null && !playerOpen) releaseEngine()
        }
    }

    /** Only when nothing else is using the engine (see [releaseWhenIdle]). */
    private fun releaseEngine() {
        if (downloadJob?.isCompleted == false) return
        dropEngine()
    }

    private fun dropEngine() {
        engine?.release()
        engine = null
        engineName = null
    }

    /**
     * Remembers what [key]'s settings resolve to, so the next start skips the check. Auto's switch
     * to Cantonese is for the episode playing only, so it's never remembered.
     */
    private fun remember(key: String, languages: CaptionLanguages) {
        if (key.endsWith("/$LANGUAGE_AUTO") && PlatformRecognizer.isOnline(languages.primary)) return
        availableKey = key
        availableLanguages = languages
    }

    private fun setStatus(status: CaptionStatus) = _state.update { it.copy(status = status) }

    /** The engine [name] names; a different one than before replaces it (and its download stops). */
    private fun engine(name: String): SpeechEngine {
        engine?.let {
            if (name == engineName) return it
            if (downloadKey?.substringBefore('/') == engineName) downloadJob?.cancel()
            it.release()
        }
        val next: SpeechEngine = when {
            name == ENGINE_MLKIT_BASIC -> MlKitEngine(SpeechRecognizerOptions.Mode.MODE_BASIC)
            name == ENGINE_MLKIT_ADVANCED -> MlKitEngine(SpeechRecognizerOptions.Mode.MODE_ADVANCED)
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU -> PlatformRecognizer(context)
            else -> MlKitEngine(SpeechRecognizerOptions.Mode.MODE_BASIC)
        }
        engine = next
        engineName = name
        return next
    }

    private suspend fun run() {
        // The settings this run uses throughout; a change restarts it (onSettingsChanged).
        val engineSetting = captionEngine()
        val languageSetting = captionLanguage()
        val key = "$engineSetting/$languageSetting"
        runningKey = key
        // A download for other settings is moot (and must not overwrite this run's status).
        downloadJob?.takeIf { !it.isCompleted && downloadKey != key }?.cancelAndJoin()
        if (!supported(engineSetting)) {
            val version = if (minSdk(engineSetting) == Build.VERSION_CODES.TIRAMISU) "13" else "12"
            setStatus(CaptionStatus.Unavailable("This caption engine needs Android $version or newer."))
            return
        }
        if (context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            setStatus(CaptionStatus.NeedsPermission)
            return
        }
        // Warmed up while the player page was showing: skip the check (and the spinner). A download
        // in progress shows its own progress.
        if (availableKey != key && downloadJob?.isActive != true) setStatus(CaptionStatus.Checking)
        warmJob?.join()
        // Check once the download for these settings is done. If it failed, its error stays up:
        // Retry starts over.
        downloadJob?.takeIf { !it.isCompleted }?.let { download ->
            download.join()
            if (_state.value.status is CaptionStatus.Error) return
        }
        var languages = (if (availableKey == key) availableLanguages else null) ?: run {
            setStatus(CaptionStatus.Checking)
            awaitAvailable(engineSetting, languageSetting) ?: return
        }
        remember(key, languages)

        _state.update { it.copy(online = PlatformRecognizer.isOnline(languages.primary)) }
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
                    releaseEngine()
                    nextPcm()
                }
                val ordered = ordered(languages, languageSetting)
                // Auto, on-device: a steady Cantonese detection switches to the online recognizer.
                val canSwitch = languageSetting == LANGUAGE_AUTO && engineSetting == ENGINE_ANDROID &&
                    !PlatformRecognizer.isOnline(ordered.primary)
                val end = session(engine(engineSetting), engineSetting, ordered, first, canSwitch)
                val error = end.error
                _state.update {
                    // A cut segment whose final text didn't come keeps the words that were showing.
                    // After a seek or an error the half-heard line is dropped. More audio is on its
                    // way only after a cut (the stream otherwise ended: pause, seek, error).
                    val transcript = if (end.segmentCut) it.transcript.commitPartial() else it.transcript.endUtterance()
                    val more = end.segmentCut && error == null && !end.languageMissing
                    it.copy(transcript = transcript, hearingAudio = more)
                }
                if (end.overflow) {
                    if (catchUpSpeed > MIN_CATCH_UP_SPEED) {
                        // Fed too fast: slow down and carry on with the audio that's waiting.
                        catchUpSpeed = (catchUpSpeed / 1.6).coerceAtLeast(MIN_CATCH_UP_SPEED)
                        Log.i(TAG, "Audio buffer overflow; catch-up speed now ${catchUpSpeed}x")
                    } else {
                        // Already at the slowest: skip the audio that piled up and carry on.
                        Log.i(TAG, "Audio buffer overflow at ${catchUpSpeed}x; skipping the queued audio")
                        if (!end.heardText && ++failures >= MAX_FAILURES) {
                            availableKey = null
                            setStatus(CaptionStatus.Error(error ?: "Audio buffer overflow"))
                            return
                        }
                        tap.drain()
                    }
                    continue
                }
                if (end.switchLanguage) {
                    availableKey = null
                    setStatus(CaptionStatus.Checking)
                    languages = awaitAvailable(engineSetting, languageSetting) ?: return
                    remember(key, languages)
                    _state.update { it.copy(online = PlatformRecognizer.isOnline(languages.primary)) }
                    setStatus(CaptionStatus.Listening)
                    // The audio waiting goes to the new session: nothing is skipped.
                    continue
                }
                if (end.languageMissing) {
                    // The model went (or was never really in): check again, offer the download.
                    // Bounded: an engine that says "available" but then refuses mustn't loop.
                    availableKey = null
                    if (++failures >= MAX_FAILURES) {
                        setStatus(CaptionStatus.Error("The speech recognizer can't use ${languages.primary} here."))
                        return
                    }
                    setStatus(CaptionStatus.Checking)
                    delay(RETRY_DELAY_MS)
                    languages = awaitAvailable(engineSetting, languageSetting) ?: return
                    remember(key, languages)
                    _state.update { it.copy(online = PlatformRecognizer.isOnline(languages.primary)) }
                    setStatus(CaptionStatus.Listening)
                    tap.drain()
                    continue
                }
                if (error == null) {
                    // Only a session that produced text proves the engine works.
                    if (end.heardText) failures = 0
                    if (_state.value.status != CaptionStatus.Listening) setStatus(CaptionStatus.Listening)
                    // Ended at once without a word (music, or the service rejects the audio):
                    // don't start session after session back to back.
                    if (!end.heardText && end.durationMs < QUICK_END_MS) delay(QUICK_END_MS)
                } else if (PERMISSION_ERROR in error) {
                    // Retrying can't help; say what's missing.
                    setStatus(CaptionStatus.NeedsPermission)
                    return
                } else {
                    // The service may have died or got stuck: reconnect for the next session.
                    releaseEngine()
                    if (++failures >= MAX_FAILURES) {
                        availableKey = null
                        setStatus(CaptionStatus.Error(error))
                        return
                    }
                    delay(RETRY_DELAY_MS)
                    tap.drain() // don't burst seconds of stale audio into the next session
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // Out of file descriptors, a service that throws: show it rather than crash.
            Log.w(TAG, "Live captions failed", e)
            availableKey = null
            setStatus(CaptionStatus.Error(e.message ?: e.javaClass.simpleName))
        } finally {
            // Only the current run owns the tap; a cancelled older one must not switch it off.
            if (job == null || job == currentCoroutineContext()[Job]) {
                tap.stopStreaming()
                _state.update { it.copy(hearingAudio = false, online = false) }
            }
        }
    }

    /** The languages to use, or null when the page should show a status instead of listening. */
    private suspend fun awaitAvailable(engineSetting: String, languageSetting: String): CaptionLanguages? {
        while (true) {
            val check = try {
                engine(engineSetting).check(languageSetting, lastDetected)
            } catch (e: CancellationException) {
                throw e
            } catch (e: IOException) {
                // The service didn't answer: worth a retry.
                Log.w(TAG, "Speech recognition check failed", e)
                setStatus(CaptionStatus.Error(e.message ?: "The speech service didn't answer."))
                return null
            } catch (e: Exception) {
                Log.w(TAG, "Speech recognition not available", e)
                EngineCheck.Unavailable("On-device speech recognition isn't available here (${e.message}).")
            }
            when (check) {
                is EngineCheck.Available -> return check.languages
                is EngineCheck.Downloadable -> {
                    missingLanguages = check.missing
                    missingKey = "$engineSetting/$languageSetting"
                    setStatus(CaptionStatus.Downloadable)
                    return null
                }
                EngineCheck.Downloading -> {
                    if (_state.value.status !is CaptionStatus.Downloading) setStatus(CaptionStatus.Downloading(0, 0))
                    delay(2_000)
                }
                is EngineCheck.Unavailable -> {
                    setStatus(CaptionStatus.Unavailable(check.reason))
                    return null
                }
            }
        }
    }

    /** Auto: start each session in the language heard last (the engine may still switch). */
    private fun ordered(languages: CaptionLanguages, languageSetting: String): CaptionLanguages {
        if (languageSetting != LANGUAGE_AUTO) return languages
        // Nothing heard yet in this episode: English first.
        val heard = lastDetected ?: "en"
        val first = languages.all.firstOrNull { languageFamily(it) == heard } ?: return languages
        return CaptionLanguages(first, languages.all - first)
    }

    private suspend fun nextPcm(): CaptionAudio.Pcm {
        while (true) {
            val item = tap.audio.receive()
            if (item is CaptionAudio.Pcm) return item
        }
    }

    /** One recognition session over a pipe. */
    private suspend fun session(
        rec: SpeechEngine,
        engineSetting: String,
        languages: CaptionLanguages,
        first: CaptionAudio.Pcm,
        canSwitchToCantonese: Boolean,
    ): SessionEnd = coroutineScope {
        val (readSide, writeSide) = ParcelFileDescriptor.createPipe()
        var error: String? = null
        var overflow = false
        var languageMissing = false
        var seeked = false
        var segmentCut = false
        val segmenter = CaptionSegmenter()
        val startedAt = SystemClock.elapsedRealtime()
        streamPositionMs = first.positionMs
        Log.d(TAG, "Session start ($engineSetting): ${languages.primary}" + (if (languages.switchTo.isEmpty()) "" else ", may switch to ${languages.switchTo}"))
        // Our read end goes as soon as the engine finishes or the session is cancelled. The write
        // end is closed only by the writer (cancelled then too), so no thread closes an fd that
        // another may be writing to.
        val closer = launch {
            try {
                awaitCancellation()
            } finally {
                runCatching { readSide.close() }
            }
        }

        var lastPartialAt = 0L
        var partials = 0
        var heardText = false
        var lastLanguage: String? = null
        /** The latest detections ("" for an unconfident one), for the switch to Cantonese. */
        val recentDetections = ArrayDeque<String>()
        var switchLanguage = false
        val collector = launch {
            try {
                rec.recognize(languages, readSide).collect { event ->
                    when (event) {
                        // The service holds its own copy now. Without ours, a service that stops
                        // reading makes the next write fail instead of filling the pipe.
                        EngineEvent.Ready -> runCatching { readSide.close() }
                        is EngineEvent.Partial -> {
                            // Hypotheses arrive many times a second; redrawing each one costs more
                            // than it shows. The first of an utterance always goes through (it fixes
                            // the line's position); the final text replaces whatever was skipped.
                            val now = SystemClock.elapsedRealtime()
                            partials++
                            if (event.text.isNotBlank()) heardText = true
                            segmenter.onPartial(event.text)
                            if (_state.value.transcript.partial.isEmpty() && event.text.isNotBlank()) {
                                Log.d(TAG, "First partial after ${segmenter.audioSinceFinalMs} ms of audio (session ${now - startedAt} ms)")
                            }
                            if (_state.value.transcript.partial.isEmpty() || now - lastPartialAt >= PARTIAL_INTERVAL_MS) {
                                lastPartialAt = now
                                _state.update { it.copy(transcript = it.transcript.onPartial(event.text, streamPositionMs)) }
                            }
                        }
                        is EngineEvent.Final -> {
                            Log.d(TAG, "Final text (${event.text.length} chars, ${event.text.count { it in CaptionSegmenter.PUNCTUATION }} punctuation) after ${segmenter.audioSinceFinalMs} ms of audio, $partials partials")
                            partials = 0
                            if (event.text.isNotBlank()) heardText = true
                            segmenter.onFinal(SystemClock.elapsedRealtime())
                            _state.update { it.copy(transcript = it.transcript.onFinal(event.text, streamPositionMs)) }
                        }
                        is EngineEvent.Language -> {
                            // Reported many times a second: log changes only.
                            val heard = "${event.tag}${if (event.confident) "" else " (not confident)"}"
                            if (heard != lastLanguage) Log.d(TAG, "Language detected: $heard")
                            lastLanguage = heard
                            // Only a confident English or Chinese detection steers the next session.
                            val family = languageFamily(event.tag)
                            if (event.confident && family in setOf("en", "zh")) lastDetected = family
                            if (canSwitchToCantonese && !switchLanguage) {
                                recentDetections.addLast(if (event.confident) family else "")
                                if (recentDetections.size > CANTONESE_WINDOW) recentDetections.removeFirst()
                                if (recentDetections.count { it == "yue" } >= CANTONESE_SWITCH) {
                                    // Steady Cantonese (a couple of seconds of it): this session
                                    // can't caption it. End it; the next one is online.
                                    Log.i(TAG, "Cantonese detected: switching to Google's online recognizer")
                                    lastDetected = "yue"
                                    switchLanguage = true
                                    // Stop at once: events still buffered mustn't undo the switch.
                                    this@launch.cancel()
                                    throw CancellationException("Switching to Cantonese")
                                }
                            }
                        }
                        is EngineEvent.Failure -> if (isActive) {
                            when (event.kind) {
                                FailureKind.NO_SPEECH -> Log.d(TAG, "Session ended without speech (${event.message})")
                                FailureKind.LANGUAGE_MISSING -> {
                                    Log.w(TAG, event.message)
                                    languageMissing = true
                                }
                                FailureKind.PERMISSION -> error = PERMISSION_ERROR
                                FailureKind.OVERFLOW -> {
                                    Log.w(TAG, event.message)
                                    overflow = true
                                    error = event.message
                                }
                                FailureKind.OTHER -> {
                                    Log.w(TAG, event.message)
                                    error = event.message
                                }
                            }
                        }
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
            runCatching { readSide.close() }
            writer?.cancel()
        }
        val stalled = AtomicBoolean(false)

        // Pipe writes run off the main thread. Ending the stream (idle, seek, new episode) closes
        // the pipe, which tells the engine to finish what it heard.
        // A backlog or a queue that built up (while the last session finished) is fed a little
        // faster than real time, not all at once: ML Kit wants about real-time input, and the
        // position of the audio written stays close to what the recognizer is working on.
        val speed = catchUpSpeed
        val writeJob = launch(Dispatchers.IO) {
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
            val out = writeSide.fileDescriptor
            try {
                Os.fcntlInt(out, OsConstants.F_SETFL, OsConstants.O_NONBLOCK)
                writeAll(out, first.samples.toLeBytes())
                if (isActive) _state.update { it.copy(hearingAudio = true) }
                segmenter.onAudio(first.samples, SystemClock.elapsedRealtime())
                pace(first.samples.size)
                while (isActive && collector.isActive) {
                    val item = withTimeoutOrNull(IDLE_END_MS) { tap.audio.receive() } ?: break
                    when (item) {
                        is CaptionAudio.Pcm -> {
                            writeAll(out, item.samples.toLeBytes())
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
            } catch (e: StalledException) {
                stalled.set(true)
            } catch (e: IOException) {
                // The recognizer closed its end first.
            } catch (e: ErrnoException) {
                // Same, as a raw error (EPIPE).
            } finally {
                // End of stream: the recognizer finishes what it heard.
                runCatching { writeSide.close() }
            }
        }
        writer = writeJob
        // Cancelled before it ran, its body never closed the write end.
        writeJob.invokeOnCompletion { runCatching { writeSide.close() } }

        writeJob.join()
        // After a seek with audio already waiting, the listener wants text for the new spot now:
        // the line cut off by the seek gets a moment to finish, not the full wait. (The end of an
        // episode also flushes, but nothing follows it, so it gets the full wait.)
        if (stalled.get()) {
            // The engine stopped reading: waiting for it to finish would only freeze the captions.
            Log.w(TAG, "The recognizer stopped reading audio")
            if (error == null) error = "The speech recognizer stopped responding."
            collector.cancel()
        } else if (seeked && withTimeoutOrNull(SEEK_FINALIZE_MS) { collector.join() } == null && tap.hasAudio()) {
            collector.cancel()
        } else if (withTimeoutOrNull(FINALIZE_MS) { collector.join() } == null) {
            // The stream's end didn't finish it: ask the engine directly, then give up.
            rec.finish()
            if (withTimeoutOrNull(FINALIZE_MS) { collector.join() } == null) collector.cancel()
        }
        closer.cancel()
        Log.d(
            TAG,
            "Session ended after ${SystemClock.elapsedRealtime() - startedAt} ms" +
                (if (segmentCut) ", segment cut" else "") + (if (seeked) ", seek" else "") + (error?.let { ", error: $it" } ?: ""),
        )
        SessionEnd(error, overflow, segmentCut, languageMissing, heardText, SystemClock.elapsedRealtime() - startedAt, switchLanguage)
    }

    private class StalledException : IOException()

    /**
     * Writes all of [bytes] to the non-blocking pipe [fd], waiting (cancellably) while it's full.
     * Full for [STALL_MS] means the recognizer stopped reading.
     */
    private suspend fun writeAll(fd: FileDescriptor, bytes: ByteArray) {
        var offset = 0
        var fullSince = 0L
        while (offset < bytes.size) {
            try {
                offset += Os.write(fd, bytes, offset, bytes.size - offset)
                fullSince = 0L
            } catch (e: ErrnoException) {
                if (e.errno != OsConstants.EAGAIN) throw e
                val now = SystemClock.elapsedRealtime()
                if (fullSince == 0L) fullSince = now else if (now - fullSince > STALL_MS) throw StalledException()
                delay(PIPE_FULL_WAIT_MS)
            }
        }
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
        private const val QUICK_END_MS = 1_000L
        private const val STALL_MS = 5_000L
        private const val PIPE_FULL_WAIT_MS = 20L
        /** Detections come many times a second: 40 Cantonese ones of the last 50 is a couple of seconds of it. */
        private const val CANTONESE_WINDOW = 50
        private const val CANTONESE_SWITCH = 40
        /** No word from a download for this long: it died. */
        private const val DOWNLOAD_STALL_MS = 180_000L

        const val ENGINE_ANDROID = "android"
        const val ENGINE_MLKIT_BASIC = "mlkit_basic"
        const val ENGINE_MLKIT_ADVANCED = "mlkit_advanced"
        val ENGINES = listOf(ENGINE_ANDROID, ENGINE_MLKIT_BASIC, ENGINE_MLKIT_ADVANCED)

        const val LANGUAGE_AUTO = "auto"
        const val LANGUAGE_ENGLISH = "en"
        const val LANGUAGE_CHINESE = "zh"
        /** Android's recognizer only, online. */
        const val LANGUAGE_CANTONESE = "yue"
        val LANGUAGES = listOf(LANGUAGE_AUTO, LANGUAGE_ENGLISH, LANGUAGE_CHINESE, LANGUAGE_CANTONESE)
    }
}
