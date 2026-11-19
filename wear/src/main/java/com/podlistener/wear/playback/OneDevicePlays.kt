package com.podlistener.wear.playback

import android.util.Log
import com.podlistener.sync.PhoneNowPlaying
import com.podlistener.sync.RemoteCommand
import com.podlistener.sync.RemoteCommandType
import com.podlistener.sync.RemoteStatus
import com.podlistener.wear.data.WatchRepository
import com.podlistener.wear.sync.PhoneLink
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch

/**
 * At most one device plays. Starting on one pauses the other (the phone sends "pause the watch";
 * the watch pauses the phone when it starts), but both can end up playing while they were apart.
 * When they meet again, the one that has been playing longer pauses.
 */
class OneDevicePlays(
    private val repository: WatchRepository,
    private val phone: PhoneLink,
    private val local: LocalPlayback,
    private val now: () -> Long = System::currentTimeMillis,
) {
    /** The pair of playback starts already settled, so each clash is handled once. */
    private var settled: Pair<Long, Long>? = null

    fun start(scope: CoroutineScope) {
        scope.launch {
            combine(phone.connected, repository.observePhoneNowPlaying(), local.state, repository.observeMeta()) { connected, p, l, meta ->
                val phoneNow = p?.first
                val offset = meta?.phoneClockOffset ?: 0
                val watchBusy = l != null && (l.isPlaying || l.playWhenReady)
                if (!connected || !watchBusy || phoneNow == null || !phoneNow.isPlaying) return@combine null
                if (phoneNow.libraryEpoch != meta?.libraryEpoch) return@combine null
                if (now() + offset - phoneNow.positionAt >= PhoneNowPlaying.STALE_MS) return@combine null
                Triple(phoneNow.playbackStartedAt, l.playbackStartedAt + offset, phoneNow.libraryEpoch)
            }.collect { clash ->
                if (clash == null) return@collect
                val (phoneStart, watchStart, epoch) = clash
                if (settled == phoneStart to watchStart) return@collect
                if (phoneStart < watchStart) {
                    Log.i(TAG, "Both playing: pausing the phone (started earlier)")
                    // Settled only once the phone confirms; otherwise the next update tries again.
                    if (phone.send(RemoteCommand(RemoteCommandType.PAUSE, epoch)).status == RemoteStatus.OK) {
                        settled = phoneStart to watchStart
                    }
                } else {
                    Log.i(TAG, "Both playing: pausing the watch (started earlier)")
                    settled = phoneStart to watchStart
                    local.pause()
                }
            }
        }
    }

    private companion object {
        const val TAG = "WatchPlayback"
    }
}
