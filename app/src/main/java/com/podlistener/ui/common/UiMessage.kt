package com.podlistener.ui.common

import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.launch

/** A snackbar message, optionally with an action such as "Undo". */
data class UiMessage(val text: String, val actionLabel: String? = null, val onAction: (() -> Unit)? = null) {
    companion object {
        fun undo(text: String, onUndo: () -> Unit) = UiMessage(text, "Undo", onUndo)
    }
}

/**
 * Shows [messages] in [host]. A new message replaces the one on screen, so a run of removals
 * always offers "Undo" for the latest one straight away.
 */
@Composable
fun CollectMessages(messages: Flow<UiMessage>, host: SnackbarHostState) {
    LaunchedEffect(messages, host) {
        var showing: kotlinx.coroutines.Job? = null
        messages.collect { message ->
            showing?.cancel() // cancelling showSnackbar dismisses it
            host.currentSnackbarData?.dismiss()
            showing = launch {
                val result = host.showSnackbar(
                    message = message.text,
                    actionLabel = message.actionLabel,
                    duration = if (message.actionLabel != null) SnackbarDuration.Long else SnackbarDuration.Short,
                )
                if (result == SnackbarResult.ActionPerformed) message.onAction?.invoke()
            }
        }
    }
}
