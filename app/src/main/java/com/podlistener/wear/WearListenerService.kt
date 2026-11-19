package com.podlistener.wear

import android.util.Log
import com.google.android.gms.tasks.Task
import com.google.android.gms.tasks.TaskCompletionSource
import com.google.android.gms.wearable.WearableListenerService
import com.podlistener.PodListenerApp
import com.podlistener.sync.OpsCodec
import com.podlistener.sync.RemoteCodec
import com.podlistener.sync.RemoteResult
import com.podlistener.sync.RemoteStatus
import com.podlistener.sync.SyncPaths
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

/** Receives the watch's remote-control requests and edits, even while the app isn't running. */
class WearListenerService : WearableListenerService() {
    override fun onRequest(nodeId: String, path: String, request: ByteArray): Task<ByteArray>? = when (path) {
        SyncPaths.COMMAND -> command(request)
        SyncPaths.OPS -> ops(request)
        else -> null
    }

    /** The watch's edits (outbox). Always answers; an error reply means "try again later". */
    private fun ops(request: ByteArray): Task<ByteArray>? {
        val container = (application as PodListenerApp).container
        val applier = container.wearOps ?: return null
        val result = TaskCompletionSource<ByteArray>()
        container.appScope.launch {
            try {
                result.trySetResult(OpsCodec.encode(applier.apply(OpsCodec.decodeBatch(request))))
            } catch (e: CancellationException) {
                result.trySetException(e)
                throw e
            } catch (e: Exception) {
                Log.w("WearSync", "Applying the watch's edits failed", e)
                result.trySetException(e)
            }
        }
        return result.task
    }

    private fun command(request: ByteArray): Task<ByteArray>? {
        val container = (application as PodListenerApp).container
        val handler = container.remoteCommands ?: return null
        val result = TaskCompletionSource<ByteArray>()
        // Hand off to the app scope: the handler needs the main thread and may wait a few seconds.
        container.appScope.launch {
            var reply = RemoteResult(RemoteStatus.ERROR, "Cancelled")
            try {
                reply = handler.handle(RemoteCodec.decodeCommand(request))
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w("WearSync", "Remote command failed", e)
                reply = RemoteResult(RemoteStatus.ERROR, e.message)
            } finally {
                // Always answer, so the watch and the Data Layer aren't left waiting.
                result.trySetResult(RemoteCodec.encode(reply))
            }
        }
        return result.task
    }
}
