package com.podlistener

import android.content.Context
import android.os.Environment
import android.util.Log
import android.util.Xml
import com.podlistener.data.FeedRepository
import com.podlistener.data.QueueRepository
import com.podlistener.data.TagRepository
import com.podlistener.data.backup.BackupImporter
import com.podlistener.data.opml.Opml
import com.podlistener.data.opml.OpmlRepository
import com.podlistener.settings.AppSettings
import com.podlistener.settings.remapQueues
import com.podlistener.data.db.AppDatabase
import com.podlistener.data.feed.FeedFetcher
import com.podlistener.data.feed.FeedParser
import com.podlistener.data.feed.OkHttpFeedFetcher
import com.podlistener.download.DownloadRepository
import com.podlistener.download.EpisodeFiles
import com.podlistener.metronome.Metronome
import com.podlistener.playback.PlaybackController
import com.podlistener.playback.PlaybackPrefs
import com.podlistener.wear.DataLayerWearLink
import com.podlistener.wear.NowPlayingPublisher
import com.podlistener.wear.RemoteCommandHandler
import com.podlistener.wear.WearOpApplier
import com.podlistener.wear.WearLink
import com.podlistener.wear.WearSyncPublisher
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import com.podlistener.data.db.DownloadState
import androidx.work.WorkManager
import okhttp3.OkHttpClient
import java.io.File
import java.util.concurrent.TimeUnit

