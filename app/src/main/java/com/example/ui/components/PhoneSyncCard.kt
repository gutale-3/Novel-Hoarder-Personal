package com.example.ui.components

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.text.format.DateUtils
import android.widget.Toast
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.filled.Sync
import androidx.compose.material.icons.filled.Visibility
import androidx.compose.material.icons.filled.VisibilityOff
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch

/**
 * "Sync between phones": type the same sync password on each phone and your library, read
 * marks, bookmarks and where you are keep in step automatically, like a watch history.
 */
@Composable
fun PhoneSyncCard() {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val sync = remember { com.example.NovelHoarderApp.getContainer(context.applicationContext as android.app.Application).cloudSync }
    var refresh by remember { mutableIntStateOf(0) }
    val on = remember(refresh) { sync.hasPassword() }
    val spaceId = remember(refresh) { sync.spaceId() }
    val last = remember(refresh) { sync.lastSync() }
    val error = remember(refresh) { sync.lastError() }
    var alreadyInUse by remember { mutableStateOf(false) }
    var password by remember { mutableStateOf("") }
    var show by remember { mutableStateOf(false) }
    var working by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf<String?>(null) }
    var serviceUrl by remember { mutableStateOf(sync.serviceUrl()) }
    var showServerLockId by remember { mutableStateOf(false) }

    fun report(r: Result<com.example.data.sync.CloudSync.Summary>) {
        message = r.fold(
            onSuccess = { s ->
                if (s.booksAdded + s.positionsUpdated + s.chaptersMarkedRead + s.chaptersFilled == 0) "In sync."
                else "Synced: ${s.booksAdded} novels added, ${s.chaptersFilled} chapters copied, " +
                    "${s.positionsUpdated} reading positions updated, ${s.chaptersMarkedRead} chapters marked read."
            },
            onFailure = { "Couldn't sync: ${it.message ?: "no connection"}" }
        )
    }

    Card(Modifier.fillMaxWidth(), shape = RoundedCornerShape(16.dp)) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Default.Sync, null)
                Spacer(Modifier.width(10.dp))
                Text("Sync between phones", fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f))
                if (on) Text("On", color = MaterialTheme.colorScheme.primary, fontWeight = FontWeight.Bold)
            }
            Text(
                "Keep your library, chapters, and reading spot in sync across phones with one password. " +
                    "Everything is end-to-end encrypted before it leaves your phone.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )

            if (sync.serviceUrl().isBlank() || com.example.data.sync.CloudSync.DEFAULT_SERVICE_URL.isBlank()) {
                OutlinedTextField(
                    value = serviceUrl,
                    onValueChange = { serviceUrl = it; sync.setServiceUrl(it) },
                    label = { Text("Sync service address") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
            }

            if (!on) {
                val trimmedPw = password.trim()
                val pwStrength = when {
                    trimmedPw.length < 8 -> null
                    trimmedPw.length < 12 -> "Too short — a new sync password needs 12+ characters"
                    trimmedPw.any { it.isDigit() } && trimmedPw.any { it.isLetter() } && trimmedPw.length >= 14 -> "Strong password"
                    else -> "Good — 14+ characters with numbers/symbols is even safer"
                }
                OutlinedTextField(
                    value = password,
                    onValueChange = { password = it },
                    label = { Text("Sync password (12+ characters)") },
                    singleLine = true,
                    visualTransformation = if (show) VisualTransformation.None else PasswordVisualTransformation(),
                    trailingIcon = {
                        IconButton(onClick = { show = !show }) {
                            Icon(if (show) Icons.Default.VisibilityOff else Icons.Default.Visibility, "Show password")
                        }
                    },
                    modifier = Modifier.fillMaxWidth()
                )
                if (pwStrength != null) {
                    Text(
                        pwStrength,
                        style = MaterialTheme.typography.bodySmall,
                        color = if (trimmedPw.length < 12) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary
                    )
                }
                // Phones set up before the longer minimum must still be able to add another one.
                if (trimmedPw.length in 8..11) {
                    Row(
                        Modifier.fillMaxWidth().clickable { alreadyInUse = !alreadyInUse },
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Checkbox(checked = alreadyInUse, onCheckedChange = { alreadyInUse = it })
                        Text("My other phone already uses this password", style = MaterialTheme.typography.bodyMedium)
                    }
                }
                Text(
                    "Use the same long, unique passphrase on your other phone. It can't be recovered, so save it somewhere safe.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Button(
                    enabled = !working && (trimmedPw.length >= 12 || trimmedPw.length >= 8 && alreadyInUse) && sync.serviceUrl().isNotBlank(),
                    onClick = {
                        working = true
                        message = "Connecting…"
                        scope.launch {
                            val r = kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) { sync.setPassword(password) }
                            report(r)
                            if (r.isFailure) sync.signOut() else password = ""
                            working = false
                            refresh++
                        }
                    }
                ) { Text(if (working) "Connecting…" else "Turn on sync") }
            } else {
                Text(
                    when {
                        error != null -> "Last sync failed: $error"
                        last > 0 -> "Last synced ${DateUtils.getRelativeTimeSpanString(last)} · syncs automatically in the background"
                        else -> "Not synced yet"
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = if (error != null) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant
                )
                if (!spaceId.isNullOrBlank()) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { showServerLockId = !showServerLockId }
                            .padding(vertical = 2.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            "Advanced: Server lock ID",
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.weight(1f)
                        )
                        Icon(
                            imageVector = if (showServerLockId) Icons.Default.ExpandLess else Icons.Default.ExpandMore,
                            contentDescription = if (showServerLockId) "Hide server lock ID" else "Show server lock ID",
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.size(18.dp)
                        )
                    }
                    if (showServerLockId) {
                        Surface(
                            color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.6f),
                            shape = RoundedCornerShape(10.dp),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Column(Modifier.weight(1f)) {
                                    Text(
                                        "Pass to deploy.sh as ALLOWED_SPACES",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                    Text(
                                        spaceId,
                                        style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                }
                                IconButton(
                                    onClick = {
                                        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                                        cm?.setPrimaryClip(ClipData.newPlainText("Inkvault Sync Space ID", spaceId))
                                        Toast.makeText(context, "Sync Space ID copied", Toast.LENGTH_SHORT).show()
                                    }
                                ) {
                                    Icon(Icons.Default.ContentCopy, contentDescription = "Copy Sync Space ID", modifier = Modifier.size(18.dp))
                                }
                            }
                        }
                    }
                }
                // Chapter text copying runs on its own in the background; show where it is.
                var textStatus by remember { mutableStateOf(sync.textStatus()) }
                LaunchedEffect(Unit) {
                    while (true) { textStatus = sync.textStatus(); kotlinx.coroutines.delay(1500) }
                }
                if (textStatus.message.isNotBlank() || textStatus.error != null) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        if (textStatus.running) CircularProgressIndicator(Modifier.size(14.dp), strokeWidth = 2.dp)
                        Text(
                            textStatus.message + (textStatus.error?.let { " · problem: $it" } ?: ""),
                            style = MaterialTheme.typography.bodySmall,
                            color = if (textStatus.error != null) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
                var confirmCloudDelete by remember { mutableStateOf(false) }
                if (confirmCloudDelete) {
                    AlertDialog(
                        onDismissRequest = { confirmCloudDelete = false },
                        title = { Text("Delete cloud sync data?") },
                        text = {
                            Text(
                                "This removes your encrypted copy from the sync server and signs out on this phone. " +
                                    "Novels saved on this phone are NOT deleted.\n\n" +
                                    "Important: Turn off sync on any other phone first — otherwise its next sync will upload its library back to the server."
                            )
                        },
                        confirmButton = {
                            TextButton(
                                onClick = {
                                    confirmCloudDelete = false
                                    working = true
                                    message = "Deleting cloud copy…"
                                    scope.launch {
                                        val res = kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) {
                                            sync.deleteCloudData()
                                        }
                                        working = false
                                        message = res.fold(
                                            onSuccess = { "Cloud sync data deleted." },
                                            onFailure = { it.message ?: "Could not delete cloud data" }
                                        )
                                        refresh++
                                    }
                                },
                                colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error)
                            ) { Text("Delete cloud data") }
                        },
                        dismissButton = {
                            TextButton(onClick = { confirmCloudDelete = false }) { Text("Cancel") }
                        }
                    )
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(enabled = !working, onClick = {
                        working = true
                        message = "Syncing…"
                        scope.launch {
                            report(kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) { sync.syncNow() })
                            // Copy chapter text right away too (it also runs in the background).
                            kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) { sync.syncText() }
                            working = false
                            refresh++
                        }
                    }) { Text("Sync now") }
                    TextButton(enabled = !working, onClick = { sync.signOut(); message = null; refresh++ }) {
                        Text("Turn off on this phone")
                    }
                }
                TextButton(
                    enabled = !working,
                    onClick = { confirmCloudDelete = true },
                    colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error)
                ) {
                    Text("Delete cloud data")
                }
            }
            message?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
        }
    }
}
