package com.podlistener.wear.download

import android.util.Log
import com.podlistener.wear.data.DownloadStatus
import com.podlistener.wear.data.WatchRepository
import com.podlistener.wear.playback.LocalState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

/**
 * Keeps the watch's downloads in step with its queues:
 * - deletes the download of every episode that is in no queue any more (finished episodes leave
 *   their queue, so "played" means "deleted"), except the one loaded in the player;
 * - with auto-download on, asks for the top N episodes of the active queue (the downloads
 *   themselves wait for charging + Wi-Fi).
 */
@OptIn(FlowPreview::class, kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class DownloadReconciler(
    private val repository: WatchRepository,
    private val downloads: WatchDownloads,
    private val settings: WatchSettings,
    private val local: StateFlow<LocalState?>,
) {
    fun start(scope: CoroutineScope) {
        scope.launch {
            val playingUrl = local.map { it?.mediaUrl }.distinctUntilChanged()
            // With the phone's "delete download after played", a played episode kept in its queue goes too.
            val wanted = repository.observeMeta().map { it?.deleteDownloadAfterPlayed ?: true }.distinctUntilChanged()
                .flatMapLatest { dropPlayed -> downloads.observeWantedUrls(dropPlayed) }
            val synced = repository.observeMeta().map { it != null }.distinctUntilChanged()
            combine(wanted, downloads.observeAll(), playingUrl, synced) { queued, all, playing, isSynced ->
                Triple(queued.toSet(), all, playing).takeIf { isSynced } // nothing known yet: delete nothing
            }.debounce(1_000).collect { inputs ->
                val (queued, all, playing) = inputs ?: return@collect
                all.filter { it.mediaUrl !in queued && it.mediaUrl != playing }.forEach {
                    Log.i(TAG, "Deleting a download no longer in any queue")
                    downloads.delete(it.mediaUrl)
                }
            }
        }
        scope.launch {
            val playingUrl = local.map { it?.mediaUrl }.distinctUntilChanged()
            combine(repository.observeActiveQueue(), settings.values, downloads.observeAll(), playingUrl) { episodes, s, all, playing ->
                if (!s.autoDownload) {
                    val cancel = all.filter {
                        it.auto && it.status != DownloadStatus.DONE.name && it.mediaUrl != playing
                    }.map { it.mediaUrl }
                    return@combine cancel to emptyList()
                }
                val have = all.associateBy { it.mediaUrl }
                val wanted = episodes.map { it.episode }.filter { it.state != "PLAYED" }.take(s.autoDownloadCount)
                    .filter { e -> have[e.mediaUrl] == null }
                    .map { it.mediaUrl }
                emptyList<String>() to wanted
            }.debounce(2_000).collect { (cancel, wanted) ->
                cancel.forEach { downloads.delete(it) }
                wanted.forEach { downloads.request(it, auto = true) }
            }
        }
    }

    private companion object {
        const val TAG = "WatchDownload"
    }
}
