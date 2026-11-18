package com.podlistener.ui.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.podlistener.data.opml.ImportState
import com.podlistener.data.opml.OpmlFeed

/** Lets the user pick which podcasts from an OPML file to subscribe to. Already-subscribed ones are skipped. */
@Composable
fun OpmlImportDialog(state: ImportState.Choosing, onImport: (List<OpmlFeed>) -> Unit, onDismiss: () -> Unit) {
    val choosable = remember(state) { state.feeds.filter { it.url !in state.subscribedUrls } }
    var selected by remember(state) { mutableStateOf(choosable.map { it.url }.toSet()) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Import podcasts") },
        text = {
            Column {
                Text(
                    "${state.feeds.size} in file" +
                        if (state.subscribedUrls.isNotEmpty() && choosable.size < state.feeds.size) {
                            " · ${state.feeds.size - choosable.size} already subscribed"
                        } else {
                            ""
                        },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    TextButton(
                        onClick = { selected = choosable.map { it.url }.toSet() },
                        enabled = choosable.isNotEmpty(),
                        modifier = Modifier.testTag("opml_select_all"),
                    ) { Text("Select all") }
                    TextButton(
                        onClick = { selected = emptySet() },
                        enabled = selected.isNotEmpty(),
                        modifier = Modifier.testTag("opml_select_none"),
                    ) { Text("Select none") }
                }
                HorizontalDivider()
                LazyColumn(Modifier.heightIn(max = 360.dp).testTag("opml_list")) {
                    items(state.feeds, key = { it.url }) { feed ->
                        val subscribed = feed.url in state.subscribedUrls
                        val checked = subscribed || feed.url in selected
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier
                                .fillMaxWidth()
                                .toggleable(
                                    value = checked,
                                    enabled = !subscribed,
                                    role = Role.Checkbox,
                                    onValueChange = { on -> selected = if (on) selected + feed.url else selected - feed.url },
                                )
                                .padding(vertical = 4.dp)
                                .testTag("opml_feed_${feed.url}"),
                        ) {
                            Checkbox(checked = checked, onCheckedChange = null, enabled = !subscribed)
                            Column(Modifier.padding(start = 8.dp)) {
                                Text(
                                    feed.title?.takeIf { it.isNotBlank() } ?: feed.url,
                                    style = MaterialTheme.typography.bodyMedium,
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                Text(
                                    if (subscribed) "Already subscribed" else feed.url,
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(
                onClick = { onImport(choosable.filter { it.url in selected }) },
                enabled = selected.isNotEmpty(),
                modifier = Modifier.testTag("opml_import_confirm"),
            ) { Text(if (selected.isEmpty()) "Import" else "Import ${selected.size}") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}
