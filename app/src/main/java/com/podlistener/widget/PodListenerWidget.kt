package com.podlistener.widget

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapShader
import android.graphics.Canvas
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Shader
import android.os.Build
import android.util.Log
import android.util.SizeF
import android.view.View
import android.widget.RemoteViews
import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import androidx.media3.session.CommandButton
import coil3.SingletonImageLoader
import coil3.request.ImageRequest
import coil3.request.SuccessResult
import coil3.request.allowHardware
import coil3.toBitmap
import com.podlistener.AppContainer
import com.podlistener.MainActivity
import com.podlistener.PodListenerApp
import com.podlistener.R
import com.podlistener.metronome.Metronome
import com.podlistener.data.db.EpisodeState
import com.podlistener.playback.PlaybackService
import com.podlistener.settings.PlayerControlButton
import com.podlistener.ui.common.Format
import com.podlistener.playback.NowPlaying
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlin.math.abs

enum class WidgetShape {
    BAR_4X1,
    EXPANDED_4X2,
    SQUARE_2X2,
}

data class WidgetSnapshot(
    val title: String,
    val podcast: String,
    val positionMs: Long,
    val durationMs: Long,
    val isPlaying: Boolean,
    val speed: Float,
    val sleepActive: Boolean,
    val sleepMinutes: Int,
    val rewindSeconds: Int,
    val fastForwardSeconds: Int,
    val buttons: Set<PlayerControlButton>,
    val opacityPercent: Int,
    val useCoverBackground: Boolean,
    val coverBitmap: Bitmap?,
    val backgroundBitmap: Bitmap? = coverBitmap,
    val backgroundEffect: WidgetBackgroundEffect = WidgetBackgroundEffect.NONE,
    /** Wallpaper colors, when [backgroundEffect] needs them. */
    val palette: WidgetPalette? = null,
    val metronomeOn: Boolean = false,
    val metronomeBpm: Int = Metronome.DEFAULT_BPM,
)

open class PodListenerWidget : AppWidgetProvider() {

    protected open val defaultShape: WidgetShape get() = WidgetShape.BAR_4X1

    override fun onUpdate(context: Context, appWidgetManager: AppWidgetManager, appWidgetIds: IntArray) {
        updateWidgets(context, appWidgetManager, appWidgetIds, defaultShape = defaultShape, force = true)
    }

    override fun onAppWidgetOptionsChanged(
        context: Context,
        appWidgetManager: AppWidgetManager,
        appWidgetId: Int,
        newOptions: android.os.Bundle,
    ) {
        updateWidgets(context, appWidgetManager, intArrayOf(appWidgetId), defaultShape = defaultShape, force = true)
    }

    override fun onDisabled(context: Context) {
        // No widgets left: drop the cached art.
        lastRendered.clear()
        cachedBackgrounds.clear()
        cachedCoverUri = null
        cachedRawCover = null
        cachedThumbBitmap = null
    }

    override fun onDeleted(context: Context, appWidgetIds: IntArray) {
        val app = context.applicationContext as? PodListenerApp ?: return
        appWidgetIds.forEach {
            app.container.widgetPrefs.delete(it)
            lastRendered.remove(it)
        }
    }

    override fun onReceive(context: Context, intent: Intent) {
        super.onReceive(context, intent)
        val action = intent.action ?: return
        if (!action.startsWith(ACTION_PREFIX)) return
        val app = context.applicationContext as? PodListenerApp ?: return
        val container = app.container
        // A running playback service acts at once; otherwise go through a (slower) controller connection.
        // Either way the service redraws the widget when the player actually changes.
        if (container.widgetActionHandler?.invoke(action) != true) handleAction(container, action)
        updateAll(context)
    }

