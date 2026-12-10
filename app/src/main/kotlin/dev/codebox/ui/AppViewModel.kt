package dev.codebox.ui

import android.Manifest
import android.app.Application
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.OpenableColumns
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import dev.codebox.data.BuildLog
import dev.codebox.data.CmdResult
import dev.codebox.data.FileOps
import dev.codebox.data.GitHubApi
import dev.codebox.data.GitOps
import dev.codebox.data.GhRun
import dev.codebox.data.GhAsset
import dev.codebox.data.GhArtifact
import dev.codebox.data.GhRelease
import dev.codebox.data.Progress
import dev.codebox.data.RemoteRepo
import dev.codebox.data.RepoStatus
import dev.codebox.data.Shell
import dev.codebox.data.Store
import dev.codebox.data.TermuxBridge
import dev.codebox.data.TermuxLink
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext
import org.eclipse.jgit.lib.ProgressMonitor
import java.io.File

enum class Screen { LOGIN, HOME, WORK }
data class TermLine(val text: String, val kind: Int) // 0 = command, 1 = output, 2 = error
data class Clip(val files: List<File>, val move: Boolean)
data class BuildView(val runId: Long, val title: String, val errors: List<String>, val full: List<String>)

class AppViewModel(app: Application) : AndroidViewModel(app) {
    private val ctx = app
    val store = Store(app)
    val git = GitOps(store)
    private val privateRoot: File = File(app.filesDir, "repos").apply { mkdirs() }.canonicalFile
    /** Folder that holds every cloned repository: app-private by default, /sdcard/CodeBox/repos when shared (needed for Termux). */
    var root: File by mutableStateOf(pickRoot())
    // BusyBox ships as jniLibs/arm64-v8a/libbusybox.so (extracted to nativeLibraryDir, the only place Android lets apps exec from).
    private val busybox: File? = File(app.applicationInfo.nativeLibraryDir, "libbusybox.so").takeIf { it.exists() && it.canExecute() }

    var screen by mutableStateOf(if (store.token != null) Screen.HOME else Screen.LOGIN)
    var busy by mutableStateOf<String?>(null)
    var snack by mutableStateOf<String?>(null)
    var userName by mutableStateOf(store.login)

    var remote by mutableStateOf<List<RemoteRepo>>(emptyList())
    var local by mutableStateOf<List<File>>(emptyList())
    /** Names of folders in [root] that have no .git directory (e.g. after `rm -rf .git`). */
    var noGit by mutableStateOf<Set<String>>(emptySet())
    var current by mutableStateOf<File?>(null)
    /** The open repository's .git directory is gone (Git tab offers `git init`). */
    var gitMissing by mutableStateOf(false)

    // files
    var dir by mutableStateOf(root)
    var entries by mutableStateOf<List<File>>(emptyList())
    var editing by mutableStateOf<File?>(null)

    // multi-select + clipboard (copy / move between folders and repositories)
    var selecting by mutableStateOf(false)
    var selected by mutableStateOf<Set<String>>(emptySet())
    var clip by mutableStateOf<Clip?>(null)

    // dialogs shared by several screens
    var termuxDialog by mutableStateOf(false)
    var storageDialog by mutableStateOf(false)
    var termuxTest by mutableStateOf<String?>(null)
    var termuxMode by mutableStateOf(store.termuxMode)

    // git
    var status by mutableStateOf<RepoStatus?>(null)
    var branches by mutableStateOf<List<String>>(emptyList())
    var gitOutput by mutableStateOf<String?>(null)

    // terminal
    private var shell: Shell? = null
    val term = mutableStateListOf<TermLine>()
    val history = mutableListOf<String>()
    var termBusy by mutableStateOf(false)
    var prompt by mutableStateOf("$")

    // build
    var runs by mutableStateOf<List<GhRun>>(emptyList())
    var buildView by mutableStateOf<BuildView?>(null)

    /** The previous launch never reached [startupOk] (crash loop) - skip auto-opening the last repo. */
    private val crashedLastLaunch: Boolean = store.launching

    /** Called by the UI a few seconds after start-up: the app survived, so clear the crash-loop flag. */
    fun startupOk() {
        store.launching = false
    }


    // ---------- storage location ----------

    fun sharedRoot(): File = File(Environment.getExternalStorageDirectory(), "CodeBox/repos")

    fun sharedAccess(): Boolean =
        if (Build.VERSION.SDK_INT >= 30) Environment.isExternalStorageManager()
        else ctx.checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED

