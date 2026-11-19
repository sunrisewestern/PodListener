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
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Shader
import android.os.Build
import android.util.Log
import android.util.SizeF
import android.view.View
import android.widget.RemoteViews
import coil3.SingletonImageLoader
import coil3.request.ImageRequest
import coil3.request.SuccessResult
import coil3.request.allowHardware
import coil3.toBitmap
import com.podlistener.AppContainer
import com.podlistener.MainActivity
import com.podlistener.PodListenerApp
import com.podlistener.R
import com.podlistener.data.db.EpisodeState
import com.podlistener.settings.PlayerControlButton
import com.podlistener.ui.common.Format
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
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
)

open class PodListenerWidget : AppWidgetProvider() {

    protected open val isSquareProvider: Boolean get() = false

    override fun onUpdate(context: Context, appWidgetManager: AppWidgetManager, appWidgetIds: IntArray) {
        updateWidgets(context, appWidgetManager, appWidgetIds, isSquare = isSquareProvider)
    }

    override fun onAppWidgetOptionsChanged(
        context: Context,
        appWidgetManager: AppWidgetManager,
        appWidgetId: Int,
        newOptions: android.os.Bundle,
    ) {
        updateWidgets(context, appWidgetManager, intArrayOf(appWidgetId), isSquare = isSquareProvider)
    }

    override fun onDeleted(context: Context, appWidgetIds: IntArray) {
        val app = context.applicationContext as? PodListenerApp ?: return
        appWidgetIds.forEach { app.container.widgetPrefs.delete(it) }
    }

    override fun onReceive(context: Context, intent: Intent) {
        super.onReceive(context, intent)
        val action = intent.action ?: return
        if (!action.startsWith(ACTION_PREFIX)) return
        val app = context.applicationContext as? PodListenerApp ?: return
        val container = app.container
        handleAction(container, action)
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
                val current = playback.state.value?.speed ?: container.playbackPrefs.speed
                val index = speeds.indexOfFirst { abs(it - current) < 0.01f }
                val next = speeds[(index + 1) % speeds.size]
                if (playback.state.value != null) {
                    playback.setSpeed(next)
                } else {
                    container.playbackPrefs.speed = next
                }
            }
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

        private var cachedCoverUri: String? = null
        private var cachedCoverBitmap: Bitmap? = null

        fun shapeForBarSize(widthDp: Int, heightDp: Int): WidgetShape =
            if (heightDp >= 110) WidgetShape.EXPANDED_4X2 else WidgetShape.BAR_4X1

        fun shapeForSquareSize(widthDp: Int, heightDp: Int): WidgetShape =
            if (widthDp >= 220) WidgetShape.EXPANDED_4X2 else WidgetShape.SQUARE_2X2

        fun updateAll(context: Context) {
            val appContext = context.applicationContext
            val manager = AppWidgetManager.getInstance(appContext) ?: return
            val barIds = manager.getAppWidgetIds(ComponentName(appContext, PodListenerWidget::class.java))
            if (barIds.isNotEmpty()) updateWidgets(appContext, manager, barIds, isSquare = false)
            val squareIds = manager.getAppWidgetIds(ComponentName(appContext, PodListenerSquareWidget::class.java))
            if (squareIds.isNotEmpty()) updateWidgets(appContext, manager, squareIds, isSquare = true)
        }

        fun updateWidget(context: Context, appWidgetId: Int) {
            val appContext = context.applicationContext
            val manager = AppWidgetManager.getInstance(appContext) ?: return
            val isSquare = manager.getAppWidgetInfo(appWidgetId)?.provider?.className ==
                PodListenerSquareWidget::class.java.name
            updateWidgets(appContext, manager, intArrayOf(appWidgetId), isSquare = isSquare)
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

        private fun updateWidgets(
            context: Context,
            manager: AppWidgetManager,
            appWidgetIds: IntArray,
            isSquare: Boolean,
        ) {
            val app = context.applicationContext as? PodListenerApp ?: return
            val container = app.container
            container.appScope.launch {
                val base = loadBaseState(container)
                val rendered = mutableListOf<Pair<Int, WidgetSnapshot>>()
                for (id in appWidgetIds) {
                    val config = container.widgetPrefs.get(id)
                    val coverBitmap = if (config.useCoverBackground && base.artworkUri != null) {
                        loadRoundedCover(context, base.artworkUri)
                    } else {
                        null
                    }
                    rendered += id to WidgetSnapshot(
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
                        coverBitmap = coverBitmap,
                    )
                }
                withContext(Dispatchers.Main) {
                    for ((id, snapshot) in rendered) {
                        val options = manager.getAppWidgetOptions(id)
                        val minWidth = options.getInt(AppWidgetManager.OPTION_APPWIDGET_MIN_WIDTH, 0)
                        val minHeight = options.getInt(AppWidgetManager.OPTION_APPWIDGET_MIN_HEIGHT, 0)
                        val views = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && minWidth <= 0 && minHeight <= 0) {
                            if (isSquare) {
                                RemoteViews(
                                    mapOf(
                                        SizeF(110f, 110f) to buildRemoteViews(context, WidgetShape.SQUARE_2X2, snapshot),
                                        SizeF(250f, 110f) to buildRemoteViews(context, WidgetShape.EXPANDED_4X2, snapshot),
                                    ),
                                )
                            } else {
                                RemoteViews(
                                    mapOf(
                                        SizeF(250f, 50f) to buildRemoteViews(context, WidgetShape.BAR_4X1, snapshot),
                                        SizeF(250f, 110f) to buildRemoteViews(context, WidgetShape.EXPANDED_4X2, snapshot),
                                    ),
                                )
                            }
                        } else {
                            val shape = if (isSquare) {
                                shapeForSquareSize(minWidth, minHeight)
                            } else {
                                shapeForBarSize(minWidth, minHeight)
                            }
                            buildRemoteViews(context, shape, snapshot)
                        }
                        manager.updateAppWidget(id, views)
                    }
                }
            }
        }

