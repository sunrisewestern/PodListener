package com.podlistener.captions

import android.content.Context
import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.DefaultAudioSink
import androidx.media3.exoplayer.audio.TeeAudioProcessor

/**
 * The default renderers, with [tap] spliced into the audio chain. Custom processors run before
 * Media3's own speed processor, so the tap hears the episode at 1x whatever the playback speed.
 */
@OptIn(UnstableApi::class)
class CaptionRenderersFactory(context: Context, private val tap: CaptionAudioTap) : DefaultRenderersFactory(context) {
    override fun buildAudioSink(
        context: Context,
        enableFloatOutput: Boolean,
        enableAudioTrackPlaybackParams: Boolean,
    ): AudioSink = DefaultAudioSink.Builder(context)
        // Float output bypasses the processor chain (and so the tap); speech never needs it.
        .setEnableFloatOutput(false)
        .setAudioProcessors(arrayOf(TeeAudioProcessor(tap)))
        .build()
}