    private fun pickRoot(): File {
        if (store.shared && sharedAccess()) {
            return try { sharedRoot().apply { mkdirs() }.canonicalFile } catch (e: Exception) { privateRoot }
        }
        return privateRoot
    }

    val isShared: Boolean get() = root != privateRoot

    /** Moves every repository folder to shared storage (true) or back to app-private storage (false). */
    fun moveRepos(toShared: Boolean) = bg("Moving repositories…") {
        val target = if (toShared) {
            if (!sharedAccess()) error("Grant all-files access first")
            sharedRoot().apply { mkdirs() }.canonicalFile
        } else privateRoot
        if (target == root) { snack = "Repositories are already there"; return@bg }
        git.release()
        val old = root
        val items = old.listFiles()?.filter { it.isDirectory }.orEmpty()
        val errs = mutableListOf<String>()
        var moved = 0
        for (d in items) {
            busy = "Moving ${d.name}…"
            try { FileOps.moveInto(d, target, busybox = busybox); moved++ } catch (e: Exception) { errs.add("${d.name}: ${e.message}") }
        }
        store.shared = toShared
        root = target
        git.reposRoot = target
        if (screen == Screen.WORK) screen = Screen.HOME
        current = null; shell = null; editing = null; clearSelection()
        scanLocal()
        snack = if (errs.isEmpty()) "Moved $moved repositor${if (moved == 1) "y" else "ies"} to ${target.path}"
        else "Moved $moved, ${errs.size} failed: ${errs.first()}"
    }

    // ---------- Termux ----------

    // lazy: init{} above already opens the last repository, before this declaration would have run
    private val termuxLink: TermuxLink by lazy {
        object : TermuxLink {
            override fun ready(cwd: File): String? = TermuxBridge.problem(ctx, cwd)
            override fun run(script: String, cwd: File, stdin: String?): CmdResult = TermuxBridge.run(ctx, script, cwd, stdin)
        }
    }

    fun switchTermux(on: Boolean) {
        if (on) {
            val why = TermuxBridge.problem(ctx, current ?: root)
            if (why != null) {
                snack = why
                if (!TermuxBridge.installed(ctx) || !TermuxBridge.permitted(ctx)) termuxDialog = true else storageDialog = true
                return
            }
        }
        termuxMode = on
        store.termuxMode = on
        shell?.let { it.useTermux = on; prompt = it.prompt() }
        if (on) term.add(TermLine("Termux mode: every line now runs in Termux's bash (python, node, clang, pkg …). cwd: ${shell?.cwd?.path}", 1))
        else term.add(TermLine("CodeBox shell mode.", 1))
    }

    /** Runs a tiny command in Termux and shows what came back. */
    fun testTermux() = bg("Testing Termux…") {
        val why = TermuxBridge.problem(ctx, null)
        if (why != null) { termuxTest = why; return@bg }
        val r = TermuxBridge.run(ctx, "echo termux-ok; uname -m; (git --version || echo 'git missing: pkg install git') 2>&1 | head -1", null, null, 25)
        termuxTest = (r.out + r.err).trim().ifEmpty { "(empty answer, exit ${r.code})" }
    }

    private fun bg(label: String? = null, block: suspend () -> Unit) {
        viewModelScope.launch(Dispatchers.IO) {
            if (label != null) busy = label
            try {
                block()
            } catch (e: Throwable) {
                snack = e.message ?: e.toString()
            } finally {
                if (label != null) busy = null
            }
        }
    }

    // ---------- account ----------

    fun login(pat: String) = bg("Signing in…") {
        val t = pat.trim()
        val u = GitHubApi.user(t)
        store.token = t
        store.login = u.login
        if (store.gitName.isBlank()) store.gitName = u.name.ifBlank { u.login }
        if (store.gitEmail.isBlank()) store.gitEmail = "${u.id}+${u.login}@users.noreply.github.com"
        userName = u.login
        scanLocal()
        screen = Screen.HOME
        remote = GitHubApi.repos(t)
    }

    fun logout() {
        store.token = null
        remote = emptyList()
        current = null
        screen = Screen.LOGIN
    }

    fun setIdentity(name: String, email: String) {
        store.gitName = name; store.gitEmail = email
        snack = "Git identity saved"
    }

    // ---------- repositories ----------

