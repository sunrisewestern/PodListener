package com.podlistener.captions

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.media.AudioFormat
import android.os.Build
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.speech.ModelDownloadListener
import android.speech.RecognitionListener
import android.speech.RecognitionService
import android.speech.RecognitionSupport
import android.speech.RecognitionSupportCallback
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.util.Log
import androidx.annotation.RequiresApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import java.io.IOException
import java.util.Locale
import kotlin.coroutines.resume

/**
 * Android's own on-device speech recognizer ([SpeechRecognizer.createOnDeviceSpeechRecognizer]),
 * fed the player's audio through a pipe ([RecognizerIntent.EXTRA_AUDIO_SOURCE]) instead of the
 * microphone. On Google phones it's Google's on-device recognizer (Speech Services by Google): it
 * streams words as they're spoken and corrects them as it hears more. One continuous "segmented"
 * session per stretch of audio: a final line per segment, until the pipe is closed. On Android 14+
 * Auto lets it switch between English and Mandarin mid-stream.
 */
@RequiresApi(Build.VERSION_CODES.TIRAMISU)
class PlatformRecognizer(private val context: Context) : SpeechEngine {
    private var recognizer: SpeechRecognizer? = null
    /** Whether [recognizer] is the online one (for Cantonese). */
    private var recognizerOnline = false
    /** Downloads the service scheduled for later (e.g. Wi-Fi), and when: reported as downloading meanwhile. */
    private val scheduled = mutableMapOf<String, Long>()

    private fun recognizer(online: Boolean = false): SpeechRecognizer {
        recognizer?.let { if (recognizerOnline == online) return it else release() }
        // Online: Speech Services by Google by name, not whatever the phone's default recognition
        // service is (one that ignores EXTRA_AUDIO_SOURCE would open the microphone instead).
        val created = if (online) {
            SpeechRecognizer.createSpeechRecognizer(context, GOOGLE_SPEECH_SERVICE)
        } else {
            SpeechRecognizer.createOnDeviceSpeechRecognizer(context)
        }
        recognizer = created
        recognizerOnline = online
        return created
    }

    override fun release() {
        recognizer?.destroy()
        recognizer = null
    }

