@file:OptIn(ExperimentalMaterial3Api::class)

package dev.codebox.ui

import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.codebox.data.RemoteRepo
import dev.codebox.data.TermuxBridge
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Checkbox
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Alignment
import java.io.File

private fun mark(ok: Boolean) = if (ok) "✅" else "❌"

/** Everything needed to connect CodeBox to the real Termux app, with live status. */
@Composable
fun TermuxSetupDialog(vm: AppViewModel) {
    val ctx = LocalContext.current
    val clipboard = LocalClipboardManager.current
    var tick by remember { mutableIntStateOf(0) }
    val ask = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { tick++ }
    // reading tick makes the status lines refresh after the permission dialog closed
    val installed = tick >= 0 && TermuxBridge.installed(ctx)
    val permitted = tick >= 0 && TermuxBridge.permitted(ctx)
    val shared = vm.isShared

    AlertDialog(
        onDismissRequest = { vm.termuxDialog = false; vm.termuxTest = null },
        title = { Text("Termux setup") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()).heightIn(max = 460.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    "CodeBox cannot embed Termux's packages (they only run inside the Termux app), so it drives the installed " +
                        "Termux app: every command runs in Termux's real bash with python, node, clang, ssh, pkg … available.",
                    style = MaterialTheme.typography.bodySmall
                )
                Text("${mark(installed)} Termux installed", fontSize = 14.sp)
                Text("${mark(permitted)} CodeBox may run commands in Termux", fontSize = 14.sp)
                Text("${mark(shared)} Repositories are in shared storage (Termux can't see app-private files)", fontSize = 14.sp)
                Text("1. In Termux run this once, then restart Termux:", style = MaterialTheme.typography.labelLarge)
                Text(TermuxBridge.SETUP_COMMAND, fontFamily = FontFamily.Monospace, fontSize = 11.sp)
                OutlinedButton(onClick = { clipboard.setText(AnnotatedString(TermuxBridge.SETUP_COMMAND)) }, modifier = Modifier.fillMaxWidth()) {
                    Text("Copy setup command")
                }
                OutlinedButton(
                    onClick = { ctx.packageManager.getLaunchIntentForPackage(TermuxBridge.PKG)?.let { ctx.startActivity(it) } },
                    modifier = Modifier.fillMaxWidth()
                ) { Text("Open Termux") }
                Text("2. Allow CodeBox to run commands:", style = MaterialTheme.typography.labelLarge)
                OutlinedButton(onClick = { ask.launch(TermuxBridge.PERMISSION) }, modifier = Modifier.fillMaxWidth()) {
                    Text("Grant permission")
                }
                OutlinedButton(
                    onClick = {
                        ctx.startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:${ctx.packageName}")))
                    },
                    modifier = Modifier.fillMaxWidth()
                ) { Text("Open app settings (if no prompt appears)") }
                Text("3. Put repositories where Termux can reach them:", style = MaterialTheme.typography.labelLarge)
                OutlinedButton(onClick = { vm.storageDialog = true }, modifier = Modifier.fillMaxWidth()) { Text("Storage location…") }
                Text("4. Check the connection:", style = MaterialTheme.typography.labelLarge)
                OutlinedButton(onClick = { vm.testTermux() }, modifier = Modifier.fillMaxWidth()) { Text("Test connection") }
                vm.termuxTest?.let { Text(it, fontFamily = FontFamily.Monospace, fontSize = 12.sp) }
            }
        },
        confirmButton = { TextButton(onClick = { vm.termuxDialog = false; vm.termuxTest = null }) { Text("Close") } }
    )
}