    private fun handleAction(container: AppContainer, action: String) {
        val playback = container.playback
        when (action) {
            ACTION_PLAY_PAUSE -> {
                if (playback.state.value != null) playback.togglePlayPause() else playback.resume()
            }
            ACTION_REWIND -> playback.skipBack()
            ACTION_FAST_FORWARD -> playback.skipForward()
            ACTION_SKIP_EPISODE -> playback.skipEpisode()
            ACTION_SPEED -> {
                val speeds = container.settings.current.availableSpeeds
                if (speeds.isEmpty()) return
                val current = playback.state.value?.speed ?: container.playbackPrefs.speed
                val index = speeds.indexOfFirst { abs(it - current) < 0.01f }
                val next = speeds[(index + 1) % speeds.size]
                if (playback.state.value != null) {
                    playback.setSpeed(next)
                } else {
                    container.playbackPrefs.speed = next
                }
            }
            ACTION_METRONOME -> container.metronome.toggle()
            ACTION_SLEEP_TIMER -> {
                val active = playback.state.value?.sleep?.active == true
                if (active) {
                    playback.cancelSleepTimer()
                } else {
                    val minutes = container.settings.current.lastSleepTimerMinutes.coerceAtLeast(1)
                    playback.setSleepTimer(minutes * 60_000L)
                }
            }
        }
    }

