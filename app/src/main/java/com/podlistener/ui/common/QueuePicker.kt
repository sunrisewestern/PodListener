package com.podlistener.ui.common

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import com.podlistener.data.QueueRepository
import com.podlistener.data.db.QueueEntity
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

data class QueuePickerState(
    val episodeId: Long,
    val queues: List<QueueEntity>,
    val memberOf: Set<Long>,
)

/** View-model helper behind the "Add to queue…" dialog: which episode, and live queue membership. */
@OptIn(ExperimentalCoroutinesApi::class)
class QueuePicker(private val scope: CoroutineScope, private val repository: QueueRepository) {
    private val target = MutableStateFlow<Long?>(null)

    val state: StateFlow<QueuePickerState?> = target.flatMapLatest { id ->
        if (id == null) {
            flowOf(null)
        } else {
            combine(repository.observeQueues(), repository.observeMembership(id)) { queues, member ->
                QueuePickerState(id, queues, member.toSet())
            }
        }
    }.stateIn(scope, SharingStarted.Eagerly, null)

    fun open(episodeId: Long) {
        target.value = episodeId
    }

    fun close() {
        target.value = null
    }

    fun toggle(queueId: Long, member: Boolean) {
        val episodeId = target.value ?: return
        scope.launch { repository.setMembership(queueId, episodeId, member) }
    }
}

@Composable
fun AddToQueueDialog(state: QueuePickerState, onToggle: (Long, Boolean) -> Unit, onDismiss: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Add to queue") },
        text = {
            Column {
                state.queues.forEach { queue ->
                    val checked = queue.id in state.memberOf
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { onToggle(queue.id, !checked) }
                            .padding(vertical = 4.dp)
                            .testTag("queue_choice_${queue.id}"),
                    ) {
                        Checkbox(checked = checked, onCheckedChange = { onToggle(queue.id, it) })
                        Text(queue.name)
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("Done") } },
    )
}
