@file:OptIn(ExperimentalMaterial3Api::class, androidx.compose.foundation.layout.ExperimentalLayoutApi::class, androidx.compose.foundation.ExperimentalFoundationApi::class)

package dev.codebox.ui

import dev.codebox.data.localTime
import androidx.activity.compose.BackHandler
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.runtime.mutableLongStateOf
import dev.codebox.data.GhArtifact
import dev.codebox.data.GhRelease
import dev.codebox.data.GhRun
import kotlinx.coroutines.delay
import java.time.Instant
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalUriHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.isImeVisible
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowDownward
import androidx.compose.material.icons.filled.ArrowDropDown
import androidx.compose.material.icons.filled.ArrowUpward
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Archive
import androidx.compose.material.icons.filled.Block
import androidx.compose.material.icons.filled.Cancel
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.CloudDownload
import androidx.compose.material.icons.filled.Construction
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.CreateNewFolder
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Description
import androidx.compose.material.icons.filled.Difference
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.Error
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material.icons.filled.FolderZip
import androidx.compose.material.icons.filled.History
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.NoteAdd
import androidx.compose.material.icons.filled.OpenWith
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Replay
import androidx.compose.material.icons.filled.Schedule
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Sync
import androidx.compose.material.icons.filled.Terminal
import androidx.compose.material.icons.filled.Unarchive
import androidx.compose.material.icons.filled.Upload
import androidx.compose.material.icons.filled.AccountTree
import androidx.compose.material.icons.filled.DriveFileRenameOutline
import androidx.compose.material.icons.filled.CheckBox
import androidx.compose.material.icons.filled.Circle
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material.icons.automirrored.filled.OpenInNew
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.height
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.unit.Dp
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Card
import androidx.compose.material3.Checkbox
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.Button
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.codebox.data.FileOps
import java.io.File

@Composable
fun WorkScreen(vm: AppViewModel, snackbar: SnackbarHostState, repo: File) {
    var tab by rememberSaveable { mutableIntStateOf(0) }
    var switcher by remember { mutableStateOf(false) }
    var termInput by rememberSaveable { mutableStateOf("") }
    val imeOpen = WindowInsets.isImeVisible
    var topMenu by remember { mutableStateOf(false) }
    var zipDlg by remember { mutableStateOf(false) }
    var zipGit by rememberSaveable { mutableStateOf(false) }
    val uri = LocalUriHandler.current
    val zipSave = rememberLauncherForActivityResult(CreateTypedDocument()) { u ->
        if (u != null) vm.exportProject(repo, u, zipGit)
    }

    BackHandler {
        when {
            tab == 0 && vm.selecting -> vm.clearSelection()
            tab == 0 && !vm.atRoot() -> vm.up()
            else -> vm.closeRepo()
        }
    }

    Scaffold(
        modifier = Modifier.imePadding(),
        snackbarHost = { SnackbarHost(snackbar) },
        topBar = {
            TopAppBar(
                navigationIcon = {
                    IconButton(onClick = { vm.closeRepo() }) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Back") }
                },
                title = {
                    Box {
                        Column(Modifier.clickable { switcher = true }) {
                            Text(repo.name.replace("__", "/"), maxLines = 1, style = MaterialTheme.typography.titleMedium)
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Icon(Icons.Default.ArrowDropDown, null, Modifier.size(16.dp))
                                Text("switch repo · ${vm.status?.branch ?: ""}", style = MaterialTheme.typography.bodySmall)
                            }
                        }
                        DropdownMenu(expanded = switcher, onDismissRequest = { switcher = false }) {
                            vm.local.forEach { f ->
                                DropdownMenuItem(
                                    text = { Text(f.name.replace("__", "/")) },
                                    onClick = { switcher = false; if (f != repo) vm.open(f) }
                                )
                            }
                        }
                    }
                },
                actions = {
                    Box {
                        IconButton(onClick = { topMenu = true }) { Icon(Icons.Default.MoreVert, "Repository menu") }
                        DropdownMenu(expanded = topMenu, onDismissRequest = { topMenu = false }) {
                            MItem("Download project as ZIP", Icons.Default.FolderZip) { topMenu = false; zipDlg = true }
                            MItem("Repository settings…", Icons.Default.Settings) { topMenu = false; vm.openSettingsFor(repo) }
                            DropdownMenuItem(
                                text = { Text("Open on GitHub") },
                                leadingIcon = { Icon(Icons.AutoMirrored.Filled.OpenInNew, null) },
                                onClick = {
                                    topMenu = false
                                    uri.openUri(vm.remoteFor(repo)?.htmlUrl?.ifBlank { null } ?: ("https://github.com/" + repo.name.replace("__", "/")))
                                }
                            )
                        }
                    }
                }
            )
        },
        bottomBar = {
            Column {
                if (tab == 2) TerminalInputBar(vm, termInput) { termInput = it }
                // Bàn phím đang mở ở tab Terminal thì ẩn thanh điều hướng cho rộng chỗ gõ
                if (!(tab == 2 && imeOpen)) {
                    NavigationBar {
                        listOf("Files" to Icons.Default.Folder, "Git" to Icons.Default.AccountTree, "Terminal" to Icons.Default.Terminal, "Build" to Icons.Default.Construction, "Downloads" to Icons.Default.Download).forEachIndexed { i, (label, vec) ->
                            NavigationBarItem(selected = tab == i, onClick = { tab = i }, icon = { Icon(vec, label) }, label = { Text(label) })
                        }
                    }
                }
            }
        }
    ) { pad ->
        Box(Modifier.padding(pad).fillMaxSize()) {
            AnimatedContent(
                targetState = tab,
                transitionSpec = {
                    val dir = if (targetState > initialState) 1 else -1
                    (slideInHorizontally(tween(240)) { it / 6 * dir } + fadeIn(tween(240))) togetherWith
                        (slideOutHorizontally(tween(240)) { -it / 6 * dir } + fadeOut(tween(160)))
                },
                label = "tab"
            ) { t ->
                when (t) {
                    0 -> FilesTab(vm)
                    1 -> GitTab(vm)
                    2 -> TerminalTab(vm)
                    3 -> BuildTab(vm)
                    else -> DownloadsTab(vm)
                }
            }
            if (zipDlg) {
                val zipName = repo.name.replace("__", "-") + ".zip"
                ProjectZipDialog(repo.name.replace("__", "/"), onDismiss = { zipDlg = false }) { withGit ->
                    zipGit = withGit; zipDlg = false
                    zipSave.launch(zipName to mimeFor(zipName))
                }
            }
        }
    }
}

