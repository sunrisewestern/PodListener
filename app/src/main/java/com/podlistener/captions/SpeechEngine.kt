package com.podlistener.captions

import android.os.ParcelFileDescriptor
import kotlinx.coroutines.flow.Flow

/**
 * Which languages to recognize: [primary] first, and with [switchTo] the recognizer may switch to
 * one of those mid-stream when it hears it (Android's recognizer on Android 14+ only).
 */
data class CaptionLanguages(val primary: String, val switchTo: List<String> = emptyList()) {
    val all: List<String> get() = listOf(primary) + switchTo
}

sealed interface EngineCheck {
    data class Available(val languages: CaptionLanguages) : EngineCheck
    /** These on-device models can be downloaded (see [SpeechEngine.download]). */
    data class Downloadable(val missing: List<String>) : EngineCheck
    /** A model is on its way: check again in a moment. */
    data object Downloading : EngineCheck
    data class Unavailable(val reason: String) : EngineCheck
}

sealed interface EngineDownload {
    /** [total] is 0 when the size isn't known. */
    data class Progress(val done: Long, val total: Long) : EngineDownload
    /** The download will happen later (e.g. on Wi-Fi): check again for when it's in. */
    data object Scheduled : EngineDownload
}

enum class FailureKind {
    /** Nothing recognizable (music, silence): not a failure. */
    NO_SPEECH,
    /** The language's model isn't there after all: check again and offer the download. */
    LANGUAGE_MISSING,
    /** The speech service wants RECORD_AUDIO (even though the mic is never opened). */
    PERMISSION,
    /** Audio came faster than the engine takes it: feed it slower. */
    OVERFLOW,
    OTHER,
}

sealed interface EngineEvent {
    /** The engine has the audio pipe: the caller may close its own copy of the read end. */
    data object Ready : EngineEvent
    data class Partial(val text: String) : EngineEvent
    data class Final(val text: String) : EngineEvent
    /** The engine heard (and may have switched to) this language. */
    data class Language(val tag: String, val confident: Boolean) : EngineEvent
    data class Failure(val kind: FailureKind, val message: String) : EngineEvent
}

/**
 * An on-device speech recognizer that [LiveCaptions] feeds through a pipe: 16 kHz mono 16-bit PCM.
 * Main thread only.
 */
interface SpeechEngine {
    /**
     * Resolves the caption language setting ([LiveCaptions.LANGUAGE_AUTO] etc.) to this engine's
     * language tags and checks their on-device models. [heard] is the language family heard last
     * ("en", "zh"), which Auto starts in.
     */
    suspend fun check(setting: String, heard: String?): EngineCheck

    /** Downloads the [missing] models a [check] reported. */
    fun download(missing: List<String>): Flow<EngineDownload>

    /**
     * Recognizes audio read from [audio] until the writer closes its end (or the flow is
     * cancelled). Completes after the last line.
     */
    fun recognize(languages: CaptionLanguages, audio: ParcelFileDescriptor): Flow<EngineEvent>

    /** Asks the engine to finish what it heard now, when the stream's end didn't. */
    suspend fun finish()

    /** Lets go of the speech service; the next call connects afresh. */
    fun release()
}

/** "en-US" -> "en"; Mandarin's tags (cmn-..., zh-..., zh_CN) -> "zh". */
fun languageFamily(tag: String): String = when (val language = tag.substringBefore('-').substringBefore('_').lowercase()) {
    "cmn", "zh" -> "zh"
    else -> language
}