    companion object {
        private const val TAG = "PodListenerWidget"
        private const val ACTION_PREFIX = "com.podlistener.widget."
        const val ACTION_PLAY_PAUSE = "com.podlistener.widget.PLAY_PAUSE"
        const val ACTION_REWIND = "com.podlistener.widget.REWIND"
        const val ACTION_FAST_FORWARD = "com.podlistener.widget.FAST_FORWARD"
        const val ACTION_SKIP_EPISODE = "com.podlistener.widget.SKIP_EPISODE"
        const val ACTION_SPEED = "com.podlistener.widget.SPEED"
        const val ACTION_SLEEP_TIMER = "com.podlistener.widget.SLEEP_TIMER"
        const val ACTION_METRONOME = "com.podlistener.widget.METRONOME"

        private var cachedCoverUri: String? = null
        private var cachedRawCover: Bitmap? = null
        private var cachedThumbBitmap: Bitmap? = null
        /** Cover backgrounds cut for [cachedCoverUri], per shape, so redraws don't re-render them. */
        private val cachedBackgrounds = java.util.concurrent.ConcurrentHashMap<BackgroundKey, Bitmap>()

        private data class BackgroundKey(
            val shape: WidgetShape,
            val effect: WidgetBackgroundEffect,
            val palette: WidgetPalette?,
        )
        /** Last snapshot pushed per widget id: unchanged widgets are not re-sent to the launcher. */
        private val lastRendered = java.util.concurrent.ConcurrentHashMap<Int, WidgetSnapshot>()
        private val updateLock = Any()
        private val renderLock = Mutex()
        private var pendingUpdate: Job? = null
        /** Player events come in bursts (play -> state -> metadata -> speed); draw once per burst. */
        private const val UPDATE_DEBOUNCE_MS = 60L

        fun defaultShapeForProvider(className: String?): WidgetShape = when (className) {
            PodListenerExpandedWidget::class.java.name -> WidgetShape.EXPANDED_4X2
            PodListenerSquareWidget::class.java.name -> WidgetShape.SQUARE_2X2
            else -> WidgetShape.BAR_4X1
        }

        fun shapeForBarSize(widthDp: Int, heightDp: Int): WidgetShape =
            if (heightDp >= 110) WidgetShape.EXPANDED_4X2 else WidgetShape.BAR_4X1

        fun shapeForExpandedSize(widthDp: Int, heightDp: Int): WidgetShape = WidgetShape.EXPANDED_4X2

        fun shapeForSquareSize(widthDp: Int, heightDp: Int): WidgetShape =
            if (widthDp >= 220) WidgetShape.EXPANDED_4X2 else WidgetShape.SQUARE_2X2

        /** Redraws every widget soon, folding bursts of calls into one update. */
        fun updateAll(context: Context) {
            val appContext = context.applicationContext
            val container = (appContext as? PodListenerApp)?.container ?: return
            synchronized(updateLock) {
                // A queued update reads the state when it runs, so it covers this call too.
                if (pendingUpdate?.isActive == true) return
                pendingUpdate = container.appScope.launch {
                    delay(UPDATE_DEBOUNCE_MS)
                    synchronized(updateLock) { pendingUpdate = null }
                    updateAllNow(appContext)
                }
            }
        }

        private fun updateAllNow(appContext: Context) {
            val manager = AppWidgetManager.getInstance(appContext) ?: return
            val barIds = manager.getAppWidgetIds(ComponentName(appContext, PodListenerWidget::class.java))
            if (barIds.isNotEmpty()) updateWidgets(appContext, manager, barIds, defaultShape = WidgetShape.BAR_4X1)
            val expandedIds = manager.getAppWidgetIds(ComponentName(appContext, PodListenerExpandedWidget::class.java))
            if (expandedIds.isNotEmpty()) updateWidgets(appContext, manager, expandedIds, defaultShape = WidgetShape.EXPANDED_4X2)
            val squareIds = manager.getAppWidgetIds(ComponentName(appContext, PodListenerSquareWidget::class.java))
            if (squareIds.isNotEmpty()) updateWidgets(appContext, manager, squareIds, defaultShape = WidgetShape.SQUARE_2X2)
        }

        fun updateWidget(context: Context, appWidgetId: Int) {
            val appContext = context.applicationContext
            val manager = AppWidgetManager.getInstance(appContext) ?: return
            val defaultShape = defaultShapeForProvider(manager.getAppWidgetInfo(appWidgetId)?.provider?.className)
            updateWidgets(appContext, manager, intArrayOf(appWidgetId), defaultShape = defaultShape, force = true)
        }

        private data class BaseState(
            val title: String,
            val podcast: String,
            val positionMs: Long,
            val durationMs: Long,
            val isPlaying: Boolean,
            val speed: Float,
            val sleepActive: Boolean,
            val sleepMinutes: Int,
            val rewindSeconds: Int,
            val fastForwardSeconds: Int,
            val artworkUri: String?,
        )

        private data class RenderedWidget(
            val id: Int,
            val options: android.os.Bundle,
            val snapshot: WidgetSnapshot,
            val rawCover: Bitmap?,
        )

        private fun updateWidgets(
            context: Context,
            manager: AppWidgetManager,
            appWidgetIds: IntArray,
            defaultShape: WidgetShape,
            force: Boolean = false,
        ) {
            val app = context.applicationContext as? PodListenerApp ?: return
            val container = app.container
            container.appScope.launch {
              // One update at a time: a slow one (cover download) must not land after a newer one,
              // and the cover caches are only touched here.
              renderLock.withLock {
                // The service's player is the truth while it runs; it may only be touched on the main thread.
                val live = container.widgetPlaybackSnapshot?.let { snapshot ->
                    withContext(Dispatchers.Main.immediate) { runCatching { snapshot() }.getOrNull() }
                }
                val base = loadBaseState(container, live)
                val rawCover = base.artworkUri?.let { loadRawCover(context, it) }
                val thumbCover = rawCover?.let { thumbCoverFor(base.artworkUri, it) }
                val palette = WidgetEffects.wallpaperPalette(context)
                val rendered = appWidgetIds.map { id ->
                    val options = manager.getAppWidgetOptions(id)
                    val minWidth = options.getInt(AppWidgetManager.OPTION_APPWIDGET_MIN_WIDTH, 0)
                    val minHeight = options.getInt(AppWidgetManager.OPTION_APPWIDGET_MIN_HEIGHT, 0)
                    val resolvedShape = when (defaultShape) {
                        WidgetShape.BAR_4X1 -> shapeForBarSize(minWidth, minHeight)
                        WidgetShape.EXPANDED_4X2 -> shapeForExpandedSize(minWidth, minHeight)
                        WidgetShape.SQUARE_2X2 -> shapeForSquareSize(minWidth, minHeight)
                    }
                    val config = container.widgetPrefs.get(id, defaultShape)
                    val widgetPalette = palette.takeIf { config.backgroundEffect == WidgetBackgroundEffect.WALLPAPER }
                    val bgBitmap = if (config.useCoverBackground && rawCover != null) {
                        backgroundBitmapFor(rawCover, resolvedShape, config.backgroundEffect, widgetPalette)
                    } else {
                        null
                    }
                    RenderedWidget(
                        id = id,
                        options = options,
                        snapshot = WidgetSnapshot(
                            title = base.title,
                            podcast = base.podcast,
                            positionMs = base.positionMs,
                            durationMs = base.durationMs,
                            isPlaying = base.isPlaying,
                            speed = base.speed,
                            sleepActive = base.sleepActive,
                            sleepMinutes = base.sleepMinutes,
                            rewindSeconds = base.rewindSeconds,
                            fastForwardSeconds = base.fastForwardSeconds,
                            buttons = config.buttons,
                            opacityPercent = config.opacityPercent,
                            useCoverBackground = config.useCoverBackground,
                            coverBitmap = thumbCover,
                            backgroundBitmap = bgBitmap,
                            backgroundEffect = config.backgroundEffect,
                            palette = widgetPalette,
                            metronomeOn = container.metronome.current.running,
                            metronomeBpm = container.metronome.current.bpm,
                        ),
                        rawCover = rawCover,
                    )
                }
                // RemoteViews are plain data: build and send them here, off the main thread.
                run {
                    for (item in rendered) {
                        if (!force && lastRendered[item.id] == item.snapshot) continue
                        val minWidth = item.options.getInt(AppWidgetManager.OPTION_APPWIDGET_MIN_WIDTH, 0)
                        val minHeight = item.options.getInt(AppWidgetManager.OPTION_APPWIDGET_MIN_HEIGHT, 0)
                        val snap = item.snapshot
                        val views = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && minWidth <= 0 && minHeight <= 0) {
                            when (defaultShape) {
                                WidgetShape.SQUARE_2X2 -> RemoteViews(
                                    mapOf(
                                        SizeF(110f, 110f) to buildRemoteViews(
                                            context,
                                            WidgetShape.SQUARE_2X2,
                                            snapshotForShape(snap, item.rawCover, WidgetShape.SQUARE_2X2),
                                        ),
                                        SizeF(250f, 110f) to buildRemoteViews(
                                            context,
                                            WidgetShape.EXPANDED_4X2,
                                            snapshotForShape(snap, item.rawCover, WidgetShape.EXPANDED_4X2),
                                        ),
                                    ),
                                )
                                WidgetShape.BAR_4X1 -> RemoteViews(
                                    mapOf(
                                        SizeF(250f, 56f) to buildRemoteViews(
                                            context,
                                            WidgetShape.BAR_4X1,
                                            snapshotForShape(snap, item.rawCover, WidgetShape.BAR_4X1),
                                        ),
                                        SizeF(250f, 110f) to buildRemoteViews(
                                            context,
                                            WidgetShape.EXPANDED_4X2,
                                            snapshotForShape(snap, item.rawCover, WidgetShape.EXPANDED_4X2),
                                        ),
                                    ),
                                )
                                WidgetShape.EXPANDED_4X2 -> buildRemoteViews(context, WidgetShape.EXPANDED_4X2, snap)
                            }
                        } else {
                            val shape = when (defaultShape) {
                                WidgetShape.BAR_4X1 -> shapeForBarSize(minWidth, minHeight)
                                WidgetShape.EXPANDED_4X2 -> shapeForExpandedSize(minWidth, minHeight)
                                WidgetShape.SQUARE_2X2 -> shapeForSquareSize(minWidth, minHeight)
                            }
                            buildRemoteViews(context, shape, snap)
                        }
                        manager.updateAppWidget(item.id, views)
                        lastRendered[item.id] = item.snapshot
                    }
                }
              }
            }
        }