/** Choose where repositories live. Shared storage is required for Termux. */
@Composable
fun StorageDialog(vm: AppViewModel) {
    val ctx = LocalContext.current
    var tick by remember { mutableIntStateOf(0) }
    val ask = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { tick++ }
    val access = tick >= 0 && vm.sharedAccess()

    AlertDialog(
        onDismissRequest = { vm.storageDialog = false },
        title = { Text("Repository storage") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("Now: ${if (vm.isShared) "shared storage" else "app storage (private)"}", style = MaterialTheme.typography.titleSmall)
                Text(vm.root.path, fontFamily = FontFamily.Monospace, fontSize = 12.sp)
                Text(
                    "Shared storage (${vm.sharedRoot().path}) is visible to Termux and file managers. It needs the " +
                        "\"all files access\" permission. Moving keeps every repository, including its .git data.",
                    style = MaterialTheme.typography.bodySmall
                )
                Text("${mark(access)} All-files access granted", fontSize = 14.sp)
                if (!access) OutlinedButton(
                    onClick = {
                        if (Build.VERSION.SDK_INT >= 30) {
                            val pkg = Uri.parse("package:${ctx.packageName}")
                            try { ctx.startActivity(Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, pkg)) }
                            catch (e: Exception) { ctx.startActivity(Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION)) }
                        } else {
                            ask.launch(android.Manifest.permission.WRITE_EXTERNAL_STORAGE)
                        }
                    },
                    modifier = Modifier.fillMaxWidth()
                ) { Text("Grant all-files access") }
                if (access && !vm.isShared) OutlinedButton(
                    onClick = { vm.storageDialog = false; vm.moveRepos(true) }, modifier = Modifier.fillMaxWidth()
                ) { Text("Move repositories to shared storage") }
                if (vm.isShared) OutlinedButton(
                    onClick = { vm.storageDialog = false; vm.moveRepos(false) }, modifier = Modifier.fillMaxWidth()
                ) { Text("Move repositories back to app storage") }
                Text("After granting access, come back to this dialog (reopen it from the menu) to move.", style = MaterialTheme.typography.bodySmall)
            }
        },
        confirmButton = { TextButton(onClick = { vm.storageDialog = false }) { Text("Close") } }
    )
}


/** Name / description / visibility of a new repository; optionally created on GitHub too. */
@Composable
fun NewRepoDialog(onDismiss: () -> Unit, onCreate: (name: String, desc: String, priv: Boolean, github: Boolean) -> Unit) {
    var name by remember { mutableStateOf("") }
    var desc by remember { mutableStateOf("") }
    var priv by remember { mutableStateOf(true) }
    var github by remember { mutableStateOf(true) }
    val valid = Regex("[A-Za-z0-9._-]{1,100}").matches(name.trim()) && name.trim() != "." && name.trim() != ".."
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("New repository") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(name, { name = it }, label = { Text("Repository name") }, singleLine = true,
                    isError = name.isNotBlank() && !valid, modifier = Modifier.fillMaxWidth())
                OutlinedTextField(desc, { desc = it }, label = { Text("Description (optional)") }, modifier = Modifier.fillMaxWidth())
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Switch(checked = github, onCheckedChange = { github = it })
                    Spacer(Modifier.width(12.dp))
                    Text("Also create on GitHub and push")
                }
                if (github) Row(verticalAlignment = Alignment.CenterVertically) {
                    Switch(checked = priv, onCheckedChange = { priv = it })
                    Spacer(Modifier.width(12.dp))
                    Text(if (priv) "Private" else "Public")
                }
                Text("Creates a README.md and a first commit on branch main.", style = MaterialTheme.typography.bodySmall)
            }
        },
        confirmButton = { TextButton(onClick = { onCreate(name.trim(), desc.trim(), priv, github) }, enabled = valid) { Text("Create") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } }
    )
}

/**
 * Delete a repository. With [remote] set the user can also delete it on GitHub (permanent) - that needs the exact
 * "owner/repo" typed in. With [localDir] == null only the GitHub repository is deleted.
 */
