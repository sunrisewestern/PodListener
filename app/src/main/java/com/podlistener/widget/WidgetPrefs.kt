package com.podlistener.widget

import android.content.Context
import com.podlistener.settings.PlayerControlButton

data class WidgetConfig(
    val buttons: Set<PlayerControlButton> = WidgetPrefs.DEFAULT_WIDGET_BUTTONS,
    val opacityPercent: Int = 80,
    val useCoverBackground: Boolean = false,
)

/** Per-widget configuration, persisted in SharedPreferences keyed by appWidgetId. */
class WidgetPrefs(
    context: Context,
    name: String = "widget_prefs",
) {
    private val prefs = context.getSharedPreferences(name, Context.MODE_PRIVATE)

    fun get(appWidgetId: Int): WidgetConfig {
        val btnKey = buttonsKey(appWidgetId)
        val buttons = if (!prefs.contains(btnKey)) {
            DEFAULT_WIDGET_BUTTONS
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
        )
    }

    fun set(appWidgetId: Int, config: WidgetConfig) {
        prefs.edit()
            .putString(buttonsKey(appWidgetId), config.buttons.joinToString(",") { it.name })
            .putInt(opacityKey(appWidgetId), config.opacityPercent.coerceIn(0, 100))
            .putBoolean(coverKey(appWidgetId), config.useCoverBackground)
            .apply()
    }

    fun delete(appWidgetId: Int) {
        prefs.edit()
            .remove(buttonsKey(appWidgetId))
            .remove(opacityKey(appWidgetId))
            .remove(coverKey(appWidgetId))
            .apply()
    }

    private fun buttonsKey(appWidgetId: Int) = "widget_${appWidgetId}_buttons"
    private fun opacityKey(appWidgetId: Int) = "widget_${appWidgetId}_opacity"
    private fun coverKey(appWidgetId: Int) = "widget_${appWidgetId}_cover"

    companion object {
        val DEFAULT_WIDGET_BUTTONS = setOf(
            PlayerControlButton.REWIND,
            PlayerControlButton.FAST_FORWARD,
            PlayerControlButton.SKIP_EPISODE,
            PlayerControlButton.SLEEP_TIMER,
        )
    }
}
