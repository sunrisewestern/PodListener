package com.podlistener.captions

import android.content.Context
import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.DefaultAudioSink
import androidx.media3.exoplayer.audio.TeeAudioProcessor
import com.podlistener.playback.VolumeNormalizer
import com.podlistener.playback.VolumeNormalizerProcessor

/**
 * The default renderers, with [normalizer] and then [tap] spliced into the audio chain. Custom
 * processors run before Media3's own speed processor, so the tap hears the episode at 1x whatever
 * the playback speed (and at the normalized volume, which helps recognition of quiet shows).
 */
@OptIn(UnstableApi::class)
class CaptionRenderersFactory(
    context: Context,
    private val tap: CaptionAudioTap,
    private val normalizer: VolumeNormalizer,
) : DefaultRenderersFactory(context) {
    override fun buildAudioSink(
        context: Context,
        enableFloatOutput: Boolean,
        enableAudioTrackPlaybackParams: Boolean,
    ): AudioSink = DefaultAudioSink.Builder(context)
        // Float output bypasses the processor chain (and so the tap); speech never needs it.
        .setEnableFloatOutput(false)
        .setAudioProcessors(arrayOf(VolumeNormalizerProcessor(normalizer), TeeAudioProcessor(tap)))
        .build()
}
