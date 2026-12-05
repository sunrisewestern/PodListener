package com.podlistener.wear

import com.podlistener.metronome.Metronome
import com.podlistener.wear.metronome.WatchMetronomeService
import android.app.Application
import android.content.Context
import android.util.Log
import androidx.annotation.VisibleForTesting
import com.podlistener.wear.data.WatchDatabase
import com.podlistener.wear.data.WatchRepository
import com.podlistener.sync.OpsBatch
import com.podlistener.sync.OpsResult
import com.podlistener.sync.RemoteCommand
import androidx.work.WorkManager
import com.podlistener.wear.download.DownloadReconciler
import com.podlistener.wear.download.WatchDownloads
import com.podlistener.wear.download.WatchSettings
import com.podlistener.wear.playback.LocalPlayback
import okhttp3.OkHttpClient
import java.io.File
import java.util.concurrent.TimeUnit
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
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.launch

/** The watch app's long-lived objects. [snapshots] is null in tests (no Data Layer). */
class WatchContainer(
    context: Context,
    val database: WatchDatabase,
    val snapshots: DataLayerSnapshots?,
    phoneLink: ((CoroutineScope) -> PhoneLink)? = null,
    /** Allows playback over the watch speaker when no Bluetooth headphones are connected. */
    val requireHeadphones: Boolean = false,
    val settings: WatchSettings = WatchSettings(context),
    downloadDir: File = File(context.filesDir, "episodes"),
    /** Ask for Wi-Fi before a manual download (off in tests, which serve files locally). */
    val preferWifiForDownloads: Boolean = true,
    val httpClient: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .build(),
    /** Off in UI tests, where a permission dialog would cover the app. */
    val askForNotificationPermission: Boolean = true,
    /** The running metronome; it works without the phone. Its settings file is injectable for tests. */
    val metronome: Metronome = Metronome(context.applicationContext),
) {
    val localPlayback = LocalPlayback()

    init {
        metronome.onStarted = { WatchMetronomeService.start(context.applicationContext) }
    }
    val repository = WatchRepository(database)
    val appScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    val phone: PhoneLink = phoneLink?.invoke(appScope) ?: NoPhone
    val outbox = OutboxSender(repository, phone, onEpochMismatch = { refreshFromPhone() }).also { it.start(appScope) }

    val downloads = WatchDownloads(database, downloadDir, settings, { WorkManager.getInstance(context.applicationContext) })

    init {
        OneDevicePlays(repository, phone, localPlayback).start(appScope)
        DownloadReconciler(repository, downloads, settings, localPlayback.state).start(appScope)
        appScope.launch {
            phone.connected.collect { connected ->
                if (connected) pullFromPhone()
            }
        }
    }

    /** Catches up with the snapshot the Data Layer already holds (e.g. after installing the watch app). */
    fun refreshFromPhone() {
        (phone as? DataLayerPhoneLink)?.refresh()
        pullFromPhone()
    }

    private fun pullFromPhone() {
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
        // Wait for the background work to stop, so nothing queries the database once it's closed.
        runBlocking { appScope.coroutineContext[Job]?.cancelAndJoin() }
        database.close()
    }

    /** The episode loaded in the watch's player, kept even if the phone dropped it from its queues. */
    fun playingHere(): Set<Long> = setOfNotNull(localPlayback.state.value?.episodeId)

    companion object {
        fun create(context: Context) = WatchContainer(
            context,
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
