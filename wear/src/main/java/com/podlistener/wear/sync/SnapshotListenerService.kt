package com.podlistener.wear.sync

import android.util.Log
import com.google.android.gms.wearable.DataEvent
import com.google.android.gms.wearable.DataEventBuffer
import com.google.android.gms.wearable.MessageEvent
import com.google.android.gms.wearable.WearableListenerService
import com.podlistener.sync.SyncPaths
import com.podlistener.wear.WatchApp
import kotlinx.coroutines.runBlocking

/** Applies the phone's snapshot as soon as it changes, whether or not the app is open. */
class SnapshotListenerService : WearableListenerService() {
    /** The phone started playing: at most one device plays, so the watch pauses. */
    override fun onMessageReceived(event: MessageEvent) {
        if (event.path == SyncPaths.PAUSE_WATCH) (application as WatchApp).container.localPlayback.pause()
    }

    override fun onDataChanged(dataEvents: DataEventBuffer) {
        val items = dataEvents.filter { it.type == DataEvent.TYPE_CHANGED }.map { it.dataItem.freeze() }
        if (items.isEmpty()) return
        val container = (application as WatchApp).container
        val source = container.snapshots ?: return
        // Called on a background thread; the service stays alive until this returns.
        runBlocking {
            try {
                // Only the newest of each matters: every snapshot and now-playing is complete.
                items.filter { it.uri.path == SyncPaths.SNAPSHOT }.mapNotNull { source.decode(it) }
                    .maxByOrNull { it.seq }?.let { container.repository.apply(it, keep = container.playingHere()) }
                items.filter { it.uri.path == SyncPaths.NOW_PLAYING }.mapNotNull { source.decodeNowPlaying(it) }
                    .maxByOrNull { it.positionAt }?.let { container.repository.setPhoneNowPlaying(it) }
            } catch (e: Exception) {
                Log.w("WatchSync", "Couldn't apply data from the phone", e)
            }
        }
    }
}
