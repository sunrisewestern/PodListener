package com.podlistener.wear.sync

import android.util.Log
import com.google.android.gms.wearable.DataEvent
import com.google.android.gms.wearable.DataEventBuffer
import com.google.android.gms.wearable.WearableListenerService
import com.podlistener.sync.SyncPaths
import com.podlistener.wear.WatchApp
import kotlinx.coroutines.runBlocking

/** Applies the phone's snapshot as soon as it changes, whether or not the app is open. */
class SnapshotListenerService : WearableListenerService() {
    override fun onDataChanged(dataEvents: DataEventBuffer) {
        val items = dataEvents
            .filter { it.type == DataEvent.TYPE_CHANGED && it.dataItem.uri.path == SyncPaths.SNAPSHOT }
            .map { it.dataItem.freeze() }
        if (items.isEmpty()) return
        val container = (application as WatchApp).container
        // Called on a background thread; the service stays alive until this returns.
        // Only the newest matters: each snapshot is complete.
        runBlocking {
            try {
                val source = container.snapshots ?: return@runBlocking
                items.mapNotNull { source.decode(it) }.maxByOrNull { it.seq }?.let { container.repository.apply(it) }
            } catch (e: Exception) {
                Log.w("WatchSync", "Couldn't apply the phone's snapshot", e)
            }
        }
    }
}