        private suspend fun loadBaseState(container: AppContainer): BaseState {
            val settings = container.settings.current
            val np = container.playback.state.value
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

        private suspend fun loadRoundedCover(context: Context, uri: String): Bitmap? {
            if (uri == cachedCoverUri && cachedCoverBitmap != null) return cachedCoverBitmap
            return try {
                val request = ImageRequest.Builder(context)
                    .data(uri)
                    .size(320)
                    .allowHardware(false)
                    .build()
                val result = SingletonImageLoader.get(context).execute(request)
                val raw = (result as? SuccessResult)?.image?.toBitmap() ?: return null
                val rounded = roundBitmap(raw, radiusPx = 32f)
                cachedCoverUri = uri
                cachedCoverBitmap = rounded
                rounded
            } catch (e: Exception) {
                Log.w(TAG, "Couldn't load widget cover art", e)
                null
            }
        }

        private fun roundBitmap(source: Bitmap, radiusPx: Float): Bitmap {
            val out = Bitmap.createBitmap(source.width, source.height, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(out)
            val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                shader = BitmapShader(source, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP)
            }
            canvas.drawRoundRect(RectF(0f, 0f, source.width.toFloat(), source.height.toFloat()), radiusPx, radiusPx, paint)
            return out
        }

        fun buildRemoteViews(context: Context, shape: WidgetShape, snapshot: WidgetSnapshot): RemoteViews {
            val layoutId = when (shape) {
                WidgetShape.BAR_4X1 -> R.layout.widget_player_4x1
                WidgetShape.EXPANDED_4X2 -> R.layout.widget_player_4x2
                WidgetShape.SQUARE_2X2 -> R.layout.widget_player_2x2
            }
            val views = RemoteViews(context.packageName, layoutId)

            val alpha = (snapshot.opacityPercent.coerceIn(0, 100) * 255) / 100
            if (snapshot.useCoverBackground && snapshot.coverBitmap != null) {
                views.setViewVisibility(R.id.widget_bg_cover, View.VISIBLE)
                views.setImageViewBitmap(R.id.widget_bg_cover, snapshot.coverBitmap)
                views.setInt(R.id.widget_bg_cover, "setImageAlpha", alpha)
                views.setImageViewResource(R.id.widget_bg_scrim, R.drawable.widget_scrim_rounded)
                views.setInt(R.id.widget_bg_scrim, "setImageAlpha", alpha)
            } else {
                views.setViewVisibility(R.id.widget_bg_cover, View.GONE)
                views.setImageViewResource(R.id.widget_bg_scrim, R.drawable.widget_bg_rounded)
                views.setInt(R.id.widget_bg_scrim, "setImageAlpha", alpha)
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
                views.setTextViewText(R.id.widget_podcast, snapshot.podcast)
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
                    views.setImageViewResource(binding.viewId, spec.iconRes)
                    views.setContentDescription(binding.viewId, spec.contentDescription)
                    views.setOnClickPendingIntent(binding.viewId, actionIntent(context, spec.action, binding.requestCode))
                    if (shape == WidgetShape.EXPANDED_4X2) {
                        views.setTextViewText(binding.labelId, spec.shortLabel)
                    }
                }
            }

            if (shape == WidgetShape.SQUARE_2X2) {
                val hasSecondary = PlayerControlButton.SLEEP_TIMER in snapshot.buttons ||
                    PlayerControlButton.SPEED in snapshot.buttons ||
                    PlayerControlButton.SKIP_EPISODE in snapshot.buttons
                views.setViewVisibility(R.id.widget_row_secondary, if (hasSecondary) View.VISIBLE else View.GONE)
            }

            return views
        }

        private fun specFor(button: PlayerControlButton, snapshot: WidgetSnapshot): ButtonSpec = when (button) {
            PlayerControlButton.SLEEP_TIMER -> ButtonSpec(
                if (snapshot.sleepActive) R.drawable.ic_widget_sleep_active else R.drawable.ic_widget_sleep,
                ACTION_SLEEP_TIMER,
                if (snapshot.sleepActive) "Cancel sleep timer" else "Sleep timer ${snapshot.sleepMinutes} minutes",
                if (snapshot.sleepActive) "Sleep on" else "${snapshot.sleepMinutes}m",
            )
            PlayerControlButton.SPEED -> ButtonSpec(
                R.drawable.ic_widget_speed,
                ACTION_SPEED,
                "Playback speed ${Format.speed(snapshot.speed)}",
                Format.speed(snapshot.speed),
            )
            PlayerControlButton.REWIND -> ButtonSpec(
                R.drawable.ic_widget_rewind,
                ACTION_REWIND,
                "Rewind ${snapshot.rewindSeconds} seconds",
                "-${snapshot.rewindSeconds}s",
            )
            PlayerControlButton.FAST_FORWARD -> ButtonSpec(
                R.drawable.ic_widget_fast_forward,
                ACTION_FAST_FORWARD,
                "Fast-forward ${snapshot.fastForwardSeconds} seconds",
                "+${snapshot.fastForwardSeconds}s",
            )
            PlayerControlButton.SKIP_EPISODE -> ButtonSpec(
                R.drawable.ic_widget_skip,
                ACTION_SKIP_EPISODE,
                "Skip episode",
                "Skip",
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

class PodListenerSquareWidget : PodListenerWidget() {
    override val isSquareProvider: Boolean get() = true
}
