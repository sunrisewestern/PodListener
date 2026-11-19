package com.podlistener.wear.sync

import android.util.Log
import com.podlistener.sync.OpsBatch
import com.podlistener.sync.OpsStatus
import com.podlistener.wear.data.WatchRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Sends the watch's edits to the phone whenever there are some and the phone is reachable, and
 * deletes the ones it confirms. Waits [settleMs] first so a burst of edits (position saves) goes
 * as one batch; after a failure, tries again every [retryMs] while there are edits left and the
 * phone is reachable. A send in progress is never cancelled by new edits: they go in the next batch.
 */
class OutboxSender(
    private val repository: WatchRepository,
    private val phone: PhoneLink,
    private val onEpochMismatch: () -> Unit,
    private val now: () -> Long = System::currentTimeMillis,
    private val settleMs: Long = 3_000,
    private val retryMs: Long = 60_000,
) {
    private val kicks = Channel<Unit>(Channel.CONFLATED)
    private val mutex = Mutex()

    fun start(scope: CoroutineScope) {
        scope.launch {
            combine(repository.observeOutboxCount(), phone.reachable) { count, reachable -> count > 0 && reachable }
                .distinctUntilChanged()
                .collect { if (it) kicks.trySend(Unit) }
        }
        scope.launch {
            for (kick in kicks) {
                delay(settleMs)
                while (phone.reachable.value && !flush()) delay(retryMs)
            }
        }
    }

    /** Sends what's pending; true when nothing is left (all confirmed, or dropped for a new library). */
    suspend fun flush(): Boolean = mutex.withLock {
        val ops = repository.pendingOps()
        if (ops.isEmpty()) return@withLock true
        try {
            val sentAt = now()
            val result = phone.sendOps(OpsBatch(ops)) ?: return@withLock false
            val receivedAt = now()
            when (result.status) {
                OpsStatus.OK -> {
                    repository.ackOps(result.done)
                    // Only a quick round trip says reliably how far apart the clocks are.
                    if (result.phoneNow > 0 && receivedAt - sentAt < MAX_RTT_MS) {
                        repository.setClockOffset(result.phoneNow - (sentAt + receivedAt) / 2)
                    }
                }
                OpsStatus.EPOCH_MISMATCH -> {
                    repository.dropOutbox()
                    onEpochMismatch()
                }
            }
            repository.pendingOps().isEmpty()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w("WatchSync", "Couldn't send the watch's edits", e)
            false
        }
    }

    private companion object {
        const val MAX_RTT_MS = 2_000L
    }
}