/** Menu row with a Material icon in front. */
@Composable
private fun MItem(text: String, icon: ImageVector, onClick: () -> Unit) =
    DropdownMenuItem(text = { Text(text) }, leadingIcon = { Icon(icon, null) }, onClick = onClick)

/** Icon + label for buttons and chips. */
@Composable
private fun IconLabel(icon: ImageVector, text: String) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        Icon(icon, null, Modifier.size(18.dp))
        Text(text, maxLines = 1)
    }
}

private data class RunLook(val icon: ImageVector, val color: Color, val label: String, val spin: Boolean = false)

/** Icon + colour + word for the state of a GitHub Actions run. */
@Composable
private fun runLook(r: GhRun): RunLook {
    val dark = isSystemInDarkTheme()
    val green = if (dark) Color(0xFF66BB6A) else Color(0xFF2E7D32)
    val red = if (dark) Color(0xFFEF5350) else Color(0xFFC62828)
    val amber = if (dark) Color(0xFFFFCA28) else Color(0xFFB26A00)
    val blue = if (dark) Color(0xFF64B5F6) else Color(0xFF1565C0)
    val grey = MaterialTheme.colorScheme.onSurfaceVariant
    return when {
        r.status == "queued" || r.status == "waiting" || r.status == "pending" -> RunLook(Icons.Default.Schedule, amber, "Queued")
        r.status != "completed" -> RunLook(Icons.Default.Sync, blue, "Running", spin = true)
        r.conclusion == "success" -> RunLook(Icons.Default.CheckCircle, green, "Success")
        r.conclusion == "cancelled" -> RunLook(Icons.Default.Block, grey, "Cancelled")
        r.conclusion == "skipped" || r.conclusion == "neutral" -> RunLook(Icons.Default.Block, grey, "Skipped")
        r.conclusion == "timed_out" -> RunLook(Icons.Default.Schedule, red, "Timed out")
        else -> RunLook(Icons.Default.Error, red, "Failed")
    }
}

@Composable
private fun StatusIcon(look: RunLook, size: Dp = 18.dp) {
    val rot = if (look.spin) {
        val t = rememberInfiniteTransition(label = "spin")
        t.animateFloat(0f, 360f, infiniteRepeatable(tween(1200, easing = LinearEasing)), label = "rot").value
    } else 0f
    Icon(look.icon, look.label, Modifier.size(size).rotate(rot), tint = look.color)
}

// ------------------------------------------------------------------ Files

private fun changeLabel(code: String): String = when {
    code == "??" -> "new"
    code.contains('U') -> "conflict"
    code.contains('D') -> "deleted"
    code.contains('A') -> "added"
    else -> "modified"
}

