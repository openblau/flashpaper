package com.joeblau.flashpaper.feature.groups

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.joeblau.flashpaper.core.design.visualizePopupTouches
import com.joeblau.flashpaper.core.model.PairedContacts
import com.joeblau.flashpaper.core.model.PeerNotifications
import java.util.Base64
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

internal suspend fun sendSelectedTaps(recipients: Set<String>, send: suspend (ByteArray) -> Unit): Set<String> {
    val failed = mutableSetOf<String>()
    for (id in recipients) {
        try {
            send(Base64.getUrlDecoder().decode(id))
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            failed.add(id)
        }
    }
    return failed
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun PairedPhonesSheet(notifications: PeerNotifications, close: () -> Unit) {
    val scope = rememberCoroutineScope()
    var contacts by remember { mutableStateOf(PairedContacts()) }
    var selected by remember { mutableStateOf(emptySet<String>()) }
    var editing by remember { mutableStateOf(false) }
    var renamePhone by remember { mutableStateOf<String?>(null) }
    var removePhone by remember { mutableStateOf<String?>(null) }
    var name by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var status by remember { mutableStateOf("") }

    fun update(block: suspend () -> Unit) {
        if (busy) return
        busy = true
        scope.launch {
            try {
                block()
                contacts = notifications.contacts()
                selected = selected.intersect(contacts.names.keys)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                status = "Couldn’t update paired phones. Try again."
            } finally {
                busy = false
            }
        }
    }

    LaunchedEffect(notifications) {
        update { }
        runCatching { notifications.refresh() }
    }
    val sortedLists = remember(contacts.lists) { contacts.lists.entries.sortedBy { it.key } }
    val sortedNames = remember(contacts.names) { contacts.names.entries.sortedBy { it.key } }
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true, confirmValueChange = { !busy })

    ModalBottomSheet(
        onDismissRequest = { if (!busy) close() },
        sheetState = sheetState,
    ) {
        Column(
            Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = 24.dp)
                .padding(bottom = 28.dp).imePadding(),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("Paired Phones", style = MaterialTheme.typography.headlineSmall, modifier = Modifier.weight(1f))
                TextButton(
                    enabled = !busy,
                    onClick = { scope.launch { sheetState.hide() }.invokeOnCompletion { close() } },
                ) { Text("Done") }
            }
            if (contacts.names.isEmpty()) {
                if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
                else Text("Open Tap to Pair. Choose Share Group on one phone and Join Group on the other.")
            } else {
                if (sortedLists.isNotEmpty()) Text("Saved lists", style = MaterialTheme.typography.titleMedium)
                for ((list, phones) in sortedLists) key(list) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        TextButton(onClick = { selected = phones; status = "" }, enabled = !busy, modifier = Modifier.weight(1f)) {
                            Text(list, Modifier.weight(1f))
                            Text(phones.size.toString())
                        }
                        IconButton(enabled = !busy, onClick = { update { notifications.saveList(list, emptySet()) } }) {
                            Icon(Icons.Filled.Delete, "Delete list $list")
                        }
                    }
                }
                Text("Choose recipients", style = MaterialTheme.typography.titleMedium)
                for ((id, label) in sortedNames) key(id) {
                    var options by remember { mutableStateOf(false) }
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Row(
                            Modifier.weight(1f).clickable(enabled = !busy) {
                                selected = if (id in selected) selected - id else selected + id
                                status = ""
                            }.heightIn(min = 48.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Checkbox(checked = id in selected, onCheckedChange = null)
                            Text(label, modifier = Modifier.padding(start = 12.dp))
                        }
                        Box {
                            IconButton(onClick = { options = true }, enabled = !busy) {
                                Icon(Icons.Filled.MoreVert, "Phone options")
                            }
                            DropdownMenu(
                                expanded = options,
                                onDismissRequest = { options = false },
                                modifier = Modifier.visualizePopupTouches(),
                            ) {
                                DropdownMenuItem(text = { Text("Rename") }, onClick = {
                                    options = false
                                    renamePhone = id
                                    name = label
                                    editing = true
                                })
                                DropdownMenuItem(text = { Text("Unpair") }, onClick = {
                                    options = false
                                    removePhone = id
                                })
                            }
                        }
                    }
                }
                Text("Send a private notification to each selected phone. Lists stay on this phone. No photos or videos are shared.",
                    style = MaterialTheme.typography.bodySmall)
                OutlinedButton(
                    onClick = { renamePhone = null; name = ""; editing = true },
                    enabled = !busy && selected.isNotEmpty(), modifier = Modifier.fillMaxWidth(),
                ) { Text("Save Selection as List") }
                Button(
                    onClick = {
                        update {
                            status = ""
                            var appleUnavailable = false
                            selected = sendSelectedTaps(selected) {
                                try {
                                    notifications.sendTap(it)
                                } catch (error: com.joeblau.flashpaper.core.model.ApplePushUnavailable) {
                                    appleUnavailable = true
                                    throw error
                                }
                            }
                            status = if (selected.isEmpty()) "Tap sent."
                                else if (appleUnavailable) "iPhone notifications are temporarily unavailable. Only unsent taps remain selected."
                                else "${selected.size} couldn’t be reached. Only those phones remain selected."
                        }
                    },
                    enabled = !busy && selected.isNotEmpty(), modifier = Modifier.fillMaxWidth(),
                ) { Text("Send a Tap (${selected.size})") }
                if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
            }
            if (status.isNotBlank()) Text(status)
        }
    }
    if (editing) {
        val trimmed = name.trim()
        AlertDialog(
            onDismissRequest = { editing = false },
            title = { Text(if (renamePhone != null) "Rename Phone" else "Save List") },
            text = { OutlinedTextField(name, { name = it }, label = { Text("Name") }, singleLine = true) },
            confirmButton = {
                TextButton(
                    enabled = trimmed.length in 1..48 && (renamePhone != null || trimmed !in contacts.lists),
                    onClick = {
                        editing = false
                        update {
                            val phone = renamePhone
                            if (phone == null) notifications.saveList(trimmed, selected)
                            else notifications.renamePhone(phone, trimmed)
                        }
                    },
                ) { Text("Save") }
            },
            dismissButton = { TextButton(onClick = { editing = false }) { Text("Cancel") } },
        )
    }
    removePhone?.let { id ->
        AlertDialog(
            onDismissRequest = { removePhone = null },
            title = { Text("Unpair this phone?") },
            text = { Text("To exchange taps again, you’ll need to pair again.") },
            confirmButton = {
                TextButton(onClick = { removePhone = null; update { notifications.unpair(id) } }) { Text("Unpair") }
            },
            dismissButton = { TextButton(onClick = { removePhone = null }) { Text("Cancel") } },
        )
    }
}
