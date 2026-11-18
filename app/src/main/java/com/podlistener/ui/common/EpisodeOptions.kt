package com.podlistener.ui.common

import androidx.compose.foundation.layout.Box
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag

data class MenuAction(val label: String, val onClick: () -> Unit)

/** The ⋮ button on an episode row. */
@Composable
fun EpisodeOptionsButton(actions: List<MenuAction>) {
    var open by remember { mutableStateOf(false) }
    EpisodeOptionsButton(actions, expanded = open, onExpandedChange = { open = it })
}

/** The ⋮ button with its menu state hoisted, so a long-press on the row can open the same menu. */
@Composable
fun EpisodeOptionsButton(actions: List<MenuAction>, expanded: Boolean, onExpandedChange: (Boolean) -> Unit) {
    Box {
        IconButton(onClick = { onExpandedChange(true) }) {
            Icon(Icons.Filled.MoreVert, contentDescription = "Episode options")
        }
        DropdownMenu(
            expanded = expanded,
            onDismissRequest = { onExpandedChange(false) },
            modifier = Modifier.testTag("episode_menu"),
        ) {
            actions.forEach { action ->
                DropdownMenuItem(
                    text = { Text(action.label) },
                    onClick = {
                        onExpandedChange(false)
                        action.onClick()
                    },
                )
            }
        }
    }
}