        private fun snapshotForShape(snapshot: WidgetSnapshot, rawCover: Bitmap?, shape: WidgetShape): WidgetSnapshot =
            if (snapshot.useCoverBackground && rawCover != null) {
                snapshot.copy(
                    backgroundBitmap = backgroundBitmapFor(rawCover, shape, snapshot.backgroundEffect, snapshot.palette),
                )
            } else {
                snapshot
            }

        private suspend fun loadBaseState(container: AppContainer, live: NowPlaying?): BaseState {
            val settings = container.settings.current
            val np = live ?: container.playback.state.value
            val fallbackId = if (np == null) {
                container.playbackPrefs.lastEpisodeId?.takeIf { id ->
                    container.feedRepository.getEpisode(id)?.state != EpisodeState.PLAYED
                } ?: container.queueRepository.firstPlayableEpisodeId(container.playbackPrefs.activeQueueId)
            } else {
                null
            }
            val fallbackEpisode = fallbackId?.let { container.feedRepository.getEpisode(it) }
            val fallbackFeed = fallbackEpisode?.let { container.feedRepository.getFeed(it.feedId) }

            return BaseState(
                title = np?.title ?: fallbackEpisode?.title ?: "Nothing playing",
                podcast = np?.podcast ?: fallbackFeed?.title.orEmpty(),
                positionMs = np?.positionMs ?: fallbackEpisode?.position ?: 0L,
                durationMs = np?.durationMs ?: fallbackEpisode?.duration ?: 0L,
                isPlaying = np?.isPlaying == true,
                speed = np?.speed ?: fallbackFeed?.playbackSpeed ?: container.playbackPrefs.speed,
                sleepActive = np?.sleep?.active == true,
                sleepMinutes = settings.lastSleepTimerMinutes,
                rewindSeconds = settings.rewindSeconds,
                fastForwardSeconds = settings.fastForwardSeconds,
                artworkUri = np?.artworkUri ?: fallbackEpisode?.imageUrl ?: fallbackFeed?.imageUrl,
            )
        }