    /**
     * Lists EVERY folder in the repositories folder - also the ones whose .git is gone. They used to be
     * hidden, so a repo that lost its .git (e.g. after `rm -rf .* *`) could neither be opened, deleted
     * nor cloned again ("Already on device") and only "clear app data" got rid of it.
     */
    fun scanLocal() {
        val dirs = root.listFiles()?.filter { it.isDirectory }?.sortedBy { it.name.lowercase() }.orEmpty()
        noGit = dirs.filter { !File(it, ".git").exists() }.map { it.name }.toSet()
        local = dirs
    }

    fun refreshRepos() = bg("Loading repositories…") {
        scanLocal()
        remote = GitHubApi.repos(store.token ?: error("Not signed in"))
    }

    fun dirNameFor(url: String): String = git.dirNameFor(url)

    fun clone(url: String, name: String = dirNameFor(url)) = bg("Cloning…") {
        val target = File(root, name)
        if (target.exists()) {
            if (File(target, ".git").exists()) {
                snack = "Already on device"
                open(target)
            } else {
                snack = "A folder named ${target.name} exists without Git data - delete it on the Home screen first"
            }
            return@bg
        }
        try {
            git.clone(url.trim(), target, Progress { busy = "Cloning… $it" })
        } catch (e: Throwable) {
            FileOps.deleteTree(target, busybox)
            throw e
        }
        scanLocal()
        open(target)
    }

    fun open(d: File) {
        current = d
        dir = d
        store.lastRepo = d.name
        val sh = Shell(git, root, d, busybox, ctx.filesDir)
        sh.termux = termuxLink
        sh.onEdit = { openFile(it) }
        // Termux mode is only kept when Termux is really usable for this folder.
        if (termuxMode && TermuxBridge.problem(ctx, d) != null) { termuxMode = false; store.termuxMode = false }
        sh.useTermux = termuxMode
        shell = sh
        clearSelection()
        term.clear()
        term.add(TermLine("CodeBox shell — type 'help' for commands. 'edit <file>' opens the editor.", 1))
        history.clear()
        prompt = sh.prompt()
        status = null; runs = emptyList(); buildView = null; editing = null; branches = emptyList()
        screen = Screen.WORK
        refreshFiles()
        refreshStatus()
    }

    fun closeRepo() {
        editing = null
        clearSelection()
        screen = Screen.HOME
        scanLocal()
    }

    /** The open repository vanished (deleted from the terminal, the Files tab or outside the app). */
    private fun repoGone(d: File) {
        if (current?.path == d.path) {
            current = null; shell = null; editing = null; status = null; gitMissing = false
            clearSelection()
            if (screen == Screen.WORK) screen = Screen.HOME
            snack = "${d.name.replace("__", "/")} no longer exists on this device"
        }
        scanLocal()
    }

    /** Deletes a repository folder INCLUDING its .git data - works for broken repos too. */
    fun deleteLocal(f: File) = bg("Deleting…") {
        val failed = deleteLocalNow(f)
        snack = if (failed.isEmpty()) "Deleted ${f.name.replace("__", "/")}"
        else "Could not remove everything: ${failed.first()}"
    }

    private fun deleteLocalNow(f: File): List<String> {
        val wasOpen = current?.canonicalPath == f.canonicalPath
        git.release()
        val failed = FileOps.deleteTree(f, busybox)
        if (wasOpen) {
            current = null; shell = null; editing = null; status = null; clearSelection()
            if (screen == Screen.WORK) screen = Screen.HOME
        }
        scanLocal()
        return failed
    }

    /** Local folder name CodeBox uses for a GitHub repository ("owner/repo" -> "owner__repo"). */
    fun localFor(r: RemoteRepo): File? = local.firstOrNull { it.name == r.fullName.replace("/", "__") }

    /** The GitHub repository that belongs to a local folder (matched by name among the account's repositories). */
    fun remoteFor(f: File): RemoteRepo? = remote.firstOrNull { it.fullName.replace("/", "__") == f.name }

    /**
     * Deletes a repository on GitHub (permanent) and/or on this device. GitHub goes first: if it fails
     * (e.g. token without delete_repo) nothing local is touched.
     */
    fun deleteRepo(localDir: File?, remoteRepo: RemoteRepo?) = bg("Deleting…") {
        val msgs = mutableListOf<String>()
        if (remoteRepo != null) {
            GitHubApi.deleteRepo(store.token ?: error("Not signed in"), remoteRepo.fullName)
            remote = remote.filter { it.fullName != remoteRepo.fullName }
            msgs.add("Deleted ${remoteRepo.fullName} on GitHub")
        }
        if (localDir != null) {
            val failed = deleteLocalNow(localDir)
            msgs.add(if (failed.isEmpty()) "removed from this device" else "local folder not fully removed: ${failed.first()}")
        }
        snack = msgs.joinToString(", ")
    }

