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
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch

/**
 * "Sync between phones": sign in with the same username and password on each phone and your library, read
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
    val username = remember(refresh) { sync.username() }
    var switching by remember { mutableStateOf(false) }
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

    fun connect(login: SyncLogin) {
        working = true
        message = if (login is SyncLogin.Create) "Creating your account…" else "Signing in…"
        scope.launch {
            val r = kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) {
                when (login) {
                    is SyncLogin.SignIn -> sync.signIn(login.username, login.password, create = false)
                    is SyncLogin.Create -> sync.signIn(login.username, login.password, create = true)
                    is SyncLogin.OldPassword -> sync.setPassword(login.password).onFailure { sync.signOut() }
                }
            }
            if (r.isSuccess || sync.username() != username) switching = false
            report(r)
            working = false
            refresh++
            if (sync.hasPassword()) kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) { sync.syncText() }
        }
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
                "Keep your library, chapters, and reading spot in sync on every device where you sign in. " +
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
                SyncAccountForm(working, allowOldPassword = true, onSubmit = ::connect)
            } else {
                if (username != null) {
                    Text("Signed in as $username", fontWeight = FontWeight.SemiBold)
                } else if (switching) {
                    Text(
                        "Create an account here, then sign in with it on your other devices. Your novels stay on this phone.",
                        style = MaterialTheme.typography.bodySmall
                    )
                    SyncAccountForm(working, allowOldPassword = false, onSubmit = ::connect)
                    TextButton(enabled = !working, onClick = { switching = false }) { Text("Not now") }
                } else {
                    Text("This phone still uses an old sync password.", style = MaterialTheme.typography.bodySmall)
                    Button(enabled = !working, onClick = { switching = true }) { Text("Use a username instead") }
                }
                Text(
                    when {
                        error != null -> "Last sync failed: $error"
                        last > 0 -> "Last synced ${DateUtils.getRelativeTimeSpanString(last)} · syncs automatically in the background"
                        else -> "Not synced yet"
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = if (error != null) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant
                )
                if (username == null && !spaceId.isNullOrBlank()) {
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
                SyncDetails(sync, refresh)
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
                                    "Important: Sign out on any other phone first — otherwise its next sync will upload its library back to the server."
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
                        Text("Sign out")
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