        private suspend fun loadRawCover(context: Context, uri: String): Bitmap? {
            if (uri == cachedCoverUri && cachedRawCover != null) return cachedRawCover
            return try {
                val request = ImageRequest.Builder(context)
                    .data(uri)
                    .size(512)
                    .allowHardware(false)
                    .build()
                val result = SingletonImageLoader.get(context).execute(request)
                val raw = (result as? SuccessResult)?.image?.toBitmap() ?: return null
                cachedBackgrounds.clear()
                cachedCoverUri = uri
                cachedRawCover = raw
                cachedThumbBitmap = cropAndRound(raw, targetWidth = 160, targetHeight = 160, radiusPx = 28f)
                raw
            } catch (e: Exception) {
                Log.w(TAG, "Couldn't load widget cover art", e)
                null
            }
        }

        private fun thumbCoverFor(uri: String?, raw: Bitmap): Bitmap {
            if (uri != null && uri == cachedCoverUri && cachedThumbBitmap != null) return cachedThumbBitmap!!
            return cropAndRound(raw, targetWidth = 160, targetHeight = 160, radiusPx = 28f).also {
                if (uri == cachedCoverUri) cachedThumbBitmap = it
            }
        }

        private fun backgroundBitmapFor(
            raw: Bitmap,
            shape: WidgetShape,
            effect: WidgetBackgroundEffect,
            palette: WidgetPalette?,
        ): Bitmap =
            if (raw === cachedRawCover) {
                cachedBackgrounds.getOrPut(BackgroundKey(shape, effect, palette)) { renderBackground(raw, shape, effect, palette) }
            } else {
                renderBackground(raw, shape, effect, palette)
            }

        /** Background bitmap size per shape; the layouts stretch it to the widget (fitXY / centerCrop). */
        private fun backgroundSize(shape: WidgetShape): Pair<Int, Int> = when (shape) {
            WidgetShape.BAR_4X1 -> 480 to 120
            WidgetShape.EXPANDED_4X2 -> 480 to 240
            WidgetShape.SQUARE_2X2 -> 240 to 240
        }

        private const val BACKGROUND_RADIUS_PX = 36f

        private fun renderBackground(
            raw: Bitmap,
            shape: WidgetShape,
            effect: WidgetBackgroundEffect,
            palette: WidgetPalette?,
        ): Bitmap {
            val (w, h) = backgroundSize(shape)
            return cropAndRound(
                WidgetEffects.prepareCover(raw, effect),
                targetWidth = w,
                targetHeight = h,
                radiusPx = BACKGROUND_RADIUS_PX,
                colorFilter = WidgetEffects.coverFilter(effect, palette),
            )
        }

