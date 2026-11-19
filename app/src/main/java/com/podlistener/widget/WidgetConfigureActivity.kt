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
        val initial = container.widgetPrefs.get(appWidgetId)
        setContent {
            PodListenerTheme {
                WidgetConfigureScreen(
                    initial = initial,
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
) {
    var buttons by remember(initial) { mutableStateOf(initial.buttons) }
    var opacityPercent by remember(initial) { mutableStateOf(initial.opacityPercent) }
    var useCoverBackground by remember(initial) { mutableStateOf(initial.useCoverBackground) }
    var opacityMenuOpen by remember { mutableStateOf(false) }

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
                        onClick = { onSave(WidgetConfig(buttons, opacityPercent, useCoverBackground)) },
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
                "Play/pause is always shown. Order: sleep timer, speed, rewind, play/pause, fast-forward, skip.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
            )
            PlayerControlButton.entries.forEach { button ->
                val checked = button in buttons
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier
                        .fillMaxWidth()
                        .toggleable(
                            value = checked,
                            role = Role.Checkbox,
                            onValueChange = { on ->
                                buttons = if (on) buttons + button else buttons - button
                            },
                        )
                        .padding(horizontal = 16.dp, vertical = 8.dp)
                        .testTag("widget_cfg_btn_${button.name}"),
                ) {
                    Checkbox(checked = checked, onCheckedChange = null)
                    Spacer(Modifier.width(12.dp))
                    Text(button.label, style = MaterialTheme.typography.bodyLarge)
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
        }
    }
}
