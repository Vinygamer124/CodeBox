@file:OptIn(ExperimentalMaterial3Api::class)

package dev.codebox.ui

import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.draw.clip
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.Button
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Tab
import androidx.compose.material3.TabRow
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.foundation.layout.Row
import dev.codebox.data.RemoteRepo
import java.io.File

@Composable
fun LoginScreen(vm: AppViewModel, snackbar: SnackbarHostState) {
    var pat by remember { mutableStateOf("") }
    val uri = LocalUriHandler.current
    Scaffold(snackbarHost = { SnackbarHost(snackbar) }) { pad ->
        Column(
            Modifier.padding(pad).padding(24.dp).verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            Text(if (vm.accounts.isEmpty()) "CodeBox" else "Accounts", style = MaterialTheme.typography.displaySmall)
            if (vm.accounts.isNotEmpty()) {
                androidx.activity.compose.BackHandler { vm.cancelLogin() }
                vm.accounts.forEach { name ->
                    OutlinedButton(onClick = { vm.switchAccount(name) }, modifier = Modifier.fillMaxWidth()) { Text("Continue as @$name") }
                }
                Text("Add another account", style = MaterialTheme.typography.titleMedium)
            }
            Text("Your pocket workspace for GitHub: clone, edit, commit, push, run shell commands and read build errors — no Codespaces needed.")
            OutlinedTextField(
                value = pat, onValueChange = { pat = it },
                label = { Text("GitHub personal access token") },
                singleLine = true,
                visualTransformation = PasswordVisualTransformation(),
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                modifier = Modifier.fillMaxWidth()
            )
            Button(onClick = { vm.login(pat) }, enabled = pat.isNotBlank(), modifier = Modifier.fillMaxWidth()) {
                Text("Sign in")
            }
            OutlinedButton(
                onClick = { uri.openUri("https://github.com/settings/tokens/new?scopes=repo,workflow,delete_repo&description=CodeBox") },
                modifier = Modifier.fillMaxWidth()
            ) { Text("Create a token on GitHub") }
            Text(
                "Scopes: repo (clone/push/create repos), workflow (read build logs) and delete_repo (only needed to delete repositories on GitHub). " +
                    "The token is encrypted with the Android Keystore and only ever sent to github.com.",
                style = MaterialTheme.typography.bodySmall
            )
        }
    }
}

private fun pretty(f: File) = f.name.replace("__", "/")