@Composable
fun DeleteRepoDialog(localDir: File?, remote: RemoteRepo?, remoteFirst: Boolean = false, onDismiss: () -> Unit, onConfirm: (deleteLocal: Boolean, deleteRemote: Boolean) -> Unit) {
    var alsoRemote by remember { mutableStateOf(localDir == null || remoteFirst) }
    var typed by remember { mutableStateOf("") }
    val clipboard = LocalClipboardManager.current
    val shown = remote?.fullName ?: localDir?.name?.replace("__", "/").orEmpty()
    val ok = !alsoRemote || (remote != null && typed.trim() == remote.fullName)
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Delete $shown?") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (localDir != null) Text(if (remoteFirst) "The local copy on this device is removed too (including unpushed commits)." else "Removes the folder and its Git data from this device. Unpushed commits will be lost.")
                if (remote != null && localDir != null && !remoteFirst) Row(verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(checked = alsoRemote, onCheckedChange = { alsoRemote = it })
                    Text("Also delete on GitHub")
                }
                if (alsoRemote && remote != null) {
                    Text(
                        "PERMANENT: ${remote.fullName} is deleted on GitHub with all issues, releases and history. " +
                            "Needs a token with the delete_repo scope. Type the full name to confirm:",
                        color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall
                    )
                    OutlinedTextField(typed, { typed = it }, singleLine = true, label = { Text(remote.fullName) }, modifier = Modifier.fillMaxWidth())
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(onClick = { clipboard.getText()?.text?.let { typed = it.trim() } }, modifier = Modifier.weight(1f)) { Text("Paste") }
                        OutlinedButton(onClick = { typed = remote.fullName }, modifier = Modifier.weight(1f)) { Text("Fill name") }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = { onConfirm(localDir != null, alsoRemote && remote != null) }, enabled = ok) {
                Text(if (alsoRemote) "Delete forever" else "Delete")
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } }
    )
}

/** Rename, change visibility (private <-> public), description and archive state of a GitHub repository. */
@Composable
fun RepoSettingsDialog(vm: AppViewModel, repo: RemoteRepo) {
    var name by remember(repo.fullName) { mutableStateOf(repo.fullName.substringAfter('/')) }
    var desc by remember(repo.fullName) { mutableStateOf(repo.description) }
    var priv by remember(repo.fullName) { mutableStateOf(repo.isPrivate) }
    var archived by remember(repo.fullName) { mutableStateOf(repo.archived) }
    var confirmPublic by remember { mutableStateOf(false) }
    val renamed = name.trim() != repo.fullName.substringAfter('/')
    val goingPublic = repo.isPrivate && !priv
    val changed = renamed || desc != repo.description || priv != repo.isPrivate || archived != repo.archived
    fun save() = vm.saveRepoSettings(repo, name, desc, priv, archived)

    AlertDialog(
        onDismissRequest = { vm.repoSettings = null },
        title = { Text(repo.fullName, maxLines = 2) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                OutlinedTextField(name, { name = it }, label = { Text("Repository name") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                if (renamed) Text(
                    "The folder on this device and the origin URL are renamed too. GitHub redirects the old address.",
                    style = MaterialTheme.typography.bodySmall
                )
                OutlinedTextField(desc, { desc = it }, label = { Text("Description") }, minLines = 2, maxLines = 4, modifier = Modifier.fillMaxWidth())
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Switch(checked = !priv, onCheckedChange = { priv = !it })
                    Spacer(Modifier.width(12.dp))
                    Column {
                        Text(if (priv) "Private" else "Public", style = MaterialTheme.typography.titleSmall)
                        Text(
                            if (priv) "Only you and people you invite can see it." else "Anyone on the internet can see this repository.",
                            style = MaterialTheme.typography.bodySmall
                        )
                    }
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(checked = archived, onCheckedChange = { archived = it })
                    Text("Archived (read-only)")
                }
            }
        },
        confirmButton = {
            TextButton(enabled = changed && name.isNotBlank(), onClick = { if (goingPublic) confirmPublic = true else save() }) { Text("Save") }
        },
        dismissButton = { TextButton(onClick = { vm.repoSettings = null }) { Text("Cancel") } }
    )
    if (confirmPublic) {
        ConfirmDialog(
            "Make repository public?",
            "Everyone will be able to see all code and the full history of ${repo.fullName}, including anything secret committed earlier (keys, passwords, keystores).",
            confirm = "Make public", onDismiss = { confirmPublic = false }
        ) { confirmPublic = false; save() }
    }
}