    /** Creates a new repository: always on this device, optionally on GitHub too (then the first commit is pushed). */
    fun createRepo(name: String, description: String, isPrivate: Boolean, onGithub: Boolean) = bg("Creating…") {
        val n = name.trim()
        require(Regex("[A-Za-z0-9._-]{1,100}").matches(n) && n != "." && n != "..") { "Name may only contain letters, digits, '.', '_' and '-'" }
        val token = store.token ?: error("Not signed in")
        val owner = store.login.ifBlank { error("Not signed in") }
        val target = File(root, "${owner}__$n")
        if (target.exists()) error("A repository named $owner/$n already exists on this device")
        var remoteUrl: String? = null
        if (onGithub) {
            busy = "Creating on GitHub…"
            val r = GitHubApi.createRepo(token, n, description, isPrivate)
            remoteUrl = r.cloneUrl
            remote = listOf(r) + remote.filter { it.fullName != r.fullName }
        }
        busy = "Initializing…"
        try {
            git.createNew(target, n, remoteUrl, Progress { busy = "Pushing… $it" })
        } catch (e: Throwable) {
            // GitHub repo exists but the push failed: keep the local repo so the user can retry with Push.
            scanLocal()
            if (target.exists() && File(target, ".git").exists()) { open(target); throw java.io.IOException("Created, but first push failed: ${e.message}") }
            throw e
        }
        scanLocal()
        open(target)
        snack = if (onGithub) "Created $owner/$n on GitHub and on this device" else "Created $owner/$n on this device"
    }

    fun initRepo() = bg("Initializing…") {
        val d = current ?: return@bg
        val r = git.cli(listOf("init"), d)
        snack = (r.out + r.err).trim()
        refreshBlocking(d)
        scanLocal()
    }

    // ---------- files ----------

    fun refreshFiles() {
        val c = current
        if (c != null && !c.exists()) { repoGone(c); return }
        if (!dir.exists()) dir = c ?: root
        val d = dir
        entries = d.listFiles()?.filter { it.name != ".git" }
            ?.sortedWith(compareBy({ !it.isDirectory }, { it.name.lowercase() })).orEmpty()
        // forget selected items that no longer exist
        if (selected.isNotEmpty()) {
            val still = selected.filter { File(it).exists() }.toSet()
            if (still != selected) { selected = still; if (still.isEmpty()) selecting = false }
        }
    }

    fun enter(f: File) { clearSelection(); dir = f; refreshFiles() }

    fun atRoot(): Boolean = dir.canonicalPath == current?.canonicalPath

    fun up() {
        val c = current ?: return
        if (!atRoot()) { clearSelection(); dir = dir.parentFile ?: c; refreshFiles() }
    }

    fun relPath(): String {
        val c = current ?: return ""
        return "/" + dir.relativeTo(c).path
    }

    fun createEntry(name: String, folder: Boolean) = bg {
        require(name.isNotBlank() && !name.contains('/')) { "Invalid name" }
        val f = File(dir, name.trim())
        if (f.exists()) error("Already exists: $name")
        if (folder) f.mkdirs() else f.createNewFile()
        afterChange()
    }

    fun rename(f: File, newName: String) = bg {
        require(newName.isNotBlank() && !newName.contains('/')) { "Invalid name" }
        val t = File(f.parentFile, newName.trim())
        if (t.exists()) error("Already exists: $newName")
        if (!f.renameTo(t)) error("Rename failed")
        afterChange()
    }

    fun deleteFiles(list: List<File>) = bg("Deleting…") {
        git.release()
        val errs = mutableListOf<String>()
        for (f in list) errs += FileOps.deleteTree(f, busybox)
        clearSelection()
        snack = if (errs.isEmpty()) "Deleted ${list.size} item(s)" else "Some items could not be deleted: ${errs.first()}"
        afterChange()
    }

    // ----- multi-select, copy, move -----

    fun startSelect(f: File) { selecting = true; selected = setOf(f.path) }

