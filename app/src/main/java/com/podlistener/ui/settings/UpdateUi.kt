package com.podlistener.ui.settings

import android.content.Intent
import android.net.Uri
import android.text.format.Formatter
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.podlistener.update.AppRelease
import com.podlistener.update.AppUpdater
import com.podlistener.update.ReleaseInfo
import com.podlistener.update.UpdateState

/** Subtitle of the "App updates" settings row. */
fun appUpdateSubtitle(state: UpdateState, currentVersion: String): String = when (state) {
    is UpdateState.Checking -> "Version $currentVersion · checking…"
    is UpdateState.Available -> "Version ${state.release.version} is available"
    is UpdateState.Downloading -> "Downloading version ${state.release.version}…"
    is UpdateState.Installing, is UpdateState.Confirm -> "Installing a new version…"
    is UpdateState.UpToDate -> "Version $currentVersion · up to date"
    else -> "Version $currentVersion · check GitHub for a new version"
}

/**
 * The update dialog: open while [AppUpdater.state] isn't idle. Shows what the check found, the
 * download, and failures, with a switch for the daily check. Hosted once, at the app's root.
 */
@Composable
fun AppUpdateDialog(updater: AppUpdater) {
    val state by updater.state.collectAsStateWithLifecycle()
    val autoCheck by updater.autoCheck.collectAsStateWithLifecycle()
    val context = LocalContext.current
    // Set when Install was tapped before PodListener was allowed to install apps.
    var askedForPermission by remember { mutableStateOf(false) }
    // The installer's confirmation screen opens from here, with the app in front (not from the background).
    fun openInstaller(confirm: Intent) {
        runCatching { context.startActivity(Intent(confirm).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
    }
    LaunchedEffect(state) {
        val confirmState = state as? UpdateState.Confirm ?: return@LaunchedEffect
        openInstaller(confirmState.confirm)
        // Once: rotating the phone or coming back to the app doesn't open it again.
        updater.confirmOpened(confirmState)
    }
    if (state is UpdateState.Idle) {
        askedForPermission = false
        return
    }

    fun install(release: AppRelease) {
        if (updater.canInstall()) {
            askedForPermission = false
            updater.install(release)
        } else {
            askedForPermission = true
            runCatching {
                context.startActivity(updater.installPermissionIntent().addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            }
        }
    }

    fun openReleasesPage() {
        runCatching {
            context.startActivity(
                Intent(Intent.ACTION_VIEW, Uri.parse(AppUpdater.RELEASES_PAGE_URL)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            )
        }
    }

    val current = state
    AlertDialog(
        onDismissRequest = {
            // Back or a tap outside doesn't give up an install by accident; Cancel does.
            if (state !is UpdateState.Installing && state !is UpdateState.Confirm) updater.dismiss()
        },
        modifier = Modifier.testTag("update_dialog"),
        title = {
            Text(
                when (current) {
                    is UpdateState.Available -> "PodListener ${current.release.version}"
                    is UpdateState.Downloading -> "Downloading ${current.release.version}"
                    is UpdateState.Installing -> "Installing ${current.release.version}"
                    is UpdateState.Confirm -> "Installing ${current.release.version}"
                    is UpdateState.Failed -> "Update failed"
                    else -> "App updates"
                },
            )
        },
        text = {
            Column {
                when (current) {
                    is UpdateState.Checking -> {
                        Text("Looking for a newer version on GitHub…")
                        Spacer(Modifier.height(12.dp))
                        LinearProgressIndicator(Modifier.fillMaxWidth())
                    }
                    is UpdateState.UpToDate -> Text(
                        "Version ${current.version} is the latest.",
                        modifier = Modifier.testTag("update_status"),
                    )
                    is UpdateState.Available, is UpdateState.Failed -> if (current is UpdateState.Failed) {
                        Text(current.message, modifier = Modifier.testTag("update_status"))
                    } else {
                        current as UpdateState.Available
                        val size = current.release.apkSize.takeIf { it > 0 }?.let { " (${Formatter.formatShortFileSize(context, it)})" } ?: ""
                        Text(
                            "You have version ${updater.currentVersion}. Install the new version$size from GitHub?",
                            modifier = Modifier.testTag("update_status"),
                        )
                        val notes = ReleaseInfo.plainNotes(current.release.notes)
                        if (notes.isNotEmpty()) {
                            Spacer(Modifier.height(12.dp))
                            Text(
                                notes,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier
                                    .heightIn(max = 240.dp)
                                    .verticalScroll(rememberScrollState())
                                    .testTag("update_notes"),
                            )
                        }
                        if (askedForPermission) {
                            Spacer(Modifier.height(12.dp))
                            Text(
                                "Allow PodListener to install apps, then tap Install again.",
                                color = MaterialTheme.colorScheme.error,
                                style = MaterialTheme.typography.bodySmall,
                            )
                        }
                    }
                    is UpdateState.Downloading -> {
                        Text(current.release.apkName)
                        Spacer(Modifier.height(12.dp))
                        val progress = current.progress
                        if (progress != null) {
                            LinearProgressIndicator(progress = { progress }, modifier = Modifier.fillMaxWidth().testTag("update_progress"))
                        } else {
                            LinearProgressIndicator(Modifier.fillMaxWidth().testTag("update_progress"))
                        }
                    }
                    is UpdateState.Installing -> Text(
                        if (current.confirm == null) {
                            "Handing the update to Android's installer…"
                        } else {
                            "Confirm the update in Android's installer. PodListener closes while it installs."
                        },
                    )
                    is UpdateState.Confirm -> Text("Opening Android's installer…")
                    UpdateState.Idle -> Unit
                }
                if (askedForPermission && current is UpdateState.Failed && current.release != null) {
                    Spacer(Modifier.height(12.dp))
                    Text(
                        "Allow PodListener to install apps, then tap Try again.",
                        color = MaterialTheme.colorScheme.error,
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
                if (current is UpdateState.Checking || current is UpdateState.UpToDate || current is UpdateState.Available) {
                    Spacer(Modifier.height(8.dp))
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier
                            .fillMaxWidth()
                            .toggleable(value = autoCheck, role = Role.Switch, onValueChange = updater::setAutoCheck)
                            .testTag("update_auto_check"),
                    ) {
                        Text("Check once a day", style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
                        Spacer(Modifier.width(12.dp))
                        Switch(checked = autoCheck, onCheckedChange = null)
                    }
                }
            }
        },
        confirmButton = {
            when (current) {
                is UpdateState.Available -> TextButton(onClick = { install(current.release) }, modifier = Modifier.testTag("update_install")) {
                    Text("Install")
                }
                is UpdateState.Installing -> current.confirm?.let { confirm ->
                    TextButton(onClick = { openInstaller(confirm) }) { Text("Open installer") }
                }
                is UpdateState.Confirm -> Unit
                is UpdateState.Failed -> TextButton(
                    onClick = { current.release?.let { install(it) } ?: updater.check() },
                    modifier = Modifier.testTag("update_retry"),
                ) { Text("Try again") }
                is UpdateState.Checking, is UpdateState.Downloading -> TextButton(onClick = updater::dismiss, modifier = Modifier.testTag("update_cancel")) {
                    Text("Cancel")
                }
                else -> TextButton(onClick = updater::dismiss, modifier = Modifier.testTag("update_ok")) { Text("OK") }
            }
        },
        dismissButton = {
            when (current) {
                is UpdateState.Available -> TextButton(onClick = updater::dismiss, modifier = Modifier.testTag("update_later")) {
                    Text("Later")
                }
                is UpdateState.Failed -> Row {
                    TextButton(onClick = ::openReleasesPage) { Text("Releases page") }
                    TextButton(onClick = updater::dismiss) { Text("Close") }
                }
                is UpdateState.Installing, is UpdateState.Confirm -> TextButton(onClick = updater::dismiss) { Text("Cancel") }
                else -> Unit
            }
        },
    )
}