/** Turn the embedded MCP server on and get the URL to paste into Claude (Customize > Connectors > Add custom). */
@Composable
fun McpDialog(vm: AppViewModel) {
    val ctx = LocalContext.current
    val clipboard = LocalClipboardManager.current
    var tick by remember { mutableIntStateOf(0) }
    val askNotif = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { tick++ }
    var on by remember { mutableStateOf(vm.store.mcpEnabled) }
    var tunnel by remember { mutableStateOf("") }
    val token = if (tick >= 0) vm.store.mcpToken else ""
    val port = vm.store.mcpPort
    val host = tunnel.trim().trimEnd('/').removePrefix("https://").removePrefix("http://").substringBefore('/')
    val url = if (host.isEmpty() || token.isEmpty()) "" else "https://$host/$token/mcp"
    val cmd = "pkg install -y cloudflared && cloudflared tunnel --url http://127.0.0.1:$port"

    AlertDialog(
        onDismissRequest = { vm.mcpDialog = false },
        title = { Text("Claude connector") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    "Runs an MCP server inside CodeBox so Claude can list, read, create and edit files in your " +
                        "repositories and run git. Only reachable through the tunnel URL below.",
                    style = MaterialTheme.typography.bodySmall
                )
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Switch(checked = on, onCheckedChange = {
                        on = it
                        if (it) {
                            if (!dev.codebox.data.McpService.hasNotificationPermission(ctx) && Build.VERSION.SDK_INT >= 33)
                                askNotif.launch(android.Manifest.permission.POST_NOTIFICATIONS)
                            dev.codebox.data.McpService.start(ctx)
                        } else dev.codebox.data.McpService.stop(ctx)
                        tick++
                    })
                    Spacer(Modifier.width(8.dp))
                    Text(if (on) "Server ON (127.0.0.1:$port)" else "Server OFF")
                }
                dev.codebox.data.McpService.lastError?.let { Text("Error: $it", color = MaterialTheme.colorScheme.error, fontSize = 12.sp) }
                Text("1. In Termux run (once cloudflared is installed it prints https://….trycloudflare.com):", style = MaterialTheme.typography.titleSmall)
                Text(cmd, fontFamily = FontFamily.Monospace, fontSize = 12.sp)
                OutlinedButton(onClick = { clipboard.setText(AnnotatedString(cmd)) }, modifier = Modifier.fillMaxWidth()) { Text("Copy Termux command") }
                Text("2. Paste the tunnel address:", style = MaterialTheme.typography.titleSmall)
                OutlinedTextField(
                    value = tunnel, onValueChange = { tunnel = it }, singleLine = true,
                    placeholder = { Text("https://xxxx.trycloudflare.com") }, modifier = Modifier.fillMaxWidth()
                )
                Text("3. Add this URL in Claude: Customize > Connectors > Add > Custom (Web). Leave OAuth empty.", style = MaterialTheme.typography.titleSmall)
                if (url.isNotEmpty()) {
                    Text(url, fontFamily = FontFamily.Monospace, fontSize = 11.sp)
                    OutlinedButton(onClick = { clipboard.setText(AnnotatedString(url)) }, modifier = Modifier.fillMaxWidth()) { Text("Copy connector URL") }
                }
                Text(
                    "The URL contains a secret key: anyone who has it can edit your repositories. " +
                        "A quick tunnel gets a new address every time it restarts.",
                    style = MaterialTheme.typography.bodySmall
                )
                OutlinedButton(
                    onClick = { vm.store.mcpToken = dev.codebox.data.McpService.newToken(); if (on) dev.codebox.data.McpService.start(ctx); tick++ },
                    modifier = Modifier.fillMaxWidth()
                ) { Text("Generate new secret key") }
            }
        },
        confirmButton = { TextButton(onClick = { vm.mcpDialog = false }) { Text("Close") } }
    )
}