@Composable
fun FilesTab(vm: AppViewModel) {
    var newDlg by remember { mutableStateOf<Boolean?>(null) } // false = file, true = folder
    var renaming by remember { mutableStateOf<File?>(null) }
    var deleting by remember { mutableStateOf<List<File>?>(null) }
    var menuFor by remember { mutableStateOf<File?>(null) }
    var exporting by remember { mutableStateOf<File?>(null) }
    val selecting = vm.selecting
    val sel = vm.selected
    val repoName = vm.current?.name?.replace("__", "/").orEmpty()

    val upload = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        if (uris.isNotEmpty()) vm.importUris(uris)
    }
    val folder = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { tree ->
        if (tree != null) vm.importTree(tree)
    }
    var zipPick by remember { mutableStateOf<android.net.Uri?>(null) }
    var zipFile by remember { mutableStateOf<java.io.File?>(null) }
    val pickZip = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { zipPick = it }
    if (zipPick != null || zipFile != null) ConfirmDialog(
        "Replace the whole repository?",
        "Everything in it except .git is deleted, including uncommitted changes and ignored files. Then the ZIP's content is moved to the repository root.",
        confirm = "Replace", onDismiss = { zipPick = null; zipFile = null }
    ) {
        zipPick?.let { vm.replaceFromUri(it) }
        zipFile?.let { vm.replaceFromFile(it) }
        zipPick = null; zipFile = null
    }
    val save = rememberLauncherForActivityResult(CreateTypedDocument()) { uri ->
        val f = exporting
        if (uri != null && f != null) vm.exportTo(f, uri)
    }

    Column(Modifier.fillMaxSize()) {
        if (selecting) {
            Row(
                Modifier.horizontalScroll(rememberScrollState()).padding(horizontal = 12.dp, vertical = 8.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically
            ) {
                Text("${sel.size} selected", fontWeight = FontWeight.Bold)
                AssistChip(onClick = { vm.selectAll() }, label = { Text("Select all") })
                AssistChip(onClick = { vm.copySelected(false) }, label = { Text("Copy") })
                AssistChip(onClick = { vm.copySelected(true) }, label = { Text("Move") })
                AssistChip(onClick = { deleting = vm.selectedFiles() }, label = { Text("Delete") })
                AssistChip(onClick = { vm.clearSelection() }, label = { Text("Cancel") })
            }
        } else {
            // Breadcrumb always starts with the repository itself, so the project root is never confused with a sub-folder.
            Text(
                repoName + vm.relPath().let { if (it == "/") "" else it } + "/",
                Modifier.padding(horizontal = 16.dp, vertical = 8.dp), fontFamily = FontFamily.Monospace, fontSize = 13.sp, maxLines = 2
            )
            Row(
                Modifier.horizontalScroll(rememberScrollState()).padding(horizontal = 12.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                AssistChip(onClick = { pickZip.launch(arrayOf("application/zip", "application/x-zip-compressed", "application/octet-stream")) }, label = { Text("ZIP → replace repo") })
                AssistChip(onClick = { folder.launch(null) }, label = { Text("Upload folder") })
                AssistChip(onClick = { upload.launch(arrayOf("*/*")) }, leadingIcon = { Icon(Icons.Default.Upload, null, Modifier.size(18.dp)) }, label = { Text("Upload") })
                AssistChip(onClick = { newDlg = false }, leadingIcon = { Icon(Icons.Default.NoteAdd, null, Modifier.size(18.dp)) }, label = { Text("File") })
                AssistChip(onClick = { newDlg = true }, leadingIcon = { Icon(Icons.Default.CreateNewFolder, null, Modifier.size(18.dp)) }, label = { Text("Folder") })
                AssistChip(onClick = { vm.refreshFiles(); vm.refreshStatus() }, leadingIcon = { Icon(Icons.Default.Refresh, null, Modifier.size(18.dp)) }, label = { Text("Refresh") })
                if (!vm.atRoot()) AssistChip(onClick = { vm.up() }, leadingIcon = { Icon(Icons.Default.ArrowUpward, null, Modifier.size(18.dp)) }, label = { Text("Up") })
            }
        }
        vm.clip?.let { c ->
            Row(
                Modifier.horizontalScroll(rememberScrollState()).padding(horizontal = 12.dp, vertical = 6.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically
            ) {
                Text("${c.files.size} item(s) to ${if (c.move) "move" else "copy"}", fontSize = 13.sp)
                AssistChip(onClick = { vm.paste() }, label = { Text(if (c.move) "Move here" else "Paste here") })
                AssistChip(onClick = { vm.clearClip() }, label = { Text("Clear") })
            }
        }
        val dark = isSystemInDarkTheme()
        val yellow = if (dark) Color(0xFF4D4300) else Color(0xFFFFF3B0)
        val yellowText = if (dark) Color(0xFFFFE57F) else Color(0xFF7A5C00)
        if (vm.changedFiles.isNotEmpty()) {
            Row(Modifier.padding(horizontal = 16.dp, vertical = 2.dp), verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Default.Circle, null, Modifier.size(8.dp), tint = yellowText)
                Spacer(Modifier.width(6.dp))
                Text("${vm.changedFiles.size} changed file(s) are highlighted in yellow", fontSize = 12.sp, color = yellowText)
            }
        }
        AnimatedContent(
            targetState = vm.listing,
            contentKey = { it.dir.path },
            transitionSpec = {
                val deeper = targetState.dir.path.count { c -> c == '/' } >= initialState.dir.path.count { c -> c == '/' }
                val dir = if (deeper) 1 else -1
                (slideInHorizontally(tween(260)) { it / 4 * dir } + fadeIn(tween(260))) togetherWith
                    (slideOutHorizontally(tween(260)) { -it / 4 * dir } + fadeOut(tween(160)))
            },
            label = "folder",
            modifier = Modifier.fillMaxSize()
        ) { l ->
            if (l.loaded && l.items.isEmpty()) Text("Empty folder", Modifier.padding(24.dp))
            LazyColumn(Modifier.fillMaxSize()) {
                items(l.items, key = { it.file.path }) { item ->
                    val f = item.file
                    val isSel = f.path in sel
                    val nested = item.nested
                    val change = vm.changeOf(item)
                    val target = when {
                        isSel -> MaterialTheme.colorScheme.secondaryContainer
                        change != null -> yellow
                        else -> MaterialTheme.colorScheme.surface
                    }
                    val bg by animateColorAsState(target, tween(250), label = "rowBg")
                    ListItem(
                        colors = ListItemDefaults.colors(containerColor = bg),
                        leadingContent = {
                            if (selecting) Checkbox(checked = isSel, onCheckedChange = { vm.toggleSelect(f) })
                            else Icon(
                                if (item.isDir) Icons.Default.Folder
                                else if (f.name.endsWith(".zip", ignoreCase = true)) Icons.Default.FolderZip
                                else Icons.Default.Description,
                                null, tint = if (item.isDir) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        },
                        headlineContent = { Text(f.name, maxLines = 1, color = if (change != null) yellowText else Color.Unspecified) },
                        supportingContent = {
                            val parts = mutableListOf<String>()
                            if (!item.isDir) parts.add(FileOps.humanSize(item.size))
                            if (change != null) parts.add(if (item.isDir) "contains changes" else changeLabel(change))
                            if (nested) Text("Separate Git repository inside this project", maxLines = 1)
                            else if (parts.isNotEmpty()) Text(parts.joinToString(" · "), maxLines = 1)
                        },
                        trailingContent = {
                            if (!selecting) Box {
                                IconButton(onClick = { menuFor = f }) { Icon(Icons.Default.MoreVert, "Actions") }
                                DropdownMenu(expanded = menuFor == f, onDismissRequest = { menuFor = null }) {
                                    MItem("Select", Icons.Default.CheckBox) { menuFor = null; vm.startSelect(f) }
                                    MItem("Copy", Icons.Default.ContentCopy) { menuFor = null; vm.clipOne(f, false) }
                                    MItem("Move", Icons.Default.OpenWith) { menuFor = null; vm.clipOne(f, true) }
                                    MItem("Rename", Icons.Default.DriveFileRenameOutline) { menuFor = null; renaming = f }
                                    if (!item.isDir) MItem("Edit", Icons.Default.Edit) { menuFor = null; vm.openFile(f) }
                                    DropdownMenuItem(
                                        text = { Text(if (item.isDir) "Export as ZIP" else "Download / export") },
                                        leadingIcon = { Icon(Icons.Default.Download, null) },
                                        onClick = {
                                            menuFor = null; exporting = f
                                            (if (item.isDir) f.name + ".zip" else f.name).let { n -> save.launch(n to mimeFor(n)) }
                                        }
                                    )
                                    if (!item.isDir && f.name.endsWith(".zip", ignoreCase = true))
                                        MItem("Extract here", Icons.Default.Unarchive) { menuFor = null; vm.extract(f) }
                                        MItem("Replace repo with this ZIP…", Icons.Default.Unarchive) { menuFor = null; zipFile = f }
                                    if (item.isDir)
                                        MItem("Zip folder", Icons.Default.Archive) { menuFor = null; vm.zipFolder(f) }
                                    if (nested)
                                        DropdownMenuItem(
                                            text = { Text("Move out as its own repository") },
                                            onClick = { menuFor = null; vm.promoteNested(f) }
                                        )
                                    MItem("Delete", Icons.Default.Delete) { menuFor = null; deleting = listOf(f) }
                                }
                            }
                        },
                        modifier = Modifier
                            .animateItem()
                            .combinedClickable(
                                onClick = {
                                    when {
                                        selecting -> vm.toggleSelect(f)
                                        item.isDir -> vm.enter(f)
                                        else -> vm.openFile(f)
                                    }
                                },
                                onLongClick = { if (selecting) vm.toggleSelect(f) else vm.startSelect(f) }
                            )
                    )
                }
            }
        }
    }

    newDlg?.let { folder ->
        TextPrompt(if (folder) "New folder" else "New file", "Name", confirm = "Create",
            onDismiss = { newDlg = null }) { newDlg = null; vm.createEntry(it, folder) }
    }
    renaming?.let { f ->
        TextPrompt("Rename", "New name", initial = f.name, confirm = "Rename",
            onDismiss = { renaming = null }) { renaming = null; vm.rename(f, it) }
    }
    deleting?.let { list ->
        val title = if (list.size == 1) "Delete ${list[0].name}?" else "Delete ${list.size} items?"
        val hasDir = list.any { it.isDirectory }
        ConfirmDialog(title, if (hasDir) "Folders and everything in them will be removed. This cannot be undone." else "This cannot be undone.",
            onDismiss = { deleting = null }) { deleting = null; vm.deleteFiles(list) }
    }
}

// ------------------------------------------------------------------ Git

@Composable
fun GitTab(vm: AppViewModel) {
    var msg by rememberSaveable { mutableStateOf("") }
    var branchMenu by remember { mutableStateOf(false) }
    var newBranch by remember { mutableStateOf(false) }
    val st = vm.status
    val dirty = st?.changes?.isNotEmpty() == true

    LazyColumn(
        Modifier.fillMaxSize(), contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        if (vm.gitMissing) item {
            Card(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("This folder has no .git data (it was probably removed with rm).", style = MaterialTheme.typography.titleSmall)
                    Text("Run git init to start a new repository here, or go back to Home and delete this folder.", style = MaterialTheme.typography.bodySmall)
                    Button(onClick = { vm.initRepo() }) { Text("git init") }
                }
            }
        }
        item {
            Card(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Box {
                            AssistChip(
                                onClick = { vm.loadBranches(); branchMenu = true },
                                leadingIcon = { Icon(Icons.Default.AccountTree, null, Modifier.size(18.dp)) },
                                trailingIcon = { Icon(Icons.Default.ArrowDropDown, null, Modifier.size(18.dp)) },
                                label = { Text(st?.branch ?: "…") }
                            )
                            DropdownMenu(expanded = branchMenu, onDismissRequest = { branchMenu = false }) {
                                vm.branches.forEach { b ->
                                    DropdownMenuItem(text = { Text(b) }, onClick = { branchMenu = false; vm.switchBranch(b) })
                                }
                                MItem("New branch…", Icons.Default.Add) { branchMenu = false; newBranch = true }
                            }
                        }
                        Spacer(Modifier.width(12.dp))
                        Icon(Icons.Default.ArrowUpward, "Ahead", Modifier.size(16.dp))
                        Text("${st?.ahead ?: 0}", fontFamily = FontFamily.Monospace)
                        Spacer(Modifier.width(10.dp))
                        Icon(Icons.Default.ArrowDownward, "Behind", Modifier.size(16.dp))
                        Text("${st?.behind ?: 0}", fontFamily = FontFamily.Monospace)
                    }
                    Text(st?.remote?.ifBlank { "No remote 'origin'" } ?: "", style = MaterialTheme.typography.bodySmall, maxLines = 1)
                }
            }
        }
        item {
            OutlinedTextField(
                value = msg, onValueChange = { msg = it }, label = { Text("Commit message") },
                modifier = Modifier.fillMaxWidth(), minLines = 1, maxLines = 4
            )
        }
        item {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = { vm.commit(msg.ifBlank { "Update from CodeBox" }); msg = "" }, enabled = dirty, modifier = Modifier.weight(1f)) { IconLabel(Icons.Default.Check, "Commit") }
                Button(onClick = { vm.sync(msg); msg = "" }, modifier = Modifier.weight(1f)) { IconLabel(Icons.Default.Sync, "Sync") }
            }
        }
        item {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick = { vm.pull() }, contentPadding = PaddingValues(horizontal = 6.dp), modifier = Modifier.weight(1f)) { IconLabel(Icons.Default.Download, "Pull") }
                OutlinedButton(onClick = { vm.push() }, contentPadding = PaddingValues(horizontal = 6.dp), modifier = Modifier.weight(1f)) { IconLabel(Icons.Default.Upload, "Push") }
                OutlinedButton(onClick = { vm.fetch() }, contentPadding = PaddingValues(horizontal = 6.dp), modifier = Modifier.weight(1f)) { IconLabel(Icons.Default.CloudDownload, "Fetch") }
            }
        }
        item {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick = { vm.showLog() }, contentPadding = PaddingValues(horizontal = 6.dp), modifier = Modifier.weight(1f)) { IconLabel(Icons.Default.History, "Log") }
                OutlinedButton(onClick = { vm.showDiff() }, contentPadding = PaddingValues(horizontal = 6.dp), modifier = Modifier.weight(1f)) { IconLabel(Icons.Default.Difference, "Diff") }
                OutlinedButton(onClick = { vm.refreshStatus() }, contentPadding = PaddingValues(horizontal = 6.dp), modifier = Modifier.weight(1f)) { IconLabel(Icons.Default.Info, "Status") }
            }
        }
        item {
            Text(
                if (st == null) "Reading status…" else if (!dirty) "Working tree clean" else "Changes (${st.changes.size})",
                style = MaterialTheme.typography.titleSmall
            )
        }
        items(st?.changes.orEmpty(), key = { it.code + it.path }) { c ->
            Row {
                Text(c.code, fontFamily = FontFamily.Monospace, fontWeight = FontWeight.Bold, fontSize = 13.sp)
                Spacer(Modifier.width(10.dp))
                Text(c.path, fontFamily = FontFamily.Monospace, fontSize = 13.sp)
            }
        }
    }

    if (newBranch) TextPrompt("New branch", "Branch name", confirm = "Create & switch",
        onDismiss = { newBranch = false }) { newBranch = false; vm.switchBranch(it, create = true) }
    vm.gitOutput?.let { OutputDialog("Output", it) { vm.gitOutput = null } }
}

