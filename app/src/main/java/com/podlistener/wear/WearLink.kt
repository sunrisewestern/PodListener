package com.podlistener.wear

import android.content.Context
import com.google.android.gms.wearable.Asset
import com.google.android.gms.wearable.CapabilityClient
import com.google.android.gms.wearable.PutDataMapRequest
import com.google.android.gms.wearable.Wearable
import com.podlistener.sync.SyncPaths
import kotlinx.coroutines.tasks.await

/** What the phone puts on the Wearable Data Layer. Tests pass their own (or none). */
interface WearLink {
    suspend fun putSnapshot(bytes: ByteArray)
    suspend fun putNowPlaying(bytes: ByteArray)

    /** Tells the watch to pause its own playback (the phone just started playing). */
    suspend fun pauseWatch()
}

/** The real Data Layer: it delivers to the watch whenever one is connected and keeps the last value. */
class DataLayerWearLink(context: Context) : WearLink {
    private val client = Wearable.getDataClient(context.applicationContext)
    private val capabilities = Wearable.getCapabilityClient(context.applicationContext)
    private val messages = Wearable.getMessageClient(context.applicationContext)

    override suspend fun pauseWatch() {
        val nodes = capabilities.getCapability(SyncPaths.CAPABILITY_WATCH, CapabilityClient.FILTER_REACHABLE).await().nodes
        nodes.forEach { node -> runCatching { messages.sendMessage(node.id, SyncPaths.PAUSE_WATCH, ByteArray(0)).await() } }
    }

    override suspend fun putSnapshot(bytes: ByteArray) {
        val request = PutDataMapRequest.create(SyncPaths.SNAPSHOT).apply {
            dataMap.putAsset(SyncPaths.SNAPSHOT_ASSET, Asset.createFromBytes(bytes))
        }.asPutDataRequest().setUrgent()
        client.putDataItem(request).await()
    }

    override suspend fun putNowPlaying(bytes: ByteArray) {
        val request = PutDataMapRequest.create(SyncPaths.NOW_PLAYING).apply {
            dataMap.putByteArray(SyncPaths.NOW_PLAYING_KEY, bytes)
        }.asPutDataRequest().setUrgent()
        client.putDataItem(request).await()
    }
}
