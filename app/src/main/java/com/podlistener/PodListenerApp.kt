package com.podlistener

import android.app.Application
import androidx.annotation.VisibleForTesting
import com.podlistener.captions.LiveCaptions
import com.podlistener.metronome.Metronome
import com.podlistener.metronome.MetronomeService
import com.podlistener.notifications.Notifications
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

class PodListenerApp : Application() {
    @Volatile private var _container: AppContainer? = null
    private val _containerFlow = MutableStateFlow<AppContainer?>(null)
    val containerFlow: StateFlow<AppContainer?> = _containerFlow.asStateFlow()

    /**
     * One per process, not per container: the player's audio chain holds its tap for the life of
     * the playback service, which outlives container swaps (tests, restore).
     */
    val liveCaptions: LiveCaptions by lazy {
        LiveCaptions(
            context = this,
            playerPositionMs = { _containerFlow.value?.playback?.state?.value?.positionMs },
            captionEngine = { _containerFlow.value?.settings?.current?.captionEngine ?: LiveCaptions.ENGINE_ANDROID },
            captionLanguage = { _containerFlow.value?.settings?.current?.captionLanguage ?: LiveCaptions.LANGUAGE_AUTO },
        )
    }

    /** One per process, like [liveCaptions]: it owns an audio track that outlives container swaps. */
    val metronome: Metronome by lazy {
        Metronome(this).also { it.onStarted = { MetronomeService.start(this) } }
    }

    override fun onCreate() {
        super.onCreate()
        Notifications.createChannels(this)
        runCatching { com.podlistener.data.backup.AutoBackupScheduler.sync(this, replace = false) }
    }

    /** Created on first use. Instrumented tests replace it before any screen or service starts. */
    var container: AppContainer
        // Watch requests arrive on a binder thread while the activity starts on the main one.
        get() = _container ?: synchronized(this) {
            _container ?: AppContainer.create(this).also {
                _container = it
                _containerFlow.value = it
            }
        }
        @VisibleForTesting set(value) {
            _container = value
            _containerFlow.value = value
        }
}