    fun toggleSelect(f: File) {
        selected = if (f.path in selected) selected - f.path else selected + f.path
        if (selected.isEmpty()) selecting = false
    }

    fun selectAll() { selecting = true; selected = entries.map { it.path }.toSet() }

    fun clearSelection() { selecting = false; selected = emptySet() }

    fun selectedFiles(): List<File> = entries.filter { it.path in selected }

    fun copySelected(move: Boolean) {
        val fs = selectedFiles()
        if (fs.isEmpty()) return
        clip = Clip(fs, move)
        clearSelection()
        snack = "${fs.size} item(s) ${if (move) "ready to move" else "copied"} - open the destination folder and tap Paste"
    }

    fun clipOne(f: File, move: Boolean) {
        clip = Clip(listOf(f), move)
        snack = "${f.name} ${if (move) "ready to move" else "copied"} - open the destination folder and tap Paste"
    }

    fun clearClip() { clip = null }

    fun paste() = bg("Pasting…") {
        val c = clip ?: return@bg
        val dst = dir
        val errs = mutableListOf<String>()
        var ok = 0
        for (f in c.files) {
            try {
                if (c.move) {
                    if (f.parentFile?.canonicalPath == dst.canonicalPath) { ok++; continue } // already here
                    FileOps.moveInto(f, dst, busybox = busybox)
                } else {
                    FileOps.copyInto(f, dst)
                }
                ok++
            } catch (e: Exception) {
                errs.add("${f.name}: ${e.message}")
            }
        }
        if (c.move && errs.isEmpty()) clip = null
        snack = (if (c.move) "Moved" else "Copied") + " $ok of ${c.files.size}" + if (errs.isEmpty()) "" else " - ${errs.first()}"
        afterChange()
    }

    // ----- nested repositories -----

    fun isNestedRepo(f: File): Boolean = f.isDirectory && File(f, ".git").exists()

    /** Moves a repository that sits INSIDE the open project up to the top level, as its own repository. */
    fun promoteNested(f: File) = bg("Moving…") {
        val origin = runCatching { git.originUrl(f) }.getOrNull()
        val name = if (!origin.isNullOrBlank()) git.dirNameFor(origin) else f.name
        git.release()
        val t = FileOps.moveInto(f, root, name, busybox)
        scanLocal()
        snack = "Moved to the repository list as ${t.name.replace("__", "/")}"
        afterChange()
    }

    private fun afterChange() {
        refreshFiles()
        current?.let { c ->
            gitMissing = c.exists() && !File(c, ".git").exists()
            if (!gitMissing) runCatching { status = git.status(c) }
        }
    }

    suspend fun load(f: File): String = withContext(Dispatchers.IO) { f.readText() }

    fun openFile(f: File) {
        when {
            f.length() > 3_000_000 -> snack = "Too large for the editor (>3 MB) — use Export or the terminal"
            !FileOps.isProbablyText(f) -> snack = "Binary file — use Export to download it"
            else -> editing = f
        }
    }

    fun saveFile(f: File, text: String) = bg {
        f.writeText(text)
        snack = "Saved ${f.name}"
        afterChange()
    }

