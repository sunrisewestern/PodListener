package com.podlistener.ui.settings

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.podlistener.data.backup.AutoBackupDestination
import com.podlistener.data.backup.BackupKind
import com.podlistener.data.backup.WebDavClient
import com.podlistener.data.backup.WebDavSettings
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

internal val PASSWORD_KEYBOARD = KeyboardOptions(
    keyboardType = KeyboardType.Password,
    autoCorrectEnabled = false,
)

@Composable
internal fun SegmentedSwitcher(
    selectedIndex: Int,
    options: List<String>,
    tags: List<String> = emptyList(),
    onSelect: (Int) -> Unit,
    modifier: Modifier = Modifier,
) {
    Surface(
        shape = RoundedCornerShape(12.dp),
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        modifier = modifier.fillMaxWidth(),
    ) {
        Row(
            modifier = Modifier.padding(3.dp),
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            options.forEachIndexed { index, title ->
                val selected = index == selectedIndex
                val tag = tags.getOrNull(index)
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .clip(RoundedCornerShape(9.dp))
                        .background(if (selected) MaterialTheme.colorScheme.primary else Color.Transparent)
                        .clickable { onSelect(index) }
                        .then(if (tag != null) Modifier.testTag(tag) else Modifier)
                        .padding(vertical = 8.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = title,
                        style = MaterialTheme.typography.labelLarge,
                        color = if (selected) MaterialTheme.colorScheme.onPrimary else MaterialTheme.colorScheme.onSurfaceVariant,
                        fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
                    )
                }
            }
        }
    }
}

@Composable
internal fun <T> DropdownPicker(
    label: String,
    selected: T,
    options: List<T>,
    display: (T) -> String,
    onSelect: (T) -> Unit,
    modifier: Modifier = Modifier,
    tag: String = "",
) {
    var open by remember { mutableStateOf(false) }
    Column(modifier) {
        if (label.isNotBlank()) {
            Text(
                label,
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(bottom = 4.dp),
            )
        }
        Box {
            Surface(
                onClick = { open = true },
                shape = RoundedCornerShape(12.dp),
                color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f),
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                modifier = Modifier.fillMaxWidth().then(if (tag.isNotEmpty()) Modifier.testTag(tag) else Modifier),
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        display(selected),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                    Text(
                        "▾",
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        fontSize = 14.sp,
                        modifier = Modifier.padding(start = 8.dp),
                    )
                }
            }
            DropdownMenu(
                expanded = open,
                onDismissRequest = { open = false },
                modifier = Modifier.heightIn(max = 420.dp),
            ) {
                options.forEach { option ->
                    val isSelected = option == selected
                    DropdownMenuItem(
                        text = {
                            Text(
                                display(option),
                                fontWeight = if (isSelected) FontWeight.SemiBold else FontWeight.Normal,
                                color = if (isSelected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface,
                            )
                        },
                        onClick = {
                            open = false
                            onSelect(option)
                        },
                    )
                }
            }
        }
    }
}

