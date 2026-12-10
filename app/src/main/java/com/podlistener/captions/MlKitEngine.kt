package com.podlistener.captions

import android.os.ParcelFileDescriptor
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
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.withTimeoutOrNull
import java.io.IOException
import java.util.Locale

/**
 * ML Kit GenAI speech recognition: [SpeechRecognizerOptions.Mode.MODE_BASIC] (the phone's
 * traditional on-device model, streams words) or [SpeechRecognizerOptions.Mode.MODE_ADVANCED]
 * (Gemini Nano: more accurate, but its service currently runs it without streaming for
 * app-supplied audio, so text comes once per segment). One language per session and no switching:
 * Auto follows the phone's language (Chinese if the phone is in Chinese, English otherwise).
 */
class MlKitEngine(private val mode: Int) : SpeechEngine {
    /** One client per language tag, so checking one language never closes another's download. */
    private val clients = mutableMapOf<String, SpeechRecognizer>()
    /** The client of the session running (or last run), for [finish]. */
    private var active: SpeechRecognizer? = null

    private val name get() = if (mode == SpeechRecognizerOptions.Mode.MODE_ADVANCED) "ML Kit advanced (Gemini Nano)" else "ML Kit basic"

    private fun client(tag: String): SpeechRecognizer = clients.getOrPut(tag) {
        SpeechRecognition.getClient(
            speechRecognizerOptions {
                locale = Locale.forLanguageTag(tag)
                preferredMode = mode
            },
        )
    }

    override fun release() {
        clients.values.forEach { runCatching { it.close() } }
        clients.clear()
        active = null
    }

    override suspend fun check(setting: String, heard: String?): EngineCheck {
        if (setting == LiveCaptions.LANGUAGE_CANTONESE) {
            return EngineCheck.Unavailable("$name doesn't support Cantonese. The Android speech recognizer engine does (online, Android 13+).")
        }
        val chinese = setting == LiveCaptions.LANGUAGE_CHINESE ||
            (setting == LiveCaptions.LANGUAGE_AUTO && Locale.getDefault().language == "zh")
        val candidates = if (chinese) CHINESE_TAGS else englishCandidates()
        val statuses = candidates.associateWith { status(it) }
        Log.d(TAG, "$name model status: $statuses")
        // An installed model of any candidate beats downloading the preferred one.
        statuses.entries.firstOrNull { it.value == FeatureStatus.AVAILABLE }?.let {
            return EngineCheck.Available(CaptionLanguages(it.key))
        }
        if (FeatureStatus.DOWNLOADING in statuses.values) return EngineCheck.Downloading
        statuses.entries.firstOrNull { it.value == FeatureStatus.DOWNLOADABLE }?.let {
            return EngineCheck.Downloadable(listOf(it.key))
        }
        return EngineCheck.Unavailable("$name doesn't support ${if (chinese) "Chinese" else "English"} on this phone.")
    }

    /** A service that hangs never answers: give up (and reconnect next time) after a while. */
    private suspend fun status(tag: String): Int =
        withTimeoutOrNull(CHECK_TIMEOUT_MS) { client(tag).checkStatus() } ?: run {
            release()
            throw IOException("$name didn't answer")
        }

    private fun englishCandidates(): List<String> {
        val phone = Locale.getDefault()
        // Language and region only: Android 14's regional preferences add "-u-..." extensions.
        val plain = Locale.Builder().setLanguage(phone.language).setRegion(phone.country).build().toLanguageTag()
        return ((if (phone.language == "en") listOf(plain) else emptyList()) + "en-US").distinct()
    }

    override fun download(missing: List<String>): Flow<EngineDownload> = flow {
        val tag = missing.firstOrNull() ?: return@flow
        var total = 0L
        client(tag).download().collect { s ->
            when (s) {
                is DownloadStatus.DownloadStarted -> {
                    total = s.bytesToDownload
                    emit(EngineDownload.Progress(0, total))
                }
                is DownloadStatus.DownloadProgress -> emit(EngineDownload.Progress(s.totalBytesDownloaded, total))
                is DownloadStatus.DownloadFailed -> throw IOException("Download failed: ${s.e.message}")
                else -> Unit // DownloadCompleted
            }
        }
    }

    override fun recognize(languages: CaptionLanguages, audio: ParcelFileDescriptor): Flow<EngineEvent> = flow {
        val rec = client(languages.primary)
        active = rec
        val source = AudioSource.fromPfd(audio)
        try {
            rec.startRecognition(speechRecognizerRequest { audioSource = source }).collect { r ->
                when (r) {
                    is SpeechRecognizerResponse.PartialTextResponse -> emit(EngineEvent.Partial(r.text))
                    is SpeechRecognizerResponse.FinalTextResponse -> emit(EngineEvent.Final(r.text))
                    is SpeechRecognizerResponse.ErrorResponse -> {
                        val message = r.e.message ?: "Speech recognition error ${r.e.errorCode}"
                        val kind = when {
                            r.e.errorCode == GenAiException.ErrorCode.AUDIO_BUFFER_OVERFLOW -> FailureKind.OVERFLOW
                            // Music or silence: the session ends without text, which is fine.
                            "NO_SPEECH" in message -> FailureKind.NO_SPEECH
                            "INSUFFICIENT_PERMISSION" in message -> FailureKind.PERMISSION
                            else -> FailureKind.OTHER
                        }
                        emit(EngineEvent.Failure(kind, message))
                    }
                    else -> Unit // CompletedResponse, AudioLevelResponse
                }
            }
        } finally {
            runCatching { source.close() }
        }
    }

    override suspend fun finish() {
        val rec = active ?: return
        try {
            // It can suspend too when the recognizer is stuck: don't wait on it forever, and don't
            // reuse a client that didn't stop.
            if (withTimeoutOrNull(STOP_TIMEOUT_MS) { rec.stopRecognition() } == null) release()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "stopRecognition failed", e)
            release()
        }
    }

    companion object {
        private const val TAG = "LiveCaptions"
        private const val STOP_TIMEOUT_MS = 4_000L
        private const val CHECK_TIMEOUT_MS = 10_000L
        private val CHINESE_TAGS = listOf("cmn-Hans-CN", "zh-CN")
    }
}
