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

/**
 * [feedIds] are the podcasts being edited (one, or a multi-selection); [selected] are the tags
 * they all share. [feedTitle] names them in the dialog title.
 */
data class TagEditorState(
    val feedIds: List<Long>,
    val feedTitle: String,
    val allTags: List<String>,
    val selected: List<String>,
) {
    val feedId: Long get() = feedIds.first()
}

/** View-model helper behind the "Edit tags" dialog, for one podcast or several. */
@OptIn(ExperimentalCoroutinesApi::class)
class TagEditor(private val scope: CoroutineScope, private val repository: TagRepository) {
    private val target = MutableStateFlow<Pair<List<Long>, String>?>(null)

    val state: StateFlow<TagEditorState?> = target.flatMapLatest { t ->
        if (t == null) {
            flowOf(null)
        } else {
            // The dialog edits what it first showed; later changes (an import) mustn't count as unticked.
            var shown: List<String>? = null
            val perFeed = t.first.map { repository.observeTagNames(it) }
            combine(listOf(repository.observeTags()) + perFeed) { values ->
                @Suppress("UNCHECKED_CAST")
                val all = (values[0] as List<com.podlistener.data.db.TagEntity>).map { it.name }
                val shared = values.drop(1)
                    .map { (it as List<String>).toSet() }
                    .reduceOrNull { a, b -> a intersect b }
                    .orEmpty()
                val selected = shown ?: all.filter { it in shared }.also { shown = it }
                TagEditorState(t.first, t.second, all, selected)
            }
        }
    }.stateIn(scope, SharingStarted.Eagerly, null)

    fun open(feedId: Long, feedTitle: String) = openMany(listOf(feedId), feedTitle)

    fun openMany(feedIds: List<Long>, title: String) {
        if (feedIds.isNotEmpty()) target.value = feedIds to title
    }

    fun close() {
        target.value = null
    }

    /**
     * One podcast: its tags become [names]. Several: tags ticked are added to all of them, shared
     * tags unticked are removed from all; other tags each podcast has are kept.
     */
    fun save(names: Collection<String>) {
        val current = state.value ?: return
        target.value = null
        scope.launch {
            if (current.feedIds.size == 1) {
                repository.setTags(current.feedId, names)
            } else {
                val wanted = TagRepository.normalize(names)
                val removed = current.selected.filter { old -> wanted.none { it.equals(old, ignoreCase = true) } }
                repository.updateTags(current.feedIds, add = wanted, remove = removed)
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun EditTagsDialog(state: TagEditorState, onSave: (Set<String>) -> Unit, onDismiss: () -> Unit) {
    // Edited locally; saved in one go.
    var selected by remember(state.feedIds) { mutableStateOf(state.selected.toSet()) }
    var known by remember(state.feedIds) { mutableStateOf(state.allTags) }
    var newTag by remember(state.feedIds) { mutableStateOf("") }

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