/** Manual backup and restore section (local file or WebDAV) for settings and podcast database. */
@Composable
fun BackupSection(
    vm: BackupViewModel,
    autoVm: AutoBackupViewModel,
) {
    val state by vm.state.collectAsStateWithLifecycle()
    var toWebDav by rememberSaveable { mutableStateOf(false) }
    var asking by remember { mutableStateOf<BackupKind?>(null) }
    var pendingKind by remember { mutableStateOf<BackupKind?>(null) }
    var pendingPassword by remember { mutableStateOf<CharArray?>(null) }

    val saveFile = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/octet-stream")) { uri ->
        val kind = pendingKind
        if (uri != null && kind != null) vm.backupToUri(kind, pendingPassword, uri)
        pendingKind = null
        pendingPassword = null
    }
    val openFile = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { vm.pickLocal(it) }

    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        SegmentedSwitcher(
            selectedIndex = if (toWebDav) 1 else 0,
            options = listOf("File on this phone", "WebDAV"),
            tags = listOf("backup_dest_local", "backup_dest_webdav"),
            onSelect = { toWebDav = it == 1 },
        )
        if (toWebDav) {
            WebDavForm(state.webdav, busy = state.busy, onSave = vm::saveWebDav)
        }
        AutoBackupDestinationRow(
            dest = if (toWebDav) AutoBackupDestination.WEBDAV else AutoBackupDestination.LOCAL,
            webDavReady = state.webdav.isSet,
            vm = autoVm,
        )
        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))
        val ready = !state.busy && (!toWebDav || state.webdav.isSet)

        BackupRow(
            title = "App settings",
            subtitle = "Playback, queue, swipe, sleep timer, notification controls and WebDAV config.",
            enabled = ready,
            buttonTag = "backup_settings_button",
            onBackup = { asking = BackupKind.SETTINGS },
        )
        BackupRow(
            title = "Podcast database",
            subtitle = "Podcasts, tags, episodes, playback state and queues (downloads aren't included).",
            enabled = ready,
            buttonTag = "backup_db_button",
            onBackup = { asking = BackupKind.DATABASE },
        )
        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text("Restore from a backup", style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.SemiBold)
                Text(
                    "Settings or database – the file says which. You'll preview it before anything is replaced.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Spacer(Modifier.width(8.dp))
            OutlinedButton(
                onClick = { if (toWebDav) vm.listRemote() else openFile.launch(arrayOf("*/*")) },
                enabled = ready,
                shape = RoundedCornerShape(10.dp),
                modifier = Modifier.testTag("backup_restore_button"),
            ) {
                Text(if (toWebDav) "Browse" else "Choose file")
            }
        }
        state.progress?.let {
            Text(
                it,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.primary,
                modifier = Modifier.testTag("backup_progress"),
            )
        }
        state.message?.takeIf { it.isNotBlank() }?.let { msg ->
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    msg,
                    style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier.weight(1f).testTag("backup_message"),
                )
                TextButton(onClick = vm::dismissMessage) { Text("OK") }
            }
        }
    }

    asking?.let { kind ->
        BackupPasswordDialog(
            kind = kind,
            hasWebDavPassword = state.webdav.password.isNotEmpty(),
            onDismiss = { asking = null },
            onConfirm = { password ->
                asking = null
                if (toWebDav) {
                    vm.backupToWebDav(kind, password)
                } else {
                    pendingKind = kind
                    pendingPassword = password
                    saveFile.launch(vm.fileName(kind, password != null))
                }
            },
        )
    }
    state.remote?.let { files ->
        AlertDialog(
            onDismissRequest = vm::closeRemote,
            title = { Text("Backups on WebDAV") },
            text = {
                LazyColumn(Modifier.heightIn(max = 420.dp).testTag("webdav_backups_dialog")) {
                    items(files, key = { it.name }) { f ->
                        Column(
                            Modifier
                                .fillMaxWidth()
                                .clickable { vm.pickRemote(f) }
                                .padding(vertical = 8.dp),
                        ) {
                            Text(f.name, style = MaterialTheme.typography.bodyMedium)
                            Text(
                                listOfNotNull(
                                    f.modifiedEpochMs?.let {
                                        Instant.ofEpochMilli(it).atZone(ZoneId.systemDefault())
                                            .format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm"))
                                    },
                                    f.sizeBytes?.let {
                                        if (it > 1 shl 20) "%.1f MB".format(it / 1048576.0) else "%.0f KB".format(it / 1024.0)
                                    },
                                ).joinToString(" · "),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }
            },
            confirmButton = { TextButton(onClick = vm::closeRemote) { Text("Close") } },
        )
    }
    state.pending?.let { BackupRestoreDialog(vm, it) }
}

@Composable
private fun BackupRow(
    title: String,
    subtitle: String,
    enabled: Boolean,
    buttonTag: String,
    onBackup: () -> Unit,
) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.SemiBold)
            Text(subtitle, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Spacer(Modifier.width(8.dp))
        Button(
            onClick = onBackup,
            enabled = enabled,
            shape = RoundedCornerShape(10.dp),
            modifier = Modifier.testTag(buttonTag),
        ) {
            Text("Back up")
        }
    }
}