    private fun intent(language: String, switchTo: List<String> = emptyList()) =
        Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, language)
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            if (!isOnline(language)) {
                putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, true)
            } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                // Asked in case the service supports it: for Cantonese it still sends none (tested
                // December 2026), so the captions break lines at pauses instead (CaptionSegmenter).
                putExtra(RecognizerIntent.EXTRA_ENABLE_FORMATTING, RecognizerIntent.FORMATTING_OPTIMIZE_QUALITY)
            }
            if (switchTo.isNotEmpty() && Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                putExtra(RecognizerIntent.EXTRA_ENABLE_LANGUAGE_SWITCH, RecognizerIntent.LANGUAGE_SWITCH_BALANCED)
                putStringArrayListExtra(RecognizerIntent.EXTRA_LANGUAGE_SWITCH_ALLOWED_LANGUAGES, ArrayList(listOf(language) + switchTo))
            }
        }

    // ---- availability ---- //

    override suspend fun check(setting: String, heard: String?): EngineCheck {
        // Chosen, or heard in Auto (until the episode changes).
        if (setting == LiveCaptions.LANGUAGE_CANTONESE || (setting == LiveCaptions.LANGUAGE_AUTO && heard == "yue")) {
            // No on-device Cantonese model is offered (Google's on-device recognizer identifies
            // Cantonese but has no language pack for it): only the online recognizer.
            val service = Intent(RecognitionService.SERVICE_INTERFACE).setComponent(GOOGLE_SPEECH_SERVICE)
            if (context.packageManager.resolveService(service, 0) == null) {
                return EngineCheck.Unavailable("Cantonese captions need Speech Services by Google, which isn't on this phone.")
            }
            return EngineCheck.Available(CaptionLanguages(CANTONESE_TAG))
        }
        if (!SpeechRecognizer.isOnDeviceRecognitionAvailable(context)) {
            return EngineCheck.Unavailable("This phone has no on-device speech recognizer.")
        }
        val support = support(ENGLISH_TAGS.first())
        Log.d(
            TAG,
            "On-device languages: installed=${support?.installedOnDeviceLanguages} " +
                "pending=${support?.pendingOnDeviceLanguages} supported=${support?.supportedOnDeviceLanguages}",
        )
        val english = pick(englishCandidates(), support)
        val chinese = pick(CHINESE_TAGS, support)
        val wanted = when {
            setting == LiveCaptions.LANGUAGE_ENGLISH -> listOf(english)
            setting == LiveCaptions.LANGUAGE_CHINESE -> listOf(chinese)
            // Switching mid-stream needs Android 14: before that Auto is English.
            Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE -> listOf(english)
            // Start in the language heard last; the recognizer can switch to the other.
            heard == "zh" -> listOf(chinese, english)
            else -> listOf(english, chinese)
        }
        // The service can't say: try anyway with the usual tags.
        if (support == null) return EngineCheck.Available(CaptionLanguages(wanted.first(), wanted.drop(1)))

        val installed = support.installedOnDeviceLanguages.lower()
        val pending = support.pendingOnDeviceLanguages.lower()
        val supported = support.supportedOnDeviceLanguages.lower() + pending + installed
        val known = wanted.filter { it.lowercase() in supported }
        if (known.isEmpty()) {
            val name = if (setting == LiveCaptions.LANGUAGE_CHINESE) "Chinese" else "English"
            return EngineCheck.Unavailable("This phone's speech recognizer has no on-device model for $name.")
        }
        if (known.any { it.lowercase() in pending }) return EngineCheck.Downloading
        val missing = known.filter { it.lowercase() !in installed }
        if (missing.isNotEmpty()) {
            // Scheduled earlier (waiting for Wi-Fi, say): keep reporting it as downloading for a while.
            val now = SystemClock.elapsedRealtime()
            val waiting = missing.all { tag -> scheduled[tag.lowercase()]?.let { now - it < SCHEDULED_WAIT_MS } == true }
            return if (waiting) EngineCheck.Downloading else EngineCheck.Downloadable(missing)
        }
        return EngineCheck.Available(CaptionLanguages(known.first(), known.drop(1)))
    }

    private fun List<String>.lower() = map { it.lowercase() }

    private fun englishCandidates(): List<String> {
        val phone = Locale.getDefault()
        // Language and region only: Android 14's regional preferences add "-u-..." extensions.
        val plain = Locale.Builder().setLanguage(phone.language).setRegion(phone.country).build().toLanguageTag()
        return (if (phone.language == "en") listOf(plain) else emptyList()) + ENGLISH_TAGS
    }

    /**
     * The service's own spelling of the best candidate: an installed one first, then one on its
     * way, then one it can download; any of the same language before giving up.
     */
    private fun pick(candidates: List<String>, support: RecognitionSupport?): String {
        if (support == null) return candidates.first()
        val family = languageFamily(candidates.first())
        for (list in listOf(support.installedOnDeviceLanguages, support.pendingOnDeviceLanguages, support.supportedOnDeviceLanguages)) {
            candidates.forEach { c -> list.firstOrNull { it.equals(c, ignoreCase = true) }?.let { return it } }
            list.firstOrNull { languageFamily(it) == family }?.let { return it }
        }
        return candidates.first()
    }

    /**
     * What the on-device service supports and has installed; null if it can't say. A service that
     * died never answers: after [SUPPORT_TIMEOUT_MS] the recognizer is dropped (the next call binds
     * afresh) and this returns null.
     */
    private suspend fun support(language: String): RecognitionSupport? =
        when (val answer = withTimeoutOrNull(SUPPORT_TIMEOUT_MS) { askSupport(language) }) {
            null -> {
                Log.w(TAG, "checkRecognitionSupport didn't answer; reconnecting next time")
                release()
                null
            }
            is RecognitionSupport -> answer
            else -> null // it answered with an error
        }

    private suspend fun askSupport(language: String): Any = suspendCancellableCoroutine { cont ->
        recognizer().checkRecognitionSupport(
            intent(language),
            context.mainExecutor,
            object : RecognitionSupportCallback {
                override fun onSupportResult(recognitionSupport: RecognitionSupport) {
                    if (cont.isActive) cont.resume(recognitionSupport)
                }

                override fun onError(error: Int) {
                    Log.w(TAG, "checkRecognitionSupport failed: ${errorName(error)}")
                    if (cont.isActive) cont.resume(error)
                }
            },
        )
    }

    // ---- downloads ---- //

    override fun download(missing: List<String>): Flow<EngineDownload> = flow {
        var anyScheduled = false
        missing.forEachIndexed { i, language ->
            Log.d(TAG, "Downloading the on-device model for $language")
            emit(EngineDownload.Progress(i * 100L, missing.size * 100L))
            downloadOne(language).collect { percent ->
                if (percent == null) {
                    anyScheduled = true
                    scheduled[language.lowercase()] = SystemClock.elapsedRealtime()
                } else {
                    emit(EngineDownload.Progress(i * 100L + percent, missing.size * 100L))
                }
            }
        }
        if (anyScheduled) emit(EngineDownload.Scheduled)
    }

    /** Percent done; null when the service scheduled it for later. */
    private fun downloadOne(language: String): Flow<Int?> = callbackFlow {
        var answerTimeout: Job? = null
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            var heard = false
            recognizer().triggerModelDownload(
                intent(language),
                context.mainExecutor,
                object : ModelDownloadListener {
                    override fun onProgress(completedPercent: Int) {
                        heard = true
                        trySend(completedPercent)
                    }

                    override fun onSuccess() {
                        heard = true
                        trySend(100)
                        close()
                    }

                    override fun onScheduled() {
                        heard = true
                        trySend(null)
                        close()
                    }

                    override fun onError(error: Int) {
                        heard = true
                        if (isClosedForSend) {
                            // Too late: timed out or cancelled meanwhile.
                        } else if (error == SpeechRecognizer.ERROR_CANNOT_LISTEN_TO_DOWNLOAD_EVENTS) {
                            // The service won't report progress: start it without, and poll.
                            recognizer().triggerModelDownload(intent(language))
                            trySend(null)
                            close()
                        } else {
                            close(IOException("Speech model download failed: ${errorName(error)}"))
                        }
                    }
                },
            )
            // A service that died never answers.
            answerTimeout = launch {
                delay(DOWNLOAD_ANSWER_TIMEOUT_MS)
                if (!heard) {
                    release()
                    close(IOException("The speech service didn't answer. Try again."))
                }
            }
        } else {
            recognizer().triggerModelDownload(intent(language))
            trySend(null)
            close()
        }
        // Done: the flow would otherwise wait for the timeout to run out.
        awaitClose { answerTimeout?.cancel() }
    }.buffer(Channel.UNLIMITED) // a burst of progress mustn't drop the last answer

    // ---- recognition ---- //

    override fun recognize(languages: CaptionLanguages, audio: ParcelFileDescriptor): Flow<EngineEvent> = callbackFlow {
        val online = isOnline(languages.primary)
        val rec = recognizer(online = online)
        var finished = false
        fun text(bundle: Bundle?): String? =
            bundle?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()
        rec.setRecognitionListener(object : RecognitionListener {
            override fun onReadyForSpeech(params: Bundle?) {
                trySend(EngineEvent.Ready)
            }

            override fun onBeginningOfSpeech() = Unit
            override fun onRmsChanged(rmsdB: Float) = Unit
            override fun onBufferReceived(buffer: ByteArray?) = Unit
            override fun onEndOfSpeech() = Unit
            override fun onEvent(eventType: Int, params: Bundle?) = Unit

            override fun onPartialResults(partialResults: Bundle?) {
                text(partialResults)?.let { trySend(EngineEvent.Partial(it)) }
            }

            override fun onSegmentResults(segmentResults: Bundle) {
                text(segmentResults)?.let { trySend(EngineEvent.Final(it)) }
            }

            override fun onResults(results: Bundle?) {
                // A non-segmented end (the service ignored the segmented session): last line.
                text(results)?.let { trySend(EngineEvent.Final(it)) }
                finished = true
                close()
            }

            override fun onEndOfSegmentedSession() {
                finished = true
                close()
            }

            override fun onLanguageDetection(results: Bundle) {
                val confidence = results.getInt(
                    SpeechRecognizer.LANGUAGE_DETECTION_CONFIDENCE_LEVEL,
                    SpeechRecognizer.LANGUAGE_DETECTION_CONFIDENCE_LEVEL_UNKNOWN,
                )
                val confident = confidence == SpeechRecognizer.LANGUAGE_DETECTION_CONFIDENCE_LEVEL_CONFIDENT ||
                    confidence == SpeechRecognizer.LANGUAGE_DETECTION_CONFIDENCE_LEVEL_HIGHLY_CONFIDENT
                results.getString(SpeechRecognizer.DETECTED_LANGUAGE)?.let { trySend(EngineEvent.Language(it, confident)) }
            }

            override fun onError(error: Int) {
                val kind = when (error) {
                    SpeechRecognizer.ERROR_NO_MATCH, SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> FailureKind.NO_SPEECH
                    SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED, SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE -> FailureKind.LANGUAGE_MISSING
                    SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> FailureKind.PERMISSION
                    else -> FailureKind.OTHER
                }
                val message = when (error) {
                    SpeechRecognizer.ERROR_NETWORK, SpeechRecognizer.ERROR_NETWORK_TIMEOUT -> if (online) {
                        "No connection to Google's speech service (Cantonese captions need the internet)."
                    } else {
                        "Speech recognition error: ${errorName(error)}"
                    }
                    else -> "Speech recognition error: ${errorName(error)}"
                }
                trySend(EngineEvent.Failure(kind, message))
                finished = true
                close()
            }
        })
        val request = intent(languages.primary, languages.switchTo).apply {
            putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE, audio)
            putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_ENCODING, AudioFormat.ENCODING_PCM_16BIT)
            putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_SAMPLING_RATE, CaptionAudioTap.SAMPLE_RATE)
            putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_CHANNEL_COUNT, 1)
            putExtra(RecognizerIntent.EXTRA_SEGMENTED_SESSION, RecognizerIntent.EXTRA_AUDIO_SOURCE)
        }
        rec.startListening(request)
        // Cancelled before the service finished (seek, page closed): abort the session and drop
        // this recognizer (destroy cancels and unbinds). The abort's late callbacks (ERROR_CLIENT, a
        // last partial) then can't reach the next session, which gets a fresh recognizer.
        awaitClose {
            if (!finished) {
                rec.destroy()
                if (recognizer === rec) recognizer = null
            }
        }
    }.buffer(Channel.UNLIMITED) // a burst of partials mustn't drop a final line

    override suspend fun finish() {
        runCatching { recognizer?.stopListening() }.onFailure { Log.w(TAG, "stopListening failed", it) }
    }

    companion object {
        private const val TAG = "LiveCaptions"
        private const val SUPPORT_TIMEOUT_MS = 5_000L
        private const val DOWNLOAD_ANSWER_TIMEOUT_MS = 15_000L
        /** How long a download the service scheduled for later is reported as downloading. */
        private const val SCHEDULED_WAIT_MS = 10 * 60_000L
        private val ENGLISH_TAGS = listOf("en-US", "en-GB")
        const val CANTONESE_TAG = "yue-Hant-HK"
        private val GOOGLE_SPEECH_SERVICE = ComponentName(
            "com.google.android.tts",
            "com.google.android.apps.speech.tts.googletts.service.GoogleTTSRecognitionService",
        )

        /** Languages only the online recognizer has (audio goes to Google). */
        fun isOnline(tag: String) = languageFamily(tag) == "yue"
        private val CHINESE_TAGS = listOf("cmn-Hans-CN", "zh-CN", "cmn-Hant-TW", "zh-TW")

        fun errorName(code: Int): String = when (code) {
            SpeechRecognizer.ERROR_NETWORK_TIMEOUT -> "NETWORK_TIMEOUT"
            SpeechRecognizer.ERROR_NETWORK -> "NETWORK"
            SpeechRecognizer.ERROR_AUDIO -> "AUDIO"
            SpeechRecognizer.ERROR_SERVER -> "SERVER"
            SpeechRecognizer.ERROR_CLIENT -> "CLIENT"
            SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> "SPEECH_TIMEOUT"
            SpeechRecognizer.ERROR_NO_MATCH -> "NO_MATCH"
            SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> "RECOGNIZER_BUSY"
            SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> "INSUFFICIENT_PERMISSIONS"
            SpeechRecognizer.ERROR_TOO_MANY_REQUESTS -> "TOO_MANY_REQUESTS"
            SpeechRecognizer.ERROR_SERVER_DISCONNECTED -> "SERVER_DISCONNECTED"
            SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED -> "LANGUAGE_NOT_SUPPORTED"
            SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE -> "LANGUAGE_UNAVAILABLE"
            SpeechRecognizer.ERROR_CANNOT_CHECK_SUPPORT -> "CANNOT_CHECK_SUPPORT"
            SpeechRecognizer.ERROR_CANNOT_LISTEN_TO_DOWNLOAD_EVENTS -> "CANNOT_LISTEN_TO_DOWNLOAD_EVENTS"
            else -> "error $code"
        }
    }
}