        private fun cropAndRound(
            source: Bitmap,
            targetWidth: Int,
            targetHeight: Int,
            radiusPx: Float,
            colorFilter: android.graphics.ColorFilter? = null,
        ): Bitmap {
            val out = Bitmap.createBitmap(targetWidth, targetHeight, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(out)
            val srcW = source.width.toFloat().coerceAtLeast(1f)
            val srcH = source.height.toFloat().coerceAtLeast(1f)
            val scale = maxOf(targetWidth / srcW, targetHeight / srcH)
            val dx = (targetWidth - srcW * scale) / 2f
            val dy = (targetHeight - srcH * scale) / 2f
            val matrix = Matrix().apply {
                setScale(scale, scale)
                postTranslate(dx, dy)
            }
            val shader = BitmapShader(source, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP).apply {
                setLocalMatrix(matrix)
            }
            val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG).apply {
                this.shader = shader
                this.colorFilter = colorFilter
            }
            canvas.drawRoundRect(
                RectF(0f, 0f, targetWidth.toFloat(), targetHeight.toFloat()),
                radiusPx,
                radiusPx,
                paint,
            )
            return out
        }

        /** The plain background, or the scrim over the cover, styled by the snapshot's effect. */
        private fun setBackground(views: RemoteViews, shape: WidgetShape, snapshot: WidgetSnapshot, overCover: Boolean) {
            val palette = snapshot.palette
            when (snapshot.backgroundEffect) {
                WidgetBackgroundEffect.WALLPAPER -> when {
                    // A resource with system colors: the launcher keeps it in step with the wallpaper.
                    !overCover && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S ->
                        views.setImageViewResource(R.id.widget_bg_scrim, R.drawable.widget_bg_wallpaper)
                    palette != null -> {
                        val (w, h) = backgroundSize(shape)
                        views.setImageViewBitmap(
                            R.id.widget_bg_scrim,
                            WidgetEffects.tintedBackground(w, h, BACKGROUND_RADIUS_PX, palette.dark, scrim = overCover),
                        )
                    }
                    else -> views.setImageViewResource(
                        R.id.widget_bg_scrim,
                        if (overCover) R.drawable.widget_scrim_rounded else R.drawable.widget_bg_wallpaper,
                    )
                }
                WidgetBackgroundEffect.FROSTED -> views.setImageViewResource(
                    R.id.widget_bg_scrim,
                    if (overCover) R.drawable.widget_scrim_frosted else R.drawable.widget_bg_frosted,
                )
                WidgetBackgroundEffect.MONOCHROME -> views.setImageViewResource(
                    R.id.widget_bg_scrim,
                    if (overCover) R.drawable.widget_scrim_rounded else R.drawable.widget_bg_mono,
                )
                WidgetBackgroundEffect.NONE -> views.setImageViewResource(
                    R.id.widget_bg_scrim,
                    if (overCover) R.drawable.widget_scrim_rounded else R.drawable.widget_bg_rounded,
                )
            }
        }

