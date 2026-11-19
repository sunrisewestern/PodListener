package com.podlistener.wear.sync

import android.content.Context
import android.util.Log
import com.google.android.gms.wearable.CapabilityClient
import com.google.android.gms.wearable.CapabilityInfo
import com.google.android.gms.wearable.Wearable
import com.podlistener.sync.OpsBatch
import com.podlistener.sync.OpsCodec
import com.podlistener.sync.OpsResult
import com.podlistener.sync.RemoteCodec
import com.podlistener.sync.RemoteCommand
import com.podlistener.sync.RemoteResult
import com.podlistener.sync.RemoteStatus
import com.podlistener.sync.SyncPaths
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withTimeoutOrNull

/** The watch's line to the phone app: whether it's reachable, and remote-control requests. */
interface PhoneLink {
    /** True while a phone with PodListener is nearby (Bluetooth), which is when remote mode is on. */
    val connected: StateFlow<Boolean>

    /** True while the phone can be reached at all (nearby, or over Wi-Fi/LTE through the cloud). */
    val reachable: StateFlow<Boolean>

    suspend fun send(command: RemoteCommand): RemoteResult

    /** Sends the watch's edits; null if the phone couldn't be reached or failed (try again later). */
    suspend fun sendOps(batch: OpsBatch): OpsResult?
}

/** [PhoneLink] over the Wearable Data Layer (CapabilityClient + MessageClient requests). */
class DataLayerPhoneLink(context: Context, private val scope: CoroutineScope) : PhoneLink {
    private val capabilities = Wearable.getCapabilityClient(context.applicationContext)
    private val messages = Wearable.getMessageClient(context.applicationContext)
    private val _connected = MutableStateFlow(false)
    override val connected: StateFlow<Boolean> = _connected.asStateFlow()
    private val _reachable = MutableStateFlow(false)
    override val reachable: StateFlow<Boolean> = _reachable.asStateFlow()
    @Volatile private var nodeId: String? = null
    @Volatile private var anyNodeId: String? = null

    private val listener = CapabilityClient.OnCapabilityChangedListener { update(it) }

    fun start() {
        capabilities.addListener(listener, SyncPaths.CAPABILITY_PHONE)
        refresh()
    }

    /** Re-reads reachability (also on app start: the listener only reports changes). */
    fun refresh() {
        scope.launch {
            try {
                update(capabilities.getCapability(SyncPaths.CAPABILITY_PHONE, CapabilityClient.FILTER_REACHABLE).await())
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.d(TAG, "Couldn't look for the phone: ${e.message}")
                update(null)
            }
        }
    }

    @Synchronized
    private fun update(info: CapabilityInfo?) {
        val node = info?.nodes?.firstOrNull { it.isNearby }
        nodeId = node?.id
        anyNodeId = node?.id ?: info?.nodes?.firstOrNull()?.id
        _connected.value = node != null
        _reachable.value = anyNodeId != null
    }

    override suspend fun send(command: RemoteCommand): RemoteResult {
        val node = nodeId ?: return RemoteResult(RemoteStatus.ERROR, "Phone not connected")
        return try {
            val reply = withTimeoutOrNull(REQUEST_TIMEOUT_MS) {
                messages.sendRequest(node, SyncPaths.COMMAND, RemoteCodec.encode(command)).await()
            } ?: return RemoteResult(RemoteStatus.ERROR, "The phone didn't answer").also { refresh() }
            RemoteCodec.decodeResult(reply)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.d(TAG, "Remote command failed: ${e.message}")
            refresh()
            RemoteResult(RemoteStatus.ERROR, "Couldn't reach the phone")
        }
    }

    override suspend fun sendOps(batch: OpsBatch): OpsResult? {
        val node = anyNodeId ?: return null
        return try {
            val reply = withTimeoutOrNull(REQUEST_TIMEOUT_MS * 2) {
                messages.sendRequest(node, SyncPaths.OPS, OpsCodec.encode(batch)).await()
            }
            if (reply == null) refresh()
            reply?.let { OpsCodec.decodeResult(it) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.d(TAG, "Sending the watch's edits failed: ${e.message}")
            refresh()
            null
        }
    }

    private companion object {
        const val TAG = "WatchSync"
        const val REQUEST_TIMEOUT_MS = 10_000L
    }
}