@Composable
internal fun WebDavForm(saved: WebDavSettings, busy: Boolean, onSave: (WebDavSettings) -> Unit) {
    var url by rememberSaveable(saved.url) { mutableStateOf(saved.url) }
    var user by rememberSaveable(saved.user) { mutableStateOf(saved.user) }
    var password by rememberSaveable(saved.password) { mutableStateOf(saved.password) }
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        OutlinedTextField(
            value = url,
            onValueChange = { url = it },
            label = { Text("Folder URL") },
            placeholder = { Text("https://dav.jianguoyun.com/dav/") },
            supportingText = {
                Text("Backups go in a “${WebDavClient.APP_FOLDER}” folder here, created automatically.")
            },
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, autoCorrectEnabled = false),
            singleLine = true,
            shape = RoundedCornerShape(12.dp),
            modifier = Modifier.fillMaxWidth().testTag("webdav_url_field"),
        )
        OutlinedTextField(
            value = user,
            onValueChange = { user = it },
            label = { Text("Username") },
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Email, autoCorrectEnabled = false),
            singleLine = true,
            shape = RoundedCornerShape(12.dp),
            modifier = Modifier.fillMaxWidth().testTag("webdav_user_field"),
        )
        OutlinedTextField(
            value = password,
            onValueChange = { password = it },
            label = { Text("Password / app password") },
            visualTransformation = PasswordVisualTransformation(),
            keyboardOptions = PASSWORD_KEYBOARD,
            singleLine = true,
            shape = RoundedCornerShape(12.dp),
            modifier = Modifier.fillMaxWidth().testTag("webdav_password_field"),
        )
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                if (saved.isSet) "Saved: ${WebDavClient.appFolderUrl(saved.url)}" else "Not set up yet",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.weight(1f),
                maxLines = 2,
            )
            OutlinedButton(
                onClick = { onSave(WebDavSettings(url.trim(), user.trim(), password)) },
                enabled = !busy && url.trim().startsWith("http"),
                shape = RoundedCornerShape(10.dp),
                modifier = Modifier.testTag("webdav_save_button"),
            ) {
                Text("Test & save")
            }
        }
    }
}