    private fun displayName(uri: Uri): String {
        ctx.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
            if (c.moveToFirst()) return c.getString(0)
        }
        return uri.lastPathSegment?.substringAfterLast('/') ?: "file"
    }

    fun importUris(uris: List<Uri>) = bg("Importing…") {
        for (u in uris) {
            val name = displayName(u).replace('/', '_')
            val out = File(dir, name)
            ctx.contentResolver.openInputStream(u)?.use { i -> out.outputStream().use { o -> i.copyTo(o) } }
        }
        snack = "Imported ${uris.size} file(s)"
        afterChange()
    }

    fun exportTo(f: File, uri: Uri) = bg("Exporting…") {
        val os = ctx.contentResolver.openOutputStream(uri) ?: error("Cannot write there")
        if (f.isDirectory) FileOps.zip(os, listOf(f to f.name))
        else os.use { o -> f.inputStream().use { it.copyTo(o) } }
        snack = "Exported ${f.name}"
    }

    /** Writes [text] to a user-chosen document (used by the "Download log / errors" button). */
    fun saveText(uri: Uri, text: String) = bg("Saving…") {
        val os = ctx.contentResolver.openOutputStream(uri) ?: error("Cannot write there")
        os.use { it.write(text.toByteArray(Charsets.UTF_8)) }
        snack = "Saved ${text.lines().size} line(s)"
    }

    fun extract(f: File) = bg("Extracting…") {
        val target = File(f.parentFile, f.nameWithoutExtension)
        // strip = true: a GitHub "Repo-main.zip" holds ONE top folder; without stripping it every extract
        // produced an extra nested "Repo-main/Repo-main" level.
        val n = FileOps.unzip(f, target, strip = true)
        snack = "Extracted $n file(s) to ${target.name}/"
        afterChange()
    }

    fun zipFolder(f: File) = bg("Zipping…") {
        val out = File(f.parentFile, f.name + ".zip")
        FileOps.zip(out.outputStream(), listOf(f to f.name), out)
        snack = "Created ${out.name}"
        afterChange()
    }

    // ---------- git ----------

    private fun refreshBlocking(d: File?) {
        if (d == null) return
        if (!d.exists()) { repoGone(d); return }
        refreshFiles()
        gitMissing = !File(d, ".git").exists()
        status = if (gitMissing) null else try { git.status(d) } catch (e: Throwable) { status }
    }

    fun refreshStatus() {
        val d = current ?: return
        bg { refreshBlocking(d) }
    }

    // One git operation at a time: a double-tap on Sync/Push used to start two pushes, which
    // made GitHub Actions cancel the first run (shown as an error) and could race with commit.
    private val gitLock = Mutex()

    private fun gitTask(label: String, op: (File, ProgressMonitor) -> String) {
        val d = current ?: return
        if (!gitLock.tryLock()) { snack = "Another git operation is still running…"; return }
        bg(label) {
            try {
                snack = op(d, Progress { busy = "$label $it" }).trim().take(600).ifEmpty { "Done" }
            } finally {
                refreshBlocking(d)
                gitLock.unlock()
            }
        }
    }

    fun pull() = gitTask("Pulling…") { d, p -> git.pull(d, p) }
    fun push() = gitTask("Pushing…") { d, p -> git.push(d, p) }
    fun fetch() = gitTask("Fetching…") { d, p -> git.fetch(d, p) }
    fun commit(msg: String) = gitTask("Committing…") { d, _ -> git.commitAll(d, msg) }

    /** Commit local changes (if any), pull, then push. */
    fun sync(msg: String) = gitTask("Syncing…") { d, p ->
        val sb = StringBuilder()
        if (git.status(d).changes.isNotEmpty()) sb.append(git.commitAll(d, msg.ifBlank { "Update from CodeBox" })).append('\n')
        try {
            sb.append(git.pull(d, p)).append('\n')
        } catch (e: Exception) {
            // Keep the commit info visible and do not push a half-merged state.
            throw java.io.IOException("$sb(committed locally, but NOT pushed)\n${e.message}")
        }
        sb.append(git.push(d, p))
        sb.toString()
    }

    fun loadBranches() {
        val d = current ?: return
        bg { branches = git.branches(d) }
    }

    fun switchBranch(name: String, create: Boolean = false) =
        gitTask("Switching…") { d, _ -> git.switchBranch(d, name, create); "On branch $name" }

    fun showLog() { val d = current ?: return; bg("Reading log…") { gitOutput = git.log(d).ifBlank { "No commits yet" } } }
    fun showDiff() { val d = current ?: return; bg("Reading diff…") { gitOutput = git.diff(d).ifBlank { "No unstaged changes" } } }

    // ---------- terminal ----------

    fun runCommand(line: String) {
        val sh = shell ?: return
        val l = line.trim()
        if (l.isEmpty() || termBusy) return
        history.add(l)
        if (l == "clear") { term.clear(); return }
        term.add(TermLine("${sh.prompt()} $l", 0))
        termBusy = true
        viewModelScope.launch(Dispatchers.IO) {
            val r = try { sh.run(l) } catch (e: Throwable) { CmdResult(err = "error: ${e.message ?: e}\n", code = 1) }
            fun clip(s: String) = if (s.length > 100_000) s.take(100_000) + "\n…[output truncated]" else s
            if (r.out.isNotEmpty()) term.add(TermLine(clip(r.out).trimEnd('\n'), 1))
            if (r.err.isNotEmpty()) term.add(TermLine(clip(r.err).trimEnd('\n'), 2))
            if (term.size > 300) repeat(100) { term.removeAt(0) }
            prompt = sh.prompt()
            termBusy = false
            scanLocal()                 // `git clone` / `rm` in the terminal change the repository list
            refreshBlocking(current)
        }
    }

    // ---------- build logs (GitHub Actions) ----------

    private fun fullName(d: File): String? =
        git.originUrl(d)?.let { Regex("github\\.com[:/]([^/]+/[^/]+?)(?:\\.git)?/?$").find(it)?.groupValues?.get(1) }

    fun loadRuns() {
        val d = current ?: return
        bg("Loading builds…") {
            val name = fullName(d) ?: error("This repository has no GitHub origin")
            runs = GitHubApi.runs(store.token ?: error("Not signed in"), name)
            if (runs.isEmpty()) snack = "No workflow runs yet — push a commit to trigger one"
        }
    }

    // ---------- releases & artifacts ----------

    var releases by mutableStateOf<List<GhRelease>>(emptyList())
    var artifacts by mutableStateOf<List<GhArtifact>>(emptyList())

    fun loadReleases() {
        val d = current ?: return
        bg("Loading releases…") {
            val name = fullName(d) ?: error("This repository has no GitHub origin")
            releases = GitHubApi.releases(store.token ?: error("Not signed in"), name)
            if (releases.isEmpty()) snack = "No releases in this repository"
        }
    }

    fun loadArtifacts() {
        val d = current ?: return
        bg("Loading artifacts…") {
            val name = fullName(d) ?: error("This repository has no GitHub origin")
            artifacts = GitHubApi.artifacts(store.token ?: error("Not signed in"), name)
            if (artifacts.isEmpty()) snack = "No artifacts in this repository"
        }
    }

    private fun repoFullName(): String? = (current?.let { runCatching { fullName(it) }.getOrNull() }).also { if (it == null) snack = "This repository has no GitHub origin" }
    fun assetPath(a: GhAsset): String? = repoFullName()?.let { GitHubApi.assetPath(it, a.id) }
    fun artifactPath(a: GhArtifact): String? = repoFullName()?.let { GitHubApi.artifactPath(it, a.id) }

    /** Downloads a release asset / artifact zip ([path] from assetPath / artifactPath) into the document the user picked. */
    fun downloadTo(path: String, label: String, uri: Uri) = bg("Downloading $label…") {
        val token = store.token ?: error("Not signed in")
        val os = ctx.contentResolver.openOutputStream(uri) ?: error("Cannot write there")
        os.use { out -> GitHubApi.download(token, path, out) { busy = "Downloading $label… ${FileOps.humanSize(it)}" } }
        snack = "Downloaded $label"
    }

    fun loadBuild(run: GhRun) {
        val d = current ?: return
        bg("Fetching log…") {
            val token = store.token ?: error("Not signed in")
            val name = fullName(d) ?: error("This repository has no GitHub origin")
            val jobs = GitHubApi.jobs(token, name, run.id)
            val failed = jobs.filter { it.conclusion == "failure" || it.conclusion == "timed_out" || it.conclusion == "cancelled" }
            val pick = failed.ifEmpty { jobs }.take(2)
            if (pick.isEmpty()) error("No jobs for this run yet")
            val lines = pick.flatMap { BuildLog.clean(GitHubApi.jobLog(token, name, it.id)) }
            buildView = BuildView(run.id, run.title, BuildLog.errors(lines), lines)
        }
    }

    // IMPORTANT: keep this block LAST (property initializers / init blocks run in source order; `termuxLink` and
    // `gitLock` are declared further up/down and must exist before anything calls open()).
    // The last repository is NOT opened here any more: the constructor runs inside Compose's composition snapshot, and
    // state written there raced with the background refresh threads, which left the Files tab listing the repositories
    // folder (a repo "inside" another repo). See [restoreLastRepo], called from a LaunchedEffect.
    init {
        store.launching = true
        git.reposRoot = root
        if (store.shared && root == privateRoot) snack = "All-files access was revoked - using app storage again"
        scanLocal()
        if (store.token != null) refreshRepos()
    }

    /** Re-opens the repository that was open last time (not after a crash). Call once, after the first composition. */
    fun restoreLastRepo() {
        if (store.token == null || crashedLastLaunch || current != null || screen != Screen.HOME) return
        local.firstOrNull { it.name == store.lastRepo && File(it, ".git").exists() }?.let {
            try { open(it) } catch (e: Throwable) { current = null; screen = Screen.HOME; snack = "Could not reopen ${it.name}: ${e.message}" }
        }
    }
}
