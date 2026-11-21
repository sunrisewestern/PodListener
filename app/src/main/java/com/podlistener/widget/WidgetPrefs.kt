package com.podlistener.widget

import android.content.Context
import com.podlistener.settings.PlayerControlButton

data class WidgetConfig(
    val buttons: Set<PlayerControlButton> = WidgetPrefs.DEFAULT_WIDGET_BUTTONS,
    val opacityPercent: Int = 80,
    val useCoverBackground: Boolean = false,
    val backgroundEffect: WidgetBackgroundEffect = WidgetBackgroundEffect.NONE,
)

/** Per-widget configuration, persisted in SharedPreferences keyed by appWidgetId. */
class WidgetPrefs(
    context: Context,
    name: String = "widget_prefs",
) {
    private val prefs = context.getSharedPreferences(name, Context.MODE_PRIVATE)

    fun get(appWidgetId: Int, shape: WidgetShape = WidgetShape.EXPANDED_4X2): WidgetConfig {
        val btnKey = buttonsKey(appWidgetId)
        val buttons = if (!prefs.contains(btnKey)) {
            defaultButtonsFor(shape)
        } else {
            prefs.getString(btnKey, "")
                .orEmpty()
                .split(',')
                .mapNotNull { name -> PlayerControlButton.entries.firstOrNull { it.name == name.trim() } }
                .toSet()
        }
        return WidgetConfig(
            buttons = buttons,
            opacityPercent = prefs.getInt(opacityKey(appWidgetId), 80).coerceIn(0, 100),
            useCoverBackground = prefs.getBoolean(coverKey(appWidgetId), false),
            backgroundEffect = prefs.getString(effectKey(appWidgetId), null)
                ?.let { name -> WidgetBackgroundEffect.entries.firstOrNull { it.name == name } }
                ?: WidgetBackgroundEffect.NONE,
        )
    }

    fun set(appWidgetId: Int, config: WidgetConfig) {
        prefs.edit()
            .putString(buttonsKey(appWidgetId), config.buttons.joinToString(",") { it.name })
            .putInt(opacityKey(appWidgetId), config.opacityPercent.coerceIn(0, 100))
            .putBoolean(coverKey(appWidgetId), config.useCoverBackground)
            .putString(effectKey(appWidgetId), config.backgroundEffect.name)
            .apply()
    }

    fun delete(appWidgetId: Int) {
        prefs.edit()
            .remove(buttonsKey(appWidgetId))
            .remove(opacityKey(appWidgetId))
            .remove(coverKey(appWidgetId))
            .remove(effectKey(appWidgetId))
            .apply()
    }

    private fun buttonsKey(appWidgetId: Int) = "widget_${appWidgetId}_buttons"
    private fun opacityKey(appWidgetId: Int) = "widget_${appWidgetId}_opacity"
    private fun coverKey(appWidgetId: Int) = "widget_${appWidgetId}_cover"
    private fun effectKey(appWidgetId: Int) = "widget_${appWidgetId}_effect"

    companion object {
        val DEFAULT_BAR_4X1_BUTTONS = setOf(
            PlayerControlButton.REWIND,
            PlayerControlButton.FAST_FORWARD,
        )
        val DEFAULT_EXPANDED_4X2_BUTTONS = setOf(
            PlayerControlButton.SLEEP_TIMER,
            PlayerControlButton.REWIND,
            PlayerControlButton.FAST_FORWARD,
            PlayerControlButton.SKIP_EPISODE,
        )
        val DEFAULT_SQUARE_2X2_BUTTONS = setOf(
            PlayerControlButton.REWIND,
            PlayerControlButton.FAST_FORWARD,
            PlayerControlButton.SKIP_EPISODE,
        )
        val DEFAULT_WIDGET_BUTTONS = DEFAULT_EXPANDED_4X2_BUTTONS
        const val MAX_BAR_4X1_EXTRA_BUTTONS = 2

        fun defaultButtonsFor(shape: WidgetShape): Set<PlayerControlButton> = when (shape) {
            WidgetShape.BAR_4X1 -> DEFAULT_BAR_4X1_BUTTONS
            WidgetShape.EXPANDED_4X2 -> DEFAULT_EXPANDED_4X2_BUTTONS
            WidgetShape.SQUARE_2X2 -> DEFAULT_SQUARE_2X2_BUTTONS
        }

        fun maxExtraButtonsFor(shape: WidgetShape): Int? =
            if (shape == WidgetShape.BAR_4X1) MAX_BAR_4X1_EXTRA_BUTTONS else null
    }
}
