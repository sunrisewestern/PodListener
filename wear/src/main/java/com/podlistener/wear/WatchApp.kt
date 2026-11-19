package com.podlistener.wear

import android.app.Application
import android.content.Context
import android.util.Log
import androidx.annotation.VisibleForTesting
import com.podlistener.wear.data.WatchDatabase
import com.podlistener.wear.data.WatchRepository
import com.podlistener.sync.OpsBatch
import com.podlistener.sync.OpsResult
import com.podlistener.sync.RemoteCommand
import com.podlistener.wear.playback.LocalPlayback
import com.podlistener.wear.playback.OneDevicePlays
import com.podlistener.wear.sync.OutboxSender
import com.podlistener.sync.RemoteResult
import com.podlistener.sync.RemoteStatus
import com.podlistener.wear.sync.DataLayerPhoneLink
import com.podlistener.wear.sync.DataLayerSnapshots
import com.podlistener.wear.sync.PhoneLink
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/** The watch app's long-lived objects. [snapshots] is null in tests (no Data Layer). */
class WatchContainer(
    val database: WatchDatabase,
    val snapshots: DataLayerSnapshots?,
    phoneLink: ((CoroutineScope) -> PhoneLink)? = null,
    /** Off in emulator tests, which have no Bluetooth headphones. */
    val requireHeadphones: Boolean = true,
) {
    val localPlayback = LocalPlayback()
    val repository = WatchRepository(database)
    val appScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    val phone: PhoneLink = phoneLink?.invoke(appScope) ?: NoPhone
    val outbox = OutboxSender(repository, phone, onEpochMismatch = { refreshFromPhone() }).also { it.start(appScope) }

    init {
        OneDevicePlays(repository, phone, localPlayback).start(appScope)
    }

    /** Catches up with the snapshot the Data Layer already holds (e.g. after installing the watch app). */
    fun refreshFromPhone() {
        (phone as? DataLayerPhoneLink)?.refresh()
        val source = snapshots ?: return
        appScope.launch {
            try {
                source.latest()?.let { repository.apply(it, keep = playingHere()) }
                source.latestNowPlaying()?.let { repository.setPhoneNowPlaying(it) }
            } catch (e: Exception) {
                Log.w("WatchSync", "Couldn't apply the phone's snapshot", e)
            }
        }
    }

    /** Stops the background work (tests: before closing the database). */
    fun close() {
        appScope.cancel()
        database.close()
    }

    /** The episode loaded in the watch's player, kept even if the phone dropped it from its queues. */
    fun playingHere(): Set<Long> = setOfNotNull(localPlayback.state.value?.episodeId)

    companion object {
        fun create(context: Context) = WatchContainer(
            WatchDatabase.create(context),
            DataLayerSnapshots(context),
            phoneLink = { scope -> DataLayerPhoneLink(context, scope).also { it.start() } },
        )
    }
}

/** No phone at all (tests that don't set one). */
object NoPhone : PhoneLink {
    override val connected: StateFlow<Boolean> = MutableStateFlow(false)
    override val reachable: StateFlow<Boolean> = MutableStateFlow(false)
    override suspend fun send(command: RemoteCommand) = RemoteResult(RemoteStatus.ERROR, "Phone not connected")
    override suspend fun sendOps(batch: OpsBatch): OpsResult? = null
}

class WatchApp : Application() {
    @Volatile private var _container: WatchContainer? = null

    /** Created on first use. Instrumented tests replace it before any screen starts. */
    var container: WatchContainer
        // Data Layer callbacks arrive on a background thread while the activity starts on the main one.
        get() = _container ?: synchronized(this) { _container ?: WatchContainer.create(this).also { _container = it } }
        @VisibleForTesting set(value) {
            _container = value
        }
}