/** Manual dependency injection: one place that builds the app's long-lived objects. */
class AppContainer(
    context: Context,
    val database: AppDatabase,
    val feedFetcher: FeedFetcher,
    val playbackPrefs: PlaybackPrefs,
    val settings: AppSettings = AppSettings(context.applicationContext) {
        com.podlistener.widget.PodListenerWidget.updateAll(context.applicationContext)
    },
    val widgetPrefs: com.podlistener.widget.WidgetPrefs = com.podlistener.widget.WidgetPrefs(context.applicationContext),
    val httpClient: OkHttpClient = defaultHttpClient(),
    val episodeFiles: EpisodeFiles = EpisodeFiles(
        roots = { downloadRoots(context) },
        currentIndex = { settings.current.downloadLocation },
    ),
    /** Off in UI tests, where a system permission dialog would cover the app. */
    val askForNotificationPermission: Boolean = true,
    /** The watch connection; null (tests) = no watch sync. */
    val wearLink: WearLink? = null,
    /** Where to look for app updates (a test server in tests). */
    latestReleaseUrl: String = com.podlistener.update.AppUpdater.LATEST_RELEASE_URL,
    /** Look for a new version when the app opens (once a day); off in tests. */
    val checkForUpdatesOnStart: Boolean = false,
    /** The running metronome: one per process (it owns an audio track), shared by every container. */
    val metronome: Metronome = (context.applicationContext as? PodListenerApp)?.metronome
        ?: Metronome(context.applicationContext),
) {
    /** Outlives screens and the playback service, for work that must finish (saving progress). */
    val appScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    /**
     * Set by the playback service while it runs: its live player state, read on the main thread.
     * The widget prefers it over [playback], whose state freezes while no screen is connected.
     */
    @Volatile
    var widgetPlaybackSnapshot: (() -> com.podlistener.playback.NowPlaying?)? = null

    /** Set by the playback service while it runs: handles a widget button directly; false = not handled. */
    @Volatile
    var widgetActionHandler: ((String) -> Boolean)? = null

    val feedRepository = FeedRepository(
        database,
        feedFetcher,
        episodeFiles,
        // Podcasts with auto-download on get their new episodes downloaded right after a refresh.
        onNewEpisodes = { feed, episodeIds ->
            if (feed.autoDownload) episodeIds.forEach { this.downloadRepository.enqueue(it) }
        },
        newFeedDefaults = { settings.current.podcastDefaults },
    )
    val downloadRepository = DownloadRepository(
        database,
        episodeFiles,
        allowMobileData = { settings.current.downloadOnMobileData },
    ) { WorkManager.getInstance(context.applicationContext) }
    val tagRepository = TagRepository(database)
    val opmlRepository = OpmlRepository(
        database,
        feedRepository,
        tagRepository,
        Opml { Xml.newPullParser() },
        appScope,
    )
    val queueRepository: QueueRepository = QueueRepository(
        db = database,
        currentEpisodeId = { this.playback.state.value?.takeIf { it.isPlaying }?.episodeId },
        lastPlayedEpisodeIds = { queueId ->
            listOfNotNull(playbackPrefs.lastEpisodeIdForQueue(queueId), playbackPrefs.lastEpisodeId).distinct()
        },
        onEpisodeQueued = { episodeId ->
            if (settings.current.autoDownloadOnAddToQueue) {
                downloadRepository.enqueue(episodeId)
            }
        },
    )
    /** Updates from the app's GitHub releases (Settings → About). */
    val appUpdater = com.podlistener.update.AppUpdater(context, httpClient, appScope, latestReleaseUrl)
    val backupImporter = BackupImporter(
        database,
        feedRepository,
        tagRepository,
        queueRepository,
        context.cacheDir,
        appScope,
        clearLibrary = { clearLibrary() },
        onQueuesRemapped = { remapped ->
            settings.update { values ->
                values.copy(swipes = values.swipes.remapQueues { id -> remapped[id] ?: AppDatabase.DEFAULT_QUEUE_ID })
            }
        },
    )
    val playback: PlaybackController = PlaybackController(
        context = context.applicationContext,
        onPlayEpisode = { episodeId -> this.enqueueWrite { queueRepository.ensureInQueueOnPlay(episodeId) } },
        restoreEpisode = {
            // The last episode, unless it has since been finished or removed.
            playbackPrefs.lastEpisodeId?.takeIf { id ->
                feedRepository.getEpisode(id)?.let { it.state != com.podlistener.data.db.EpisodeState.PLAYED } == true
            }
        },
        fallbackEpisode = {
            queueRepository.firstPlayableEpisodeId(playbackPrefs.activeQueueId)
        },
    )

    /** Counts the times Android refused to start the playback service in the foreground from the background. */
    val backgroundStartBlocked = kotlinx.coroutines.flow.MutableStateFlow(0L)

    /** The watch's remote control; it gets its own connection to the player. */
    val remoteCommands: RemoteCommandHandler? = wearLink?.let {
        RemoteCommandHandler(
            context = context.applicationContext,
            database = database,
            playbackPrefs = playbackPrefs,
            controller = PlaybackController(
                context = context.applicationContext,
                onPlayEpisode = { episodeId -> this.enqueueWrite { queueRepository.ensureInQueueOnPlay(episodeId) } },
            ),
            backgroundStartBlocked = backgroundStartBlocked,
            scope = appScope,
        )
    }

    /** Applies the watch's edits. */
    val wearOps: WearOpApplier? = wearLink?.let {
        WearOpApplier(
            database, queueRepository, playbackPrefs, settings = { settings.current },
            deleteDownload = { downloadRepository.deleteIfDownloaded(it) },
        )
    }

    /**
     * Deletes every podcast (with its episodes, history and downloaded files), every queue but
     * "Up next" (emptied) and all tags. App settings stay. Used when a restore wipes first.
     */
    suspend fun clearLibrary() {
        withContext(Dispatchers.Main) { playback.stop() }
        playbackPrefs.lastEpisodeId = null
        playbackPrefs.clearLastEpisodesPerQueue()
        playbackPrefs.activeQueueId = AppDatabase.DEFAULT_QUEUE_ID
        val feeds = database.feedDao().getAll()
        for (feed in feeds) {
            database.episodeDao().getForFeed(feed.id)
                .filter { it.downloadState == DownloadState.QUEUED || it.downloadState == DownloadState.DOWNLOADING }
                .forEach { downloadRepository.cancel(it.id) }
        }
        feedRepository.unsubscribeAll(feeds.map { it.id }) // episodes, queue entries and tag links cascade
        queueRepository.resetQueues()
        database.tagDao().deleteUnusedTags()
        // New id space as far as the watch is concerned: it drops its copy and takes the new one.
        database.syncMetaDao().setEpoch(java.util.UUID.randomUUID().toString())
    }

    /** Keeps the watch app's copy of the queues current. */
    val wearSync: WearSyncPublisher? = wearLink?.let { link ->
        WearSyncPublisher(database, playbackPrefs, settings.values, link::putSnapshot).also { it.start(appScope) }
    }

    /** What the phone plays, for the watch's remote mode. */
    val nowPlayingPublisher: NowPlayingPublisher? = wearLink?.let { link ->
        NowPlayingPublisher(
            appScope,
            link::putNowPlaying,
            libraryEpoch = { database.syncMetaDao().get()?.libraryEpoch },
            mediaUrl = { id -> database.episodeDao().get(id)?.mediaUrl },
        )
    }

    private val writes = Channel<suspend () -> Unit>(Channel.UNLIMITED)

    init {
        // The widget's metronome button shows whether it's running and its pace.
        appScope.launch {
            metronome.state.map { it.running to it.bpm }.distinctUntilChanged().drop(1).collect {
                com.podlistener.widget.PodListenerWidget.updateAll(context.applicationContext)
            }
        }
        // The app-wide add-to-queue location became a per-queue one: carry it over once.
        settings.takeLegacyAddToQueueLocation()?.let { legacy ->
            enqueueWrite { queueRepository.setAddLocationForAll(legacy) }
        }
        appScope.launch {
            for (write in writes) {
                try {
                    write()
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.w("AppContainer", "Background write failed", e)
                }
            }
        }
    }

    /** Runs [block] after all earlier enqueued writes, one at a time (e.g. "save position" then "mark played"). */
    fun enqueueWrite(block: suspend () -> Unit) {
        writes.trySend(block)
    }

    companion object {
        fun defaultHttpClient(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(60, TimeUnit.SECONDS)
            .build()

        /**
         * App-specific storage on every mounted volume (phone first, then SD cards): no permission
         * needed, removed with the app.
         */
        fun downloadRoots(context: Context): List<File> {
            val volumes = context.getExternalFilesDirs(null).filterNotNull()
                .filter { Environment.getExternalStorageState(it) == Environment.MEDIA_MOUNTED }
                .map { File(it, "episodes") }
            return volumes.ifEmpty { listOf(File(context.filesDir, "episodes")) }
        }

        fun create(context: Context): AppContainer {
            val client = defaultHttpClient()
            return AppContainer(
                context = context,
                database = AppDatabase.create(context),
                feedFetcher = OkHttpFeedFetcher(client, FeedParser { Xml.newPullParser() }),
                playbackPrefs = PlaybackPrefs(context),
                httpClient = client,
                wearLink = DataLayerWearLink(context),
                checkForUpdatesOnStart = true,
            )
        }
    }
}