@Composable
fun HomeScreen(vm: AppViewModel, snackbar: SnackbarHostState) {
    var tab by remember { mutableIntStateOf(0) }
    var query by remember { mutableStateOf("") }
    var localQuery by remember { mutableStateOf("") }
    var accountMenu by remember { mutableStateOf(false) }
    var cloneDlg by remember { mutableStateOf(false) }
    var identityDlg by remember { mutableStateOf(false) }
    var menu by remember { mutableStateOf(false) }
    var toDelete by remember { mutableStateOf<File?>(null) }
    var newRepoDlg by remember { mutableStateOf(false) }
    var remoteToDelete by remember { mutableStateOf<RemoteRepo?>(null) }
    var rowMenu by remember { mutableStateOf<String?>(null) }
    val uriHandler = LocalUriHandler.current

    Scaffold(
        snackbarHost = { SnackbarHost(snackbar) },
        topBar = {
            TopAppBar(
                title = { Text("CodeBox") },
                actions = {
                    Box {
                        TextButton(onClick = { accountMenu = true }) { Text("@${vm.userName} ▾", maxLines = 1) }
                        DropdownMenu(expanded = accountMenu, onDismissRequest = { accountMenu = false }) {
                            vm.accounts.forEach { name ->
                                DropdownMenuItem(text = { Text((if (name == vm.userName) "✓ " else "    ") + name) },
                                    onClick = { accountMenu = false; if (name != vm.userName) vm.switchAccount(name) })
                            }
                            DropdownMenuItem(text = { Text("+ Add account") }, onClick = { accountMenu = false; vm.addAccount() })
                        }
                    }
                    IconButton(onClick = { vm.refreshRepos() }) { Icon(Icons.Default.Refresh, "Refresh") }
                    Box {
                        IconButton(onClick = { menu = true }) { Icon(Icons.Default.MoreVert, "Menu") }
                        DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                            DropdownMenuItem(text = { Text("New repository") }, onClick = { menu = false; newRepoDlg = true })
                            DropdownMenuItem(text = { Text("Clone from URL") }, onClick = { menu = false; cloneDlg = true })
                            DropdownMenuItem(text = { Text("Git identity") }, onClick = { menu = false; identityDlg = true })
                            DropdownMenuItem(text = { Text("Storage location") }, onClick = { menu = false; vm.storageDialog = true })
                            DropdownMenuItem(text = { Text("Termux setup") }, onClick = { menu = false; vm.termuxDialog = true })
                            DropdownMenuItem(text = { Text("Sign out (${vm.userName})") }, onClick = { menu = false; vm.logout() })
                        }
                    }
                }
            )
        }
    ) { pad ->
        Column(Modifier.padding(pad).fillMaxSize()) {
            TabRow(selectedTabIndex = tab) {
                Tab(selected = tab == 0, onClick = { tab = 0 }, text = { Text("On device (${vm.local.size})") })
                Tab(selected = tab == 1, onClick = { tab = 1 }, text = { Text("GitHub (${vm.remote.size})") })
            }
            if (vm.loadingRepos) LinearProgressIndicator(Modifier.fillMaxWidth())
            if (tab == 0) {
                if (vm.local.isEmpty()) {
                    Text("No repositories on this device yet.\nOpen the GitHub tab and tap Clone.", Modifier.padding(24.dp))
                }
                OutlinedTextField(
                    value = localQuery, onValueChange = { localQuery = it }, singleLine = true,
                    label = { Text("Search on device") },
                    modifier = Modifier.fillMaxWidth().padding(12.dp)
                )
                val mine = remember(vm.local, localQuery) { vm.local.filter { pretty(it).contains(localQuery, ignoreCase = true) } }
                LazyColumn(Modifier.fillMaxSize()) {
                    items(mine, key = { it.name }) { f ->
                        ListItem(
                            headlineContent = { Text(pretty(f)) },
                            supportingContent = {
                                if (f.name in vm.noGit) Text("No .git data - open to run git init, or delete it here", maxLines = 2)
                            },
                            trailingContent = {
                                Box {
                                    IconButton(onClick = { rowMenu = "L" + f.name }) { Icon(Icons.Default.MoreVert, "Actions") }
                                    DropdownMenu(expanded = rowMenu == "L" + f.name, onDismissRequest = { rowMenu = null }) {
                                        DropdownMenuItem(text = { Text("Repository settings…") }, onClick = { rowMenu = null; vm.openSettingsFor(f) })
                                        DropdownMenuItem(
                                            text = { Text("Open on GitHub") },
                                            onClick = { rowMenu = null; uriHandler.openUri("https://github.com/" + f.name.replace("__", "/")) }
                                        )
                                        DropdownMenuItem(text = { Text("Delete…") }, onClick = { rowMenu = null; toDelete = f })
                                    }
                                }
                            },
                            modifier = Modifier.animateItem().padding(horizontal = 12.dp, vertical = 4.dp)
                                .clip(RoundedCornerShape(16.dp)).clickable { vm.open(f) },
                            tonalElevation = 3.dp
                        )
                    }
                }
            } else {
                OutlinedTextField(
                    value = query, onValueChange = { query = it }, singleLine = true,
                    label = { Text("Search repositories") },
                    modifier = Modifier.fillMaxWidth().padding(12.dp)
                )
                val shown = remember(vm.remote, query) { vm.remote.filter { it.fullName.contains(query, ignoreCase = true) } }
                LazyColumn(Modifier.fillMaxSize()) {
                    items(shown, key = { it.fullName }) { r ->
                        val dirName = r.fullName.replace("/", "__")
                        val have = vm.local.firstOrNull { it.name == dirName }
                        ListItem(
                            headlineContent = { Text(r.fullName) },
                            supportingContent = {
                                val d = (if (r.isPrivate) "Private" else "Public") + (if (r.archived) " · Archived" else "") +
                                    (if (r.description.isNotBlank()) " · " + r.description else "")
                                Text(d, maxLines = 2)
                            },
                            trailingContent = {
                                Row(verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                                    TextButton(onClick = { if (have != null) vm.open(have) else vm.clone(r.cloneUrl, dirName) }) {
                                        Text(if (have != null) "Open" else "Clone")
                                    }
                                    Box {
                                        IconButton(onClick = { rowMenu = "R" + r.fullName }) { Icon(Icons.Default.MoreVert, "Actions") }
                                        DropdownMenu(expanded = rowMenu == "R" + r.fullName, onDismissRequest = { rowMenu = null }) {
                                            DropdownMenuItem(text = { Text("Rename / visibility…") }, onClick = { rowMenu = null; vm.openSettings(r.fullName) })
                                            DropdownMenuItem(
                                                text = { Text("Open on GitHub") },
                                                onClick = { rowMenu = null; uriHandler.openUri(r.htmlUrl.ifBlank { "https://github.com/" + r.fullName }) }
                                            )
                                            DropdownMenuItem(text = { Text("Delete…") }, onClick = { rowMenu = null; remoteToDelete = r })
                                        }
                                    }
                                }
                            },
                            modifier = Modifier.animateItem()
                        )
                    }
                }
            }
        }
    }

    if (cloneDlg) TextPrompt("Clone from URL", "https://github.com/owner/repo.git", confirm = "Clone",
        onDismiss = { cloneDlg = false }) { cloneDlg = false; vm.clone(it) }
    if (identityDlg) {
        var name by remember { mutableStateOf(vm.store.gitName) }
        var email by remember { mutableStateOf(vm.store.gitEmail) }
        androidx.compose.material3.AlertDialog(
            onDismissRequest = { identityDlg = false },
            title = { Text("Git identity") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(name, { name = it }, label = { Text("Name") }, singleLine = true)
                    OutlinedTextField(email, { email = it }, label = { Text("Email") }, singleLine = true)
                }
            },
            confirmButton = { TextButton(onClick = { vm.setIdentity(name.trim(), email.trim()); identityDlg = false }) { Text("Save") } },
            dismissButton = { TextButton(onClick = { identityDlg = false }) { Text("Cancel") } }
        )
    }
    if (newRepoDlg) NewRepoDialog(onDismiss = { newRepoDlg = false }) { n, d, p, g -> newRepoDlg = false; vm.createRepo(n, d, p, g) }
    toDelete?.let { f ->
        DeleteRepoDialog(f, vm.remoteFor(f), onDismiss = { toDelete = null }) { _, alsoRemote ->
            toDelete = null
            if (alsoRemote) vm.deleteRepo(f, vm.remoteFor(f)) else vm.deleteLocal(f)
        }
    }
    remoteToDelete?.let { r ->
        DeleteRepoDialog(vm.localFor(r), r, remoteFirst = true, onDismiss = { remoteToDelete = null }) { withLocal, _ ->
            remoteToDelete = null
            vm.deleteRepo(if (withLocal) vm.localFor(r) else null, r)
        }
    }
}