// ------------------------------------------------------------------ Terminal

@Composable
fun TerminalTab(vm: AppViewModel) {
    val list = rememberLazyListState()
    LaunchedEffect(vm.term.size) { if (vm.term.isNotEmpty()) list.scrollToItem(vm.term.size - 1) }

    Column(Modifier.fillMaxSize()) {
        Row(
            Modifier.horizontalScroll(rememberScrollState()).padding(horizontal = 12.dp, vertical = 4.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically
        ) {
            FilterChip(selected = !vm.termuxMode, onClick = { vm.switchTermux(false) }, label = { Text("CodeBox shell") })
            FilterChip(selected = vm.termuxMode, onClick = { vm.switchTermux(true) }, label = { Text("Termux") })
            AssistChip(onClick = { vm.termuxDialog = true }, label = { Text("Termux setup") })
        }
        // One SelectionContainer PER line (not around the LazyColumn): selecting across a scrolling lazy list crashes Compose.
        LazyColumn(
            state = list,
            modifier = Modifier.weight(1f).fillMaxWidth().background(MaterialTheme.colorScheme.surfaceContainer),
            contentPadding = PaddingValues(10.dp)
        ) {
            items(vm.term.size) { i ->
                val t = vm.term.getOrNull(i) ?: return@items
                SelectionContainer {
                    Text(
                        t.text, fontFamily = FontFamily.Monospace, fontSize = 12.sp, lineHeight = 16.sp,
                        color = when (t.kind) {
                            0 -> MaterialTheme.colorScheme.primary
                            2 -> MaterialTheme.colorScheme.error
                            else -> MaterialTheme.colorScheme.onSurface
                        }
                    )
                }
            }
        }
    }
}

/** Ô nhập lệnh — đặt trong bottomBar của Scaffold nên luôn nằm sát đáy, không bị thanh điều hướng/bàn phím che. */
@Composable
fun TerminalInputBar(vm: AppViewModel, input: String, onInput: (String) -> Unit) {
    var hIdx by remember { mutableIntStateOf(-1) }

    fun submit() {
        val l = input
        onInput(""); hIdx = -1
        vm.runCommand(l)
    }

    Column(Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.surface)) {
        Row(
            Modifier.horizontalScroll(rememberScrollState()).padding(horizontal = 8.dp, vertical = 4.dp),
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            listOf("|", "/", "-", "~", "*", ">", "&&", "\"", "'", "git status", "ls -la", "pkg install ").forEach { k ->
                AssistChip(onClick = { onInput(input + k) }, label = { Text(k, fontFamily = FontFamily.Monospace) })
            }
            AssistChip(onClick = {
                if (vm.history.isNotEmpty()) {
                    hIdx = if (hIdx < 0) vm.history.size - 1 else maxOf(0, hIdx - 1)
                    onInput(vm.history[hIdx])
                }
            }, leadingIcon = { Icon(Icons.Default.History, null, Modifier.size(18.dp)) }, label = { Text("history") })
        }
        Text(vm.prompt, Modifier.padding(horizontal = 12.dp), fontFamily = FontFamily.Monospace, fontSize = 12.sp, maxLines = 1)
        Row(Modifier.padding(horizontal = 8.dp, vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            OutlinedTextField(
                value = input, onValueChange = onInput,
                modifier = Modifier.weight(1f), singleLine = true, enabled = !vm.termBusy,
                placeholder = { Text(if (vm.termBusy) "running…" else "command") },
                textStyle = androidx.compose.ui.text.TextStyle(fontFamily = FontFamily.Monospace, fontSize = 14.sp),
                keyboardOptions = KeyboardOptions(
                    capitalization = KeyboardCapitalization.None, autoCorrectEnabled = false,
                    keyboardType = KeyboardType.Ascii, imeAction = ImeAction.Send
                ),
                keyboardActions = KeyboardActions(onSend = { submit() })
            )
            IconButton(onClick = { submit() }, enabled = !vm.termBusy) { Icon(Icons.AutoMirrored.Filled.Send, "Run") }
        }
    }
}

// ------------------------------------------------------------------ Build

@Composable
fun BuildTab(vm: AppViewModel) {
    var showFull by remember { mutableStateOf(false) }
    var deleteRun by remember { mutableStateOf<GhRun?>(null) }
    val clipboard = LocalClipboardManager.current
    val uri = LocalUriHandler.current
    LaunchedEffect(vm.current) { if (vm.runs.isEmpty()) vm.loadRuns() }

    // live updates while a run is queued / in progress: poll every 5 s and tick the elapsed clock every second
    val anyActive = vm.runs.any { it.status != "completed" }
    var now by remember { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(anyActive, vm.current) { while (anyActive) { delay(5000); vm.loadRuns(quiet = true) } }
    LaunchedEffect(anyActive) { while (anyActive) { delay(1000); now = System.currentTimeMillis() } }

    val sel = vm.runs.firstOrNull { it.id == vm.selectedRun }
    val bv = vm.buildView
    val lines = if (bv == null) emptyList() else if (showFull) bv.full else bv.errors

    val save = rememberLauncherForActivityResult(CreateTypedDocument()) { u ->
        if (u != null) vm.saveText(u, lines.joinToString("\n"))
    }

    Column(Modifier.fillMaxSize()) {
        Row(Modifier.padding(start = 16.dp, end = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            Text("GitHub Actions runs", Modifier.weight(1f), style = MaterialTheme.typography.titleSmall)
            IconButton(onClick = { vm.runWorkflow() }) { Icon(Icons.Default.PlayArrow, "Run workflow") }
            var clean by remember { mutableStateOf(false) }
            TextButton(onClick = { clean = true }) { Text("Clear failed") }
            if (clean) ConfirmDialog("Delete failed runs?", "All cancelled, failed and timed-out runs of this repository, with their logs and artifacts, will be deleted. This cannot be undone.",
                onDismiss = { clean = false }) { clean = false; vm.deleteBadRuns() }
            val ask = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { }
            LaunchedEffect(Unit) { if (android.os.Build.VERSION.SDK_INT >= 33) ask.launch("android.permission.POST_NOTIFICATIONS") }
            IconButton(onClick = { vm.loadRuns() }) { Icon(Icons.Default.Refresh, "Refresh") }
        }
        if (vm.loadingRuns || vm.loadingLog) LinearProgressIndicator(Modifier.fillMaxWidth())
        if (vm.runs.isEmpty() && !vm.loadingRuns) Text("No runs loaded. Push a commit to trigger the workflow, then refresh.", Modifier.padding(16.dp))
        LazyRow(contentPadding = PaddingValues(horizontal = 12.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            items(vm.runs, key = { it.id }) { r ->
                val look = runLook(r)
                val picked = vm.selectedRun == r.id
                FilterChip(
                    selected = picked, onClick = { vm.loadBuild(r) },
                    leadingIcon = { StatusIcon(look) },
                    label = { Column(Modifier.padding(vertical = 4.dp)) { Text("${r.workflow} · ${r.sha}"); Text(localTime(r.created), style = MaterialTheme.typography.labelSmall) } },
                    colors = FilterChipDefaults.filterChipColors(
                        containerColor = look.color.copy(alpha = 0.10f),
                        selectedContainerColor = look.color.copy(alpha = 0.28f)
                    ),
                    border = BorderStroke(if (picked) 2.dp else 1.dp, look.color.copy(alpha = if (picked) 1f else 0.5f))
                )
            }
        }

        if (sel != null) {
            val look = runLook(sel)
            Row(Modifier.padding(horizontal = 16.dp, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                StatusIcon(look, 22.dp)
                Spacer(Modifier.width(8.dp))
                Text(look.label, color = look.color, style = MaterialTheme.typography.titleSmall)
                Text("  ·  ${sel.title}", maxLines = 1, style = MaterialTheme.typography.bodySmall)
            }
            // actions for the selected run
            Row(
                Modifier.horizontalScroll(rememberScrollState()).padding(horizontal = 12.dp, vertical = 6.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically
            ) {
                if (sel.status != "completed") {
                    AssistChip(onClick = { vm.runAction(sel, "cancel") }, leadingIcon = { Icon(Icons.Default.Stop, null, Modifier.size(18.dp)) }, label = { Text("Cancel run") })
                } else {
                    AssistChip(onClick = { vm.runAction(sel, "rerun") }, leadingIcon = { Icon(Icons.Default.Replay, null, Modifier.size(18.dp)) }, label = { Text("Re-run") })
                    if (sel.conclusion == "failure") AssistChip(onClick = { vm.runAction(sel, "rerunFailed") }, leadingIcon = { Icon(Icons.Default.Replay, null, Modifier.size(18.dp)) }, label = { Text("Re-run failed") })
                }
                AssistChip(onClick = { if (sel.htmlUrl.isNotBlank()) uri.openUri(sel.htmlUrl) }, leadingIcon = { Icon(Icons.AutoMirrored.Filled.OpenInNew, null, Modifier.size(18.dp)) }, label = { Text("GitHub") })
                AssistChip(onClick = { deleteRun = sel }, leadingIcon = { Icon(Icons.Default.Delete, null, Modifier.size(18.dp)) }, label = { Text("Delete") })
            }
        }

        if (sel != null && sel.status != "completed") {
            // clear progress for a running build: current step, step counter, elapsed time
            val steps = vm.runJobs.flatMap { it.steps }
            val done = steps.count { it.status == "completed" }
            val current = steps.firstOrNull { it.status == "in_progress" }
            val elapsed = runCatching { (now - Instant.parse(sel.created).toEpochMilli()) / 1000 }.getOrDefault(0L).coerceAtLeast(0L)
            Card(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 6.dp)) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        if (sel.status == "queued" || steps.isEmpty()) "Queued — waiting for a runner" else "Running: ${current?.name ?: "preparing next step"}",
                        style = MaterialTheme.typography.titleSmall
                    )
                    if (steps.isNotEmpty()) {
                        val f by animateFloatAsState(done.toFloat() / steps.size, label = "stepProgress")
                        LinearProgressIndicator(progress = { f }, modifier = Modifier.fillMaxWidth())
                        Text("Step $done of ${steps.size} · ${etaText(elapsed)} elapsed", style = MaterialTheme.typography.bodySmall)
                    } else {
                        LinearProgressIndicator(Modifier.fillMaxWidth())
                        Text("${etaText(elapsed)} elapsed", style = MaterialTheme.typography.bodySmall)
                    }
                    Text("The log appears here automatically when the run finishes.", style = MaterialTheme.typography.bodySmall)
                }
            }
        }

        if (bv != null && sel != null && sel.status == "completed") {
            Row(
                Modifier.horizontalScroll(rememberScrollState()).padding(12.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically
            ) {
                FilterChip(selected = !showFull, onClick = { showFull = false }, label = { Text("Errors (${bv.errors.size})") })
                FilterChip(selected = showFull, onClick = { showFull = true }, label = { Text("Full log") })
                AssistChip(
                    onClick = { save.launch("build-${bv.runId}-${if (showFull) "full-log" else "errors"}.txt" to "text/plain") },
                    enabled = lines.isNotEmpty(), leadingIcon = { Icon(Icons.Default.Download, null, Modifier.size(18.dp)) }, label = { Text("Download") }
                )
                AssistChip(
                    onClick = { clipboard.setText(AnnotatedString(lines.joinToString("\n"))); vm.snack = "Copied ${lines.size} line(s)" },
                    enabled = lines.isNotEmpty(), leadingIcon = { Icon(Icons.Default.ContentCopy, null, Modifier.size(18.dp)) }, label = { Text("Copy all") }
                )
            }
            if (lines.isEmpty()) Text("No errors found in this run's log.", Modifier.padding(16.dp))
            LogView(
                lines, Modifier.weight(1f).fillMaxWidth(),
                isError = { !showFull || it.startsWith("e: ") || it.contains("error", ignoreCase = true) }
            )
        }
    }

    deleteRun?.let { r ->
        ConfirmDialog("Delete this run?", "${r.title} (${r.sha}) and its logs will be removed from GitHub.",
            onDismiss = { deleteRun = null }) { deleteRun = null; vm.runAction(r, "delete") }
    }
    if (vm.workflowChoices.isNotEmpty()) {
        FormDialog("Run which workflow?", onDismiss = { vm.workflowChoices = emptyList() }) {
            vm.workflowChoices.forEach { w ->
                OutlinedButton(onClick = { vm.dispatchWorkflow(w) }, modifier = Modifier.fillMaxWidth()) { Text(w.name) }
            }
        }
    }
    vm.workflowForm?.let { WorkflowRunDialog(vm, it) }
}


// ------------------------------------------------------------------ Downloads (releases + Actions artifacts)

@Composable
fun DownloadsTab(vm: AppViewModel) {
    var artifactsMode by rememberSaveable { mutableStateOf(false) }
    // kept in rememberSaveable: the system file picker can outlive the activity, and the target must survive that
    var tPath by rememberSaveable { mutableStateOf("") }
    var tName by rememberSaveable { mutableStateOf("") }
    var tSize by rememberSaveable { mutableStateOf(0L) }
    var delRelease by remember { mutableStateOf<GhRelease?>(null) }
    var delArtifact by remember { mutableStateOf<GhArtifact?>(null) }
    var menuId by remember { mutableStateOf<Long?>(null) }
    val uri = LocalUriHandler.current
    val save = rememberLauncherForActivityResult(CreateTypedDocument()) { u ->
        if (u != null && tPath.isNotBlank()) vm.downloadTo(tPath, tName, u, tSize)
    }
    LaunchedEffect(vm.current, artifactsMode) {
        if (artifactsMode) { if (vm.artifacts.isEmpty()) vm.loadArtifacts() } else if (vm.releases.isEmpty()) vm.loadReleases()
    }
    fun start(path: String, name: String, size: Long) {
        tPath = path; tName = name; tSize = size
        save.launch(name to mimeFor(name))
    }
    val idle = vm.download == null

    Column(Modifier.fillMaxSize()) {
        Row(Modifier.padding(start = 12.dp, end = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            FilterChip(selected = !artifactsMode, onClick = { artifactsMode = false }, label = { Text("Releases") })
            Spacer(Modifier.width(8.dp))
            FilterChip(selected = artifactsMode, onClick = { artifactsMode = true }, label = { Text("Actions artifacts") })
            Spacer(Modifier.weight(1f))
            IconButton(onClick = { if (artifactsMode) vm.loadArtifacts() else vm.loadReleases() }) { Icon(Icons.Default.Refresh, "Refresh") }
        }
        if (vm.loadingReleases || vm.loadingArtifacts) LinearProgressIndicator(Modifier.fillMaxWidth())
        LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(bottom = 120.dp)) {
            if (!artifactsMode) {
                if (vm.releases.isEmpty() && !vm.loadingReleases) item { Text("No releases loaded.", Modifier.padding(16.dp)) }
                vm.releases.forEach { r ->
                    item(key = "r${r.id}") {
                        Row(Modifier.padding(start = 16.dp, top = 12.dp, end = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                            Column(Modifier.weight(1f)) {
                                Text(
                                    (r.name.ifBlank { r.tag }) + (if (r.prerelease) "  (pre-release)" else ""),
                                    style = MaterialTheme.typography.titleSmall
                                )
                                Text(r.tag + " · " + localTime(r.date), style = MaterialTheme.typography.bodySmall)
                                if (r.assets.isEmpty()) Text("No files attached", style = MaterialTheme.typography.bodySmall)
                            }
                            Box {
                                IconButton(onClick = { menuId = r.id }) { Icon(Icons.Default.MoreVert, "Release actions") }
                                DropdownMenu(expanded = menuId == r.id, onDismissRequest = { menuId = null }) {
                                    MItem("Open on GitHub", Icons.AutoMirrored.Filled.OpenInNew) { menuId = null; if (r.htmlUrl.isNotBlank()) uri.openUri(r.htmlUrl) }
                                    MItem("Delete release…", Icons.Default.Delete) { menuId = null; delRelease = r }
                                }
                            }
                        }
                    }
                    items(r.assets, key = { "a${it.id}" }) { a ->
                        ListItem(
                            headlineContent = { Text(a.name, maxLines = 2) },
                            supportingContent = { Text(FileOps.humanSize(a.size) + " · " + localTime(r.date)) },
                            trailingContent = {
                                IconButton(onClick = { vm.assetPath(a)?.let { start(it, a.name, a.size) } }, enabled = idle) { Icon(Icons.Default.Download, "Download") }
                            }
                        )
                    }
                }
            } else {
                if (vm.artifacts.isEmpty() && !vm.loadingArtifacts) item { Text("No artifacts loaded.", Modifier.padding(16.dp)) }
                vm.artifacts.groupBy { it.runId }.forEach { (runId, group) ->
                  val run = vm.artifactRuns[runId]
                  item(key = "w$runId") {
                    Column(Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.surfaceVariant).padding(horizontal = 16.dp, vertical = 8.dp)) {
                        Text(run?.workflow ?: "Run #$runId", style = MaterialTheme.typography.titleSmall)
                        Text(localTime(run?.created ?: group.first().date) + (run?.let { " · ${it.sha} · ${it.title}" } ?: ""),
                            style = MaterialTheme.typography.bodySmall, maxLines = 2)
                    }
                  }
                  items(group, key = { it.id }) { a ->
                    ListItem(
                        headlineContent = { Text(a.name, maxLines = 2) },
                        supportingContent = {
                            Text(
                                FileOps.humanSize(a.size) + " · " + localTime(a.date) +
                                    (if (a.branch.isNotBlank()) " · ${a.branch}" else "") + if (a.expired) " · expired" else ""
                            )
                        },
                        trailingContent = {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                IconButton(
                                    onClick = { vm.artifactPath(a)?.let { start(it, a.name + ".zip", a.size) } },
                                    enabled = !a.expired && idle
                                ) { Icon(Icons.Default.Download, "Download") }
                                Box {
                                    IconButton(onClick = { menuId = a.id }) { Icon(Icons.Default.MoreVert, "Artifact actions") }
                                    DropdownMenu(expanded = menuId == a.id, onDismissRequest = { menuId = null }) {
                                        MItem("Delete artifact…", Icons.Default.Delete) { menuId = null; delArtifact = a }
                                    }
                                }
                            }
                        }
                    )
                }
                }
            }
        }
    }

    delRelease?.let { r ->
        ConfirmDialog("Delete release?", "${r.name.ifBlank { r.tag }} and its tag \"${r.tag}\" will be deleted from GitHub. This cannot be undone.",
            onDismiss = { delRelease = null }) { delRelease = null; vm.deleteRelease(r) }
    }
    delArtifact?.let { a ->
        ConfirmDialog("Delete artifact?", "${a.name} will be deleted from GitHub. This cannot be undone.",
            onDismiss = { delArtifact = null }) { delArtifact = null; vm.deleteArtifact(a) }
    }
}