        fun buildRemoteViews(context: Context, shape: WidgetShape, snapshot: WidgetSnapshot): RemoteViews {
            val layoutId = when (shape) {
                WidgetShape.BAR_4X1 -> R.layout.widget_player_4x1
                WidgetShape.EXPANDED_4X2 -> R.layout.widget_player_4x2
                WidgetShape.SQUARE_2X2 -> R.layout.widget_player_2x2
            }
            val views = RemoteViews(context.packageName, layoutId)

            val alpha = (snapshot.opacityPercent.coerceIn(0, 100) * 255) / 100
            if (snapshot.useCoverBackground && snapshot.backgroundBitmap != null) {
                views.setViewVisibility(R.id.widget_bg_cover, View.VISIBLE)
                views.setImageViewBitmap(R.id.widget_bg_cover, snapshot.backgroundBitmap)
                views.setInt(R.id.widget_bg_cover, "setImageAlpha", alpha)
                setBackground(views, shape, snapshot, overCover = true)
                views.setInt(R.id.widget_bg_scrim, "setImageAlpha", alpha)
                views.setViewVisibility(R.id.widget_cover_thumb, View.GONE)
            } else {
                views.setViewVisibility(R.id.widget_bg_cover, View.GONE)
                setBackground(views, shape, snapshot, overCover = false)
                views.setInt(R.id.widget_bg_scrim, "setImageAlpha", alpha)
                views.setViewVisibility(R.id.widget_cover_thumb, View.VISIBLE)
                if (snapshot.coverBitmap != null) {
                    views.setImageViewBitmap(R.id.widget_cover_thumb, snapshot.coverBitmap)
                } else {
                    views.setImageViewResource(R.id.widget_cover_thumb, R.drawable.widget_cover_placeholder)
                }
            }

            views.setTextViewText(R.id.widget_title, snapshot.title)
            val posText = "${Format.clock(snapshot.positionMs)} / ${Format.clock(snapshot.durationMs)}"
            views.setTextViewText(R.id.widget_position, posText)
            val progress = if (snapshot.durationMs > 0) {
                ((snapshot.positionMs * 1000L) / snapshot.durationMs).toInt().coerceIn(0, 1000)
            } else {
                0
            }
            views.setProgressBar(R.id.widget_progress, 1000, progress, false)

            if (shape == WidgetShape.EXPANDED_4X2) {
                if (snapshot.podcast.isNotBlank()) {
                    views.setViewVisibility(R.id.widget_podcast, View.VISIBLE)
                    views.setTextViewText(R.id.widget_podcast, snapshot.podcast)
                } else {
                    views.setViewVisibility(R.id.widget_podcast, View.GONE)
                }
                val badge = if (snapshot.durationMs > 0) {
                    "-${Format.clock((snapshot.durationMs - snapshot.positionMs).coerceAtLeast(0L))} left"
                } else {
                    ""
                }
                views.setTextViewText(R.id.widget_meta_badge, badge)
            }

            views.setOnClickPendingIntent(R.id.widget_info, openAppIntent(context))
            views.setImageViewResource(
                R.id.widget_play_pause,
                if (snapshot.isPlaying) R.drawable.ic_widget_pause else R.drawable.ic_widget_play,
            )
            views.setContentDescription(R.id.widget_play_pause, if (snapshot.isPlaying) "Pause" else "Play")
            views.setOnClickPendingIntent(R.id.widget_play_pause, actionIntent(context, ACTION_PLAY_PAUSE, 100))

            for (binding in BUTTON_BINDINGS) {
                val enabled = binding.button in snapshot.buttons
                val visibility = if (enabled) View.VISIBLE else View.GONE
                if (shape == WidgetShape.EXPANDED_4X2) {
                    views.setViewVisibility(binding.slotId, visibility)
                } else {
                    views.setViewVisibility(binding.viewId, visibility)
                }
                if (enabled) {
                    val spec = specFor(binding.button, snapshot)
                    val clickIntent = actionIntent(context, spec.action, binding.requestCode)
                    views.setImageViewResource(binding.viewId, spec.iconRes)
                    views.setContentDescription(binding.viewId, spec.contentDescription)
                    views.setOnClickPendingIntent(binding.viewId, clickIntent)
                    if (shape == WidgetShape.EXPANDED_4X2) {
                        views.setTextViewText(binding.labelId, spec.shortLabel)
                        views.setOnClickPendingIntent(binding.slotId, clickIntent)
                    }
                }
            }

            if (shape == WidgetShape.SQUARE_2X2) {
                val hasSecondary = PlayerControlButton.SLEEP_TIMER in snapshot.buttons ||
                    PlayerControlButton.METRONOME in snapshot.buttons ||
                    PlayerControlButton.SPEED in snapshot.buttons ||
                    PlayerControlButton.SKIP_EPISODE in snapshot.buttons
                views.setViewVisibility(R.id.widget_row_secondary, if (hasSecondary) View.VISIBLE else View.GONE)
            }

            return views
        }