@Composable
private fun BackupPasswordDialog(
    kind: BackupKind,
    hasWebDavPassword: Boolean,
    onDismiss: () -> Unit,
    onConfirm: (CharArray?) -> Unit,
) {
    var encrypt by remember(kind, hasWebDavPassword) {
        mutableStateOf(kind == BackupKind.SETTINGS && hasWebDavPassword)
    }
    var pw by remember { mutableStateOf("") }
    var pw2 by remember { mutableStateOf("") }
    val valid = !encrypt || (pw.length >= 6 && pw == pw2)
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Back up ${kind.label.lowercase()}") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    when (kind) {
                        BackupKind.SETTINGS -> if (hasWebDavPassword) {
                            "Encrypting includes your WebDAV password. Without a password, the WebDAV password is omitted for safety."
                        } else {
                            "Optionally encrypt this settings archive with a password."
                        }
                        BackupKind.DATABASE -> "Optionally encrypt your podcast database archive if the file leaves this phone."
                    },
                    style = MaterialTheme.typography.bodySmall,
                )
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier
                        .fillMaxWidth()
                        .toggleable(value = encrypt, role = Role.Checkbox, onValueChange = { encrypt = it })
                        .testTag("backup_encrypt_checkbox"),
                ) {
                    Checkbox(checked = encrypt, onCheckedChange = null)
                    Text("Encrypt with a password", style = MaterialTheme.typography.bodyMedium)
                }
                if (encrypt) {
                    OutlinedTextField(
                        value = pw,
                        onValueChange = { pw = it },
                        label = { Text("Password (6+ characters)") },
                        visualTransformation = PasswordVisualTransformation(),
                        keyboardOptions = PASSWORD_KEYBOARD,
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth().testTag("backup_password_field"),
                    )
                    OutlinedTextField(
                        value = pw2,
                        onValueChange = { pw2 = it },
                        label = { Text("Repeat password") },
                        isError = pw2.isNotEmpty() && pw2 != pw,
                        visualTransformation = PasswordVisualTransformation(),
                        keyboardOptions = PASSWORD_KEYBOARD,
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth().testTag("backup_password_repeat_field"),
                    )
                }
            }
        },
        confirmButton = {
            Button(
                onClick = { onConfirm(if (encrypt) pw.toCharArray() else null) },
                enabled = valid,
                modifier = Modifier.testTag("backup_password_confirm"),
            ) {
                Text("Back up")
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

@Composable
private fun BackupRestoreDialog(vm: BackupViewModel, p: PendingRestore) {
    var pw by remember(p.file) { mutableStateOf("") }
    var wipe by remember(p.file) { mutableStateOf(false) }
    val opened = p.opened
    val state by vm.state.collectAsStateWithLifecycle()
    AlertDialog(
        onDismissRequest = vm::cancelRestore,
        title = {
            Text(
                if (opened == null) "Unlock backup" else "Restore ${opened.manifest.kind.label.lowercase()}?",
            )
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (opened == null) {
                    Text("${p.sourceName} is password-protected.", style = MaterialTheme.typography.bodySmall)
                    OutlinedTextField(
                        value = pw,
                        onValueChange = { pw = it },
                        label = { Text("Backup password") },
                        isError = p.error != null,
                        supportingText = p.error?.let { { Text(it) } },
                        visualTransformation = PasswordVisualTransformation(),
                        keyboardOptions = PASSWORD_KEYBOARD,
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth().testTag("backup_unlock_password"),
                    )
                } else {
                    val m = opened.manifest
                    val timestamp = m.createdAt.replace('T', ' ')
                    Text("From ${m.device}, $timestamp", style = MaterialTheme.typography.bodyMedium)
                    Text("Contains: ${m.summary()}", style = MaterialTheme.typography.bodySmall)
                    if (m.kind == BackupKind.SETTINGS) {
                        Text(
                            "Replaces your playback, interface, download and WebDAV settings. Your podcasts and episodes are not touched.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    } else {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(top = 4.dp)
                                .toggleable(value = wipe, role = Role.Checkbox, onValueChange = { wipe = it })
                                .testTag("backup_restore_wipe"),
                        ) {
                            Checkbox(checked = wipe, onCheckedChange = null)
                            Spacer(Modifier.width(8.dp))
                            Text("Delete the current library first")
                        }
                        Text(
                            if (wipe) {
                                "Your podcasts, episodes, downloads, queues, tags and history here are deleted, then the backup is restored."
                            } else {
                                "The backup is merged into your library: existing episodes keep their listening progress."
                            },
                            style = MaterialTheme.typography.bodySmall,
                            color = if (wipe) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
        },
        confirmButton = {
            if (opened == null) {
                Button(
                    onClick = { vm.unlock(pw.toCharArray()) },
                    enabled = pw.isNotEmpty() && !state.busy,
                    modifier = Modifier.testTag("backup_unlock_confirm"),
                ) {
                    Text("Unlock")
                }
            } else {
                Button(
                    onClick = { vm.confirmRestore(wipeDatabase = wipe) },
                    modifier = Modifier.testTag("backup_restore_confirm"),
                ) {
                    Text(if (opened.manifest.kind == BackupKind.DATABASE && wipe) "Replace and restore" else "Restore")
                }
            }
        },
        dismissButton = { TextButton(onClick = vm::cancelRestore) { Text("Cancel") } },
    )
}
