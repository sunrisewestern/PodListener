package com.podlistener.widget

import android.appwidget.AppWidgetManager
import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.Checkbox
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import com.podlistener.PodListenerApp
import com.podlistener.settings.AppSettings
import com.podlistener.settings.PlayerControlButton
import com.podlistener.ui.theme.PodListenerTheme
import com.podlistener.ui.theme.isDark

/** Configuration screen opened when long-pressing a home-screen widget and choosing Settings. */
class WidgetConfigureActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        val appWidgetId = intent.getIntExtra(
            AppWidgetManager.EXTRA_APPWIDGET_ID,
            AppWidgetManager.INVALID_APPWIDGET_ID,
        )
        setResult(RESULT_CANCELED, Intent().putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, appWidgetId))
        if (appWidgetId == AppWidgetManager.INVALID_APPWIDGET_ID) {
            finish()
            return
        }
        val container = (application as PodListenerApp).container
        val shape = PodListenerWidget.defaultShapeForProvider(
            AppWidgetManager.getInstance(this).getAppWidgetInfo(appWidgetId)?.provider?.className,
        )
        val initial = container.widgetPrefs.get(appWidgetId, shape)
        setContent {
            PodListenerTheme(darkTheme = container.settings.current.themeMode.isDark()) {
                WidgetConfigureScreen(
                    initial = initial,
                    shape = shape,
                    onSave = { config ->
                        container.widgetPrefs.set(appWidgetId, config)
                        PodListenerWidget.updateWidget(this, appWidgetId)
                        setResult(RESULT_OK, Intent().putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, appWidgetId))
                        finish()
                    },
                    onCancel = { finish() },
                )
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun WidgetConfigureScreen(
    initial: WidgetConfig,
    onSave: (WidgetConfig) -> Unit,
    onCancel: () -> Unit,
    shape: WidgetShape = WidgetShape.EXPANDED_4X2,
) {
    var buttons by remember(initial) { mutableStateOf(initial.buttons) }
    var opacityPercent by remember(initial) { mutableStateOf(initial.opacityPercent) }
    var useCoverBackground by remember(initial) { mutableStateOf(initial.useCoverBackground) }
    var backgroundEffect by remember(initial) { mutableStateOf(initial.backgroundEffect) }
    var opacityMenuOpen by remember { mutableStateOf(false) }
    var effectMenuOpen by remember { mutableStateOf(false) }
    val maxButtons = WidgetPrefs.maxExtraButtonsFor(shape)

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("Widget settings") },
                navigationIcon = {
                    IconButton(onClick = onCancel) {
                        Icon(Icons.Filled.Close, contentDescription = "Cancel")
                    }
                },
                actions = {
                    TextButton(
                        onClick = { onSave(WidgetConfig(buttons, opacityPercent, useCoverBackground, backgroundEffect)) },
                        modifier = Modifier.testTag("widget_cfg_save"),
                    ) {
                        Text("Save")
                    }
                },
            )
        },
    ) { padding ->
        Column(
            Modifier
                .fillMaxSize()
                .padding(padding)
                .verticalScroll(rememberScrollState()),
        ) {
            Text(
                "Control buttons",
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.primary,
                modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 20.dp, bottom = 4.dp),
            )
            Text(
                when (shape) {
                    WidgetShape.BAR_4X1 ->
                        "Play/pause is always shown. Choose up to $maxButtons buttons alongside it in the compact bar."
                    WidgetShape.EXPANDED_4X2 ->
                        "Play/pause is always shown. Order: sleep timer, metronome, speed, rewind, play/pause, fast-forward, skip."
                    WidgetShape.SQUARE_2X2 ->
                        "Play/pause is always shown. Rewind and fast-forward appear on the main row; sleep, metronome, speed, and skip appear below."
                },
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
            )
            PlayerControlButton.entries.forEach { button ->
                val checked = button in buttons
                val canToggle = checked || maxButtons == null || buttons.size < maxButtons
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier
                        .fillMaxWidth()
                        .toggleable(
                            value = checked,
                            enabled = canToggle,
                            role = Role.Checkbox,
                            onValueChange = { on ->
                                buttons = if (on) {
                                    if (maxButtons == null || buttons.size < maxButtons) buttons + button else buttons
                                } else {
                                    buttons - button
                                }
                            },
                        )
                        .padding(horizontal = 16.dp, vertical = 8.dp)
                        .testTag("widget_cfg_btn_${button.name}"),
                ) {
                    Checkbox(checked = checked, enabled = canToggle, onCheckedChange = null)
                    Spacer(Modifier.width(12.dp))
                    Text(
                        button.label,
                        style = MaterialTheme.typography.bodyLarge,
                        color = if (canToggle) {
                            MaterialTheme.colorScheme.onSurface
                        } else {
                            MaterialTheme.colorScheme.onSurface.copy(alpha = 0.38f)
                        },
                    )
                }
            }

            Text(
                "Appearance",
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.primary,
                modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 20.dp, bottom = 4.dp),
            )
            Box {
                Column(
                    Modifier
                        .fillMaxWidth()
                        .clickable { opacityMenuOpen = true }
                        .padding(horizontal = 16.dp, vertical = 12.dp)
                        .testTag("widget_cfg_opacity"),
                ) {
                    Text("Widget opacity", style = MaterialTheme.typography.bodyLarge)
                    Text("$opacityPercent%", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                DropdownMenu(expanded = opacityMenuOpen, onDismissRequest = { opacityMenuOpen = false }) {
                    AppSettings.WIDGET_OPACITY_CHOICES.forEach { pct ->
                        DropdownMenuItem(
                            text = { Text("$pct%") },
                            onClick = {
                                opacityMenuOpen = false
                                opacityPercent = pct
                            },
                            modifier = Modifier.testTag("widget_cfg_opacity_$pct"),
                        )
                    }
                }
            }
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier
                    .fillMaxWidth()
                    .toggleable(
                        value = useCoverBackground,
                        role = Role.Switch,
                        onValueChange = { useCoverBackground = it },
                    )
                    .padding(horizontal = 16.dp, vertical = 12.dp)
                    .testTag("widget_cfg_cover_bg"),
            ) {
                Text("Use episode cover as widget background", style = MaterialTheme.typography.bodyLarge, modifier = Modifier.weight(1f))
                Spacer(Modifier.width(12.dp))
                Switch(checked = useCoverBackground, onCheckedChange = null)
            }
            Box {
                Column(
                    Modifier
                        .fillMaxWidth()
                        .clickable { effectMenuOpen = true }
                        .padding(horizontal = 16.dp, vertical = 12.dp)
                        .testTag("widget_cfg_effect"),
                ) {
                    Text("Background effect", style = MaterialTheme.typography.bodyLarge)
                    Text(
                        backgroundEffect.label + " · " + effectHint(backgroundEffect, useCoverBackground),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                DropdownMenu(expanded = effectMenuOpen, onDismissRequest = { effectMenuOpen = false }) {
                    WidgetBackgroundEffect.entries.forEach { effect ->
                        DropdownMenuItem(
                            text = { Text(effect.label) },
                            onClick = {
                                effectMenuOpen = false
                                backgroundEffect = effect
                            },
                            modifier = Modifier.testTag("widget_cfg_effect_${effect.name}"),
                        )
                    }
                }
            }
        }
    }
}

private fun effectHint(effect: WidgetBackgroundEffect, coverBackground: Boolean): String = when (effect) {
    WidgetBackgroundEffect.NONE -> "Standard dark background"
    WidgetBackgroundEffect.FROSTED ->
        if (coverBackground) "Blurred cover with a light glass tint" else "Translucent glass that lets the wallpaper show through"
    WidgetBackgroundEffect.WALLPAPER ->
        if (coverBackground) "Cover tinted with your wallpaper's colors" else "Background takes your wallpaper's colors"
    WidgetBackgroundEffect.MONOCHROME ->
        if (coverBackground) "Black-and-white cover" else "Neutral gray background"
}
