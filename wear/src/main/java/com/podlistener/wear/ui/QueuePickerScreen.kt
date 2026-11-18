package com.podlistener.wear.ui

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.wear.compose.foundation.lazy.TransformingLazyColumn
import androidx.wear.compose.foundation.lazy.items
import androidx.wear.compose.foundation.lazy.rememberTransformingLazyColumnState
import androidx.wear.compose.material3.ListHeader
import androidx.wear.compose.material3.RadioButton
import androidx.wear.compose.material3.ScreenScaffold
import androidx.wear.compose.material3.Text

@Composable
fun QueuePickerScreen(state: WatchUiState, onPick: (Long) -> Unit) {
    val listState = rememberTransformingLazyColumnState()
    ScreenScaffold(scrollState = listState) { contentPadding ->
        TransformingLazyColumn(state = listState, contentPadding = contentPadding) {
            item { ListHeader { Text("Queues") } }
            items(state.queues, key = { it.id }) { q ->
                RadioButton(
                    selected = q.id == state.activeQueue?.id,
                    onSelect = { onPick(q.id) },
                    label = { Text(q.name) },
                    secondaryLabel = { Text(if (q.size == 1) "1 episode" else "${q.size} episodes") },
                    modifier = Modifier.fillMaxWidth().testTag("queue_option_${q.id}"),
                )
            }
        }
    }
}
