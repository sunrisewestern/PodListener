package com.podlistener.wear.sync

import android.content.Context
import android.net.Uri
import android.util.Log
import com.google.android.gms.wearable.DataClient
import com.google.android.gms.wearable.DataItem
import com.google.android.gms.wearable.DataMapItem
import com.google.android.gms.wearable.PutDataRequest
import com.google.android.gms.wearable.Wearable
import com.podlistener.sync.PhoneNowPlaying
import com.podlistener.sync.RemoteCodec
import com.podlistener.sync.SnapshotCodec
import com.podlistener.sync.SyncPaths
import com.podlistener.sync.WearSnapshot
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.tasks.await

/** Reads the phone's snapshot DataItem from the Wearable Data Layer. */
class DataLayerSnapshots(context: Context) {
    private val client: DataClient = Wearable.getDataClient(context.applicationContext)

    /** The newest snapshot the Data Layer holds (it keeps the last one even while the phone is away). */
    suspend fun latest(): WearSnapshot? = try {
        // No host: matches the item from whichever node (phone) published it.
        val uri = Uri.Builder().scheme(PutDataRequest.WEAR_URI_SCHEME).path(SyncPaths.SNAPSHOT).build()
        val buffer = client.getDataItems(uri).await()
        try {
            buffer.map { it.freeze() }.mapNotNull { decode(it) }.maxByOrNull { it.seq }
        } finally {
            buffer.release()
        }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Log.d(TAG, "No snapshot from the phone: ${e.message}")
        null
    }

    /** The phone's last published now-playing, if any. */
    suspend fun latestNowPlaying(): PhoneNowPlaying? = try {
        val uri = Uri.Builder().scheme(PutDataRequest.WEAR_URI_SCHEME).path(SyncPaths.NOW_PLAYING).build()
        val buffer = client.getDataItems(uri).await()
        try {
            buffer.map { it.freeze() }.mapNotNull { decodeNowPlaying(it) }.maxByOrNull { it.positionAt }
        } finally {
            buffer.release()
        }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Log.d(TAG, "No now-playing from the phone: ${e.message}")
        null
    }

    fun decodeNowPlaying(item: DataItem): PhoneNowPlaying? {
        if (item.uri.path != SyncPaths.NOW_PLAYING) return null
        val bytes = DataMapItem.fromDataItem(item).dataMap.getByteArray(SyncPaths.NOW_PLAYING_KEY) ?: return null
        return RemoteCodec.decodeNowPlaying(bytes)
    }

    suspend fun decode(item: DataItem): WearSnapshot? {
        if (item.uri.path != SyncPaths.SNAPSHOT) return null
        val asset = DataMapItem.fromDataItem(item).dataMap.getAsset(SyncPaths.SNAPSHOT_ASSET) ?: return null
        val response = client.getFdForAsset(asset).await()
        val bytes = try {
            response.inputStream.use { it.readBytes() }
        } finally {
            response.release()
        }
        return SnapshotCodec.decode(bytes)
    }

    companion object {
        private const val TAG = "WatchSync"
    }
}