        @OptIn(UnstableApi::class)
        private fun specFor(button: PlayerControlButton, snapshot: WidgetSnapshot): ButtonSpec = when (button) {
            PlayerControlButton.SLEEP_TIMER -> ButtonSpec(
                if (snapshot.sleepActive) R.drawable.ic_widget_sleep_active else R.drawable.ic_widget_sleep,
                ACTION_SLEEP_TIMER,
                if (snapshot.sleepActive) "Cancel sleep timer" else "Sleep timer ${snapshot.sleepMinutes} minutes",
                if (snapshot.sleepActive) "Sleep on" else "${snapshot.sleepMinutes}m",
            )
            PlayerControlButton.SPEED -> ButtonSpec(
                CommandButton.getIconResIdForIconConstant(PlaybackService.speedCommandIcon(snapshot.speed)),
                ACTION_SPEED,
                "Playback speed ${Format.speed(snapshot.speed)}",
                Format.speed(snapshot.speed),
            )
            PlayerControlButton.REWIND -> {
                ButtonSpec(
                    PlaybackService.skipIconRes(snapshot.rewindSeconds, forward = false),
                    ACTION_REWIND,
                    "Rewind ${snapshot.rewindSeconds} seconds",
                    "-${snapshot.rewindSeconds}s",
                )
            }
            PlayerControlButton.FAST_FORWARD -> {
                ButtonSpec(
                    PlaybackService.skipIconRes(snapshot.fastForwardSeconds, forward = true),
                    ACTION_FAST_FORWARD,
                    "Fast-forward ${snapshot.fastForwardSeconds} seconds",
                    "+${snapshot.fastForwardSeconds}s",
                )
            }
            PlayerControlButton.SKIP_EPISODE -> ButtonSpec(
                R.drawable.ic_widget_skip,
                ACTION_SKIP_EPISODE,
                "Skip episode",
                "Skip",
            )
            PlayerControlButton.METRONOME -> ButtonSpec(
                if (snapshot.metronomeOn) R.drawable.ic_widget_metronome_active else R.drawable.ic_widget_metronome,
                ACTION_METRONOME,
                if (snapshot.metronomeOn) "Stop metronome, ${snapshot.metronomeBpm} steps a minute" else "Start metronome, ${snapshot.metronomeBpm} steps a minute",
                if (snapshot.metronomeOn) "${snapshot.metronomeBpm} on" else "${snapshot.metronomeBpm}",
            )
        }

        private data class ButtonBinding(
            val button: PlayerControlButton,
            val viewId: Int,
            val slotId: Int,
            val labelId: Int,
            val requestCode: Int,
        )

        private val BUTTON_BINDINGS = listOf(
            ButtonBinding(
                PlayerControlButton.SLEEP_TIMER,
                R.id.widget_btn_sleep,
                R.id.widget_slot_sleep,
                R.id.widget_btn_sleep_label,
                200,
            ),
            ButtonBinding(
                PlayerControlButton.METRONOME,
                R.id.widget_btn_metronome,
                R.id.widget_slot_metronome,
                R.id.widget_btn_metronome_label,
                205,
            ),
            ButtonBinding(
                PlayerControlButton.SPEED,
                R.id.widget_btn_speed,
                R.id.widget_slot_speed,
                R.id.widget_btn_speed_label,
                201,
            ),
            ButtonBinding(
                PlayerControlButton.REWIND,
                R.id.widget_btn_rewind,
                R.id.widget_slot_rewind,
                R.id.widget_btn_rewind_label,
                202,
            ),
            ButtonBinding(
                PlayerControlButton.FAST_FORWARD,
                R.id.widget_btn_fast_forward,
                R.id.widget_slot_fast_forward,
                R.id.widget_btn_fast_forward_label,
                203,
            ),
            ButtonBinding(
                PlayerControlButton.SKIP_EPISODE,
                R.id.widget_btn_skip,
                R.id.widget_slot_skip,
                R.id.widget_btn_skip_label,
                204,
            ),
        )

        private data class ButtonSpec(
            val iconRes: Int,
            val action: String,
            val contentDescription: String,
            val shortLabel: String,
        )

        private fun actionIntent(context: Context, action: String, requestCode: Int): PendingIntent {
            val intent = Intent(context, PodListenerWidget::class.java).apply { this.action = action }
            return PendingIntent.getBroadcast(
                context,
                requestCode,
                intent,
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            )
        }

        private fun openAppIntent(context: Context): PendingIntent {
            val intent = Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP)
            return PendingIntent.getActivity(
                context,
                0,
                intent,
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            )
        }
    }
}

class PodListenerExpandedWidget : PodListenerWidget() {
    override val defaultShape: WidgetShape get() = WidgetShape.EXPANDED_4X2
}

class PodListenerSquareWidget : PodListenerWidget() {
    override val defaultShape: WidgetShape get() = WidgetShape.SQUARE_2X2
}
