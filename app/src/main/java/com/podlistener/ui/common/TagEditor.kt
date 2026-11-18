package com.podlistener.ui.common

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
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
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import com.podlistener.data.TagRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

data class TagEditorState(
    val feedId: Long,
    val feedTitle: String,
    val allTags: List<String>,
    val selected: List<String>,
)

/** View-model helper behind the "Edit tags" dialog. */
@OptIn(ExperimentalCoroutinesApi::class)
class TagEditor(private val scope: CoroutineScope, private val repository: TagRepository) {
    private val target = MutableStateFlow<Pair<Long, String>?>(null)

    val state: StateFlow<TagEditorState?> = target.flatMapLatest { t ->
        if (t == null) {
            flowOf(null)
        } else {
            combine(repository.observeTags(), repository.observeTagNames(t.first)) { all, mine ->
                TagEditorState(t.first, t.second, all.map { it.name }, mine)
            }
        }
    }.stateIn(scope, SharingStarted.Eagerly, null)

    fun open(feedId: Long, feedTitle: String) {
        target.value = feedId to feedTitle
    }

    fun close() {
        target.value = null
    }

    fun save(names: Collection<String>) {
        val feedId = target.value?.first ?: return
        target.value = null
        scope.launch { repository.setTags(feedId, names) }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun EditTagsDialog(state: TagEditorState, onSave: (Set<String>) -> Unit, onDismiss: () -> Unit) {
    // Edited locally; saved in one go.
    var selected by remember(state.feedId) { mutableStateOf(state.selected.toSet()) }
    var known by remember(state.feedId) { mutableStateOf(state.allTags) }
    var newTag by remember(state.feedId) { mutableStateOf("") }

    fun addNewTag() {
        val name = TagRepository.normalize(listOf(newTag)).firstOrNull() ?: return
        val existing = known.firstOrNull { it.equals(name, ignoreCase = true) }
        if (existing == null) known = known + name
        selected = selected + (existing ?: name)
        newTag = ""
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Tags for ${state.feedTitle}") },
        text = {
            Column {
                if (known.isNotEmpty()) {
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        known.forEach { tag ->
                            FilterChip(
                                selected = tag in selected,
                                onClick = { selected = if (tag in selected) selected - tag else selected + tag },
                                label = { Text(tag) },
                                modifier = Modifier.testTag("tag_choice_$tag"),
                            )
                        }
                    }
                    Spacer(Modifier.height(8.dp))
                } else {
                    Text(
                        "Tags group your podcasts, e.g. \"News\" or \"Commute\".",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Spacer(Modifier.height(8.dp))
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    OutlinedTextField(
                        value = newTag,
                        onValueChange = { newTag = it },
                        label = { Text("New tag") },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                        keyboardActions = KeyboardActions(onDone = { addNewTag() }),
                        modifier = Modifier.weight(1f).testTag("new_tag_field"),
                    )
                    TextButton(onClick = { addNewTag() }, enabled = newTag.isNotBlank()) { Text("Add") }
                }
            }
        },
        confirmButton = { TextButton(onClick = { onSave(selected) }) { Text("Save") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
        modifier = Modifier.fillMaxWidth(),
    )
}
