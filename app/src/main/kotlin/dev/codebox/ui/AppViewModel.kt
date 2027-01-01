package dev.codebox.ui

import dev.codebox.data.Notify
import android.Manifest
import android.app.Application
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.DocumentsContract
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
import dev.codebox.data.CancelledException
import dev.codebox.data.GhJob
import dev.codebox.data.GhWorkflow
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
import dev.codebox.data.WorkflowForm
import dev.codebox.data.WorkflowYaml
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext
import org.eclipse.jgit.lib.ProgressMonitor
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.util.concurrent.atomic.AtomicInteger

enum class Screen { LOGIN, HOME, WORK }
data class TermLine(val text: String, val kind: Int) // 0 = command, 1 = output, 2 = error
data class Clip(val files: List<File>, val move: Boolean)
data class BuildView(val runId: Long, val title: String, val errors: List<String>, val full: List<String>)
/** One row of the Files tab, with everything the UI needs already computed off the main thread. */
data class FileItem(val file: File, val isDir: Boolean, val size: Long, val nested: Boolean)
data class Listing(val dir: File, val items: List<FileItem>, val loaded: Boolean = true)
data class DownloadState(val label: String, val phase: String, val done: Long, val total: Long, val speed: Long)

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
    /** 0..1 while the current task can report a percentage, null = indeterminate. */
    var busyProgress by mutableStateOf<Float?>(null)
    var busyCancellable by mutableStateOf(false)
    @Volatile private var cancelFlag = false
    private val activeTasks = AtomicInteger(0)
    var snack by mutableStateOf<String?>(null)
    var userName by mutableStateOf(store.login)

    var remote by mutableStateOf<List<RemoteRepo>>(emptyList())
    var loadingRepos by mutableStateOf(false)
    /** Repository whose settings dialog (rename / visibility / description) is open. */
    var repoSettings by mutableStateOf<RemoteRepo?>(null)
    var local by mutableStateOf<List<File>>(emptyList())
    /** Names of folders in [root] that have no .git directory (e.g. after `rm -rf .git`). */
    var noGit by mutableStateOf<Set<String>>(emptySet())
    var current by mutableStateOf<File?>(null)
    /** The open repository's .git directory is gone (Git tab offers `git init`). */
    var gitMissing by mutableStateOf(false)

    // files
    var dir by mutableStateOf(root)
    var listing by mutableStateOf(Listing(root, emptyList(), false))
    val entries: List<File> get() = listing.items.map { it.file }
    /** Files with uncommitted changes (path relative to the repo -> status code) and the folders that contain them. */
    var changedFiles by mutableStateOf<Map<String, String>>(emptyMap())
    var changedDirs by mutableStateOf<Set<String>>(emptySet())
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
    private var statusState by mutableStateOf<RepoStatus?>(null)
    var status: RepoStatus?
        get() = statusState
        set(v) { statusState = v; computeChanges(v) }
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
    var selectedRun by mutableStateOf<Long?>(null)
    var runJobs by mutableStateOf<List<GhJob>>(emptyList())
    var loadingRuns by mutableStateOf(false)
    var loadingLog by mutableStateOf(false)
    var workflowChoices by mutableStateOf<List<GhWorkflow>>(emptyList())
    /** The "Run workflow" form (branch + the workflow's inputs); shown before anything is started. */
    var workflowForm by mutableStateOf<WorkflowForm?>(null)

    // downloads (releases / artifacts) run in the background with their own progress card
    var download by mutableStateOf<DownloadState?>(null)
    @Volatile private var dlCancel = false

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

    fun cancelBusy() { cancelFlag = true; busy = "Cancelling…" }

    /** JGit progress monitor wired to the overlay: text, percentage bar and the Cancel button. */
    private fun prog(label: String) = Progress(onFraction = { busyProgress = it }, cancelled = { cancelFlag }) { busy = "$label $it" }

    /** The message plus the real cause (JGit wraps everything in "Exception caught during execution of ... command"). */
    private fun explain(e: Throwable): String {
        val m = e.message ?: e.toString()
        val root = generateSequence(e) { it.cause }.last()
        val rm = root.message
        return if (root !== e && rm != null && rm !in m) "$m: ${root.javaClass.simpleName}: $rm" else m
    }

    private fun bg(label: String? = null, cancellable: Boolean = false, block: suspend () -> Unit) {
        viewModelScope.launch(Dispatchers.IO) {
            if (label != null) {
                if (activeTasks.getAndIncrement() == 0) cancelFlag = false
                busy = label; busyProgress = null; busyCancellable = cancellable
            }
            try {
                block()
            } catch (e: Throwable) {
                snack = if (cancelFlag) "Cancelled" else explain(e)
            } finally {
                if (label != null && activeTasks.decrementAndGet() == 0) {
                    busy = null; busyProgress = null; busyCancellable = false; cancelFlag = false
                }
            }
        }
    }

    private fun computeChanges(st: RepoStatus?) {
        if (st == null || st.changes.isEmpty()) {
            if (changedFiles.isNotEmpty()) changedFiles = emptyMap()
            if (changedDirs.isNotEmpty()) changedDirs = emptySet()
            return
        }
        val files = HashMap<String, String>(st.changes.size * 2)
        val dirs = HashSet<String>()
        for (c in st.changes) {
            files[c.path] = c.code
            var i = c.path.lastIndexOf('/')
            while (i > 0) {
                val d = c.path.substring(0, i)
                if (!dirs.add(d)) break
                i = d.lastIndexOf('/')
            }
        }
        changedFiles = files
        changedDirs = dirs
    }

    /** Status code for the yellow highlight: a code like "M" for files, "dir" for folders that contain changes, null = clean. */
    fun changeOf(item: FileItem): String? {
        val c = current ?: return null
        val rel = item.file.path.removePrefix(c.path).trimStart('/')
        return if (item.isDir) (if (rel in changedDirs) "dir" else null) else changedFiles[rel]
    }

    private fun saveRemoteCache(list: List<RemoteRepo>) {
        runCatching {
            val arr = JSONArray()
            list.forEach { r ->
                arr.put(JSONObject().put("n", r.fullName).put("u", r.cloneUrl).put("p", r.isPrivate).put("d", r.description)
                    .put("h", r.htmlUrl).put("a", r.archived).put("b", r.defaultBranch))
            }
            store.remoteCache = arr.toString()
        }
    }

    private fun loadRemoteCache(): List<RemoteRepo> = runCatching {
        val arr = JSONArray(store.remoteCache)
        (0 until arr.length()).map {
            val o = arr.getJSONObject(it)
            RemoteRepo(o.getString("n"), o.getString("u"), o.optBoolean("p"), o.optString("d"), o.optString("h"), o.optBoolean("a"), o.optString("b", "main"))
        }
    }.getOrDefault(emptyList())

    // ---------- account ----------

    fun login(pat: String) = bg("Signing in…") {
        val t = pat.trim()
        val u = GitHubApi.user(t)
        store.saveActive()
        val other = store.login != u.login
        store.token = t
        store.login = u.login
        if (other || store.gitName.isBlank()) store.gitName = u.name.ifBlank { u.login }
        if (other || store.gitEmail.isBlank()) store.gitEmail = "${u.id}+${u.login}@users.noreply.github.com"
        store.saveActive()
        accounts = store.accounts()
        clearRemote()
        userName = u.login
        scanLocal()
        screen = Screen.HOME
        remote = GitHubApi.repos(t)
        saveRemoteCache(remote)
    }

    var accounts by mutableStateOf(store.accounts())

    private fun clearRemote() {
        store.remoteCache = ""
        remote = emptyList(); runs = emptyList(); releases = emptyList(); artifacts = emptyList()
        artifactRuns = emptyMap(); selectedRun = null; buildView = null; runJobs = emptyList()
        current = null
    }

    fun addAccount() { store.saveActive(); screen = Screen.LOGIN }

    fun cancelLogin() { screen = Screen.HOME }

    fun switchAccount(name: String) {
        store.saveActive()
        if (!store.activate(name)) return
        userName = name
        clearRemote()
        screen = Screen.HOME
        refreshRepos()
    }

    /** Removes the active account; falls back to another saved one. */
    fun logout() {
        store.removeAccount(store.login)
        store.token = null
        store.login = ""
        userName = ""
        clearRemote()
        accounts = store.accounts()
        val next = accounts.firstOrNull()
        if (next != null) switchAccount(next) else screen = Screen.LOGIN
    }

    fun setIdentity(name: String, email: String) {
        store.gitName = name; store.gitEmail = email
        store.saveActive()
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

    fun refreshRepos() {
        scanLocal()
        val t = store.token ?: return
        if (loadingRepos) return
        loadingRepos = true
        viewModelScope.launch(Dispatchers.IO) {
            try {
                val list = GitHubApi.repos(t)
                remote = list
                saveRemoteCache(list)
            } catch (e: Throwable) {
                snack = e.message ?: e.toString()
            } finally {
                loadingRepos = false
            }
        }
    }

    fun dirNameFor(url: String): String = git.dirNameFor(url)

    fun clone(url: String, name: String = dirNameFor(url)) = bg("Cloning…", cancellable = true) {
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
            git.clone(url.trim(), target, prog("Cloning…"))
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
        selectedRun = null; runJobs = emptyList(); releases = emptyList(); artifacts = emptyList()
        listing = Listing(d, emptyList(), false)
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
            git.createNew(target, n, remoteUrl, prog("Pushing…"))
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

    private val filesGen = AtomicInteger(0)

    /** Lists [dir] on a background thread (stat calls for every entry used to run on the UI thread). */
    fun refreshFiles() {
        val gen = filesGen.incrementAndGet()
        viewModelScope.launch(Dispatchers.IO) {
            val c = current
            if (c != null && !c.exists()) { repoGone(c); return@launch }
            if (!dir.exists()) dir = c ?: root
            val d = dir
            val items = d.listFiles()?.filter { it.name != ".git" }?.map { f ->
                val isDir = f.isDirectory
                FileItem(f, isDir, if (isDir) 0L else f.length(), isDir && File(f, ".git").exists())
            }?.sortedWith(compareBy({ !it.isDir }, { it.file.name.lowercase() })).orEmpty()
            if (gen != filesGen.get()) return@launch
            val old = listing
            if (!(old.loaded && old.dir == d && old.items == items)) listing = Listing(d, items, true)
            // forget selected items that no longer exist
            if (selected.isNotEmpty()) {
                val still = selected.filter { File(it).exists() }.toSet()
                if (still != selected) { selected = still; if (still.isEmpty()) selecting = false }
            }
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

    private fun sizeOf(uri: Uri): Long {
        ctx.contentResolver.query(uri, arrayOf(OpenableColumns.SIZE), null, null, null)?.use { c ->
            if (c.moveToFirst() && !c.isNull(0)) return c.getLong(0)
        }
        return runCatching { ctx.contentResolver.openAssetFileDescriptor(uri, "r")?.use { it.length } ?: -1L }.getOrDefault(-1L)
    }

    /** Copies the picked files into the current folder. */
    fun importUris(uris: List<Uri>) = bg("Importing…", cancellable = true) {
        var copied = 0
        var big = 0
        for (u in uris) {
            val name = displayName(u).replace('/', '_')
            if (sizeOf(u) > 100_000_000L) big++
            val out = File(dir, name)
            ctx.contentResolver.openInputStream(u)?.use { i -> out.outputStream().use { o -> i.copyTo(o) } }
            copied++
        }
        snack = "Imported $copied file(s)" +
            if (big > 0) ". $big file(s) are over 100 MB: GitHub refuses them, so Commit skips them." else ""
        afterChange()
    }

    fun exportTo(f: File, uri: Uri) = bg("Exporting…") {
        val os = ctx.contentResolver.openOutputStream(uri) ?: error("Cannot write there")
        if (f.isDirectory) FileOps.zip(os, listOf(f to f.name))
        else os.use { o -> f.inputStream().use { it.copyTo(o) } }
        snack = "Exported ${f.name}"
    }

    /** Zips the whole project folder (optionally without .git) into a user-chosen document. */
    fun exportProject(repo: File, uri: Uri, includeGit: Boolean) = bg("Zipping project…") {
        val os = ctx.contentResolver.openOutputStream(uri) ?: error("Cannot write there")
        val items = repo.listFiles().orEmpty().filter { includeGit || it.name != ".git" }.map { it to it.name }
        val root = repo.name.replace("__", "/").substringAfterLast('/')
        FileOps.zip(os, items.map { (f, n) -> f to "$root/$n" })
        snack = "Saved $root.zip"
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

    /** Replaces everything in the repository (except .git) with the ZIP's content, dropping its wrapper folder. */
    private fun replaceWith(zip: File) {
        val repo = current ?: return
        val tmp = File(ctx.cacheDir, "replace").apply { deleteRecursively() }
        try {
            // Unpack first: a broken ZIP must not cost the old files.
            FileOps.unzip(zip, tmp)
            File(tmp, "__MACOSX").deleteRecursively()
            val top = tmp.listFiles().orEmpty()
            val src = top.singleOrNull()?.takeIf { it.isDirectory && it.name != ".git" } ?: tmp
            val fresh = src.listFiles().orEmpty().filter { it.name != ".git" }
            if (fresh.isEmpty()) error("The ZIP is empty, nothing was changed")
            repo.listFiles().orEmpty().filter { it.name != ".git" }.forEach {
                if (java.nio.file.Files.isSymbolicLink(it.toPath())) it.delete()
                else if (!it.deleteRecursively()) error("Cannot delete ${it.name}")
            }
            fresh.forEach { it.copyRecursively(File(repo, it.name), overwrite = true) }
            dir = repo
            snack = "Repository replaced with ${zip.name}. Check the Git tab, then commit."
        } finally {
            tmp.deleteRecursively()
            afterChange()
        }
    }

    fun replaceFromFile(f: File) = bg("Replacing…") { replaceWith(f) }

    fun replaceFromUri(u: Uri) = bg("Replacing…") {
        val zip = File(ctx.cacheDir, displayName(u).replace('/', '_'))
        try {
            ctx.contentResolver.openInputStream(u)?.use { i -> zip.outputStream().use { o -> i.copyTo(o) } }
                ?: error("Cannot read the ZIP")
            replaceWith(zip)
        } finally {
            zip.delete()
        }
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
        bg(label, cancellable = true) {
            try {
                snack = op(d, prog(label)).trim().take(600).ifEmpty { "Done" }
            } finally {
                refreshBlocking(d)
                gitLock.unlock()
            }
        }
    }

    fun pull() = gitTask("Pulling…") { d, p -> git.pull(d, p) }
    fun push() {
        gitTask("Pushing…") { d, p -> git.push(d, p) }
        current?.let { watch(it) }
    }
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

    private val readOnlyCmd = Regex("^(ls|pwd|echo|cat|help|cd|which|env|date|whoami|head|tail|grep|wc|uname|git (status|log|diff|branch|remote|config))\\b")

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
            // `git clone` / `rm` in the terminal change the repository list; read-only commands do not, so skip the git status walk
            if (!readOnlyCmd.containsMatchIn(l)) {
                scanLocal()
                refreshBlocking(current)
            }
        }
    }

    // ---------- build logs (GitHub Actions) ----------

    private fun fullName(d: File): String? =
        git.originUrl(d)?.let { Regex("github\\.com[:/]([^/]+/[^/]+?)(?:\\.git)?/?$").find(it)?.groupValues?.get(1) }

    /** Loads the workflow runs. [quiet] = background polling: no error toasts, no empty-list message. */
    fun loadRuns(quiet: Boolean = false) {
        val d = current ?: return
        if (loadingRuns) return
        loadingRuns = true
        viewModelScope.launch(Dispatchers.IO) {
            var finished: GhRun? = null
            try {
                val token = store.token ?: error("Not signed in")
                val name = fullName(d) ?: error("This repository has no GitHub origin")
                val before = runs
                val fresh = GitHubApi.runs(token, name).sortedByDescending { it.created }
                runs = fresh
                if (fresh.any { it.status != "completed" }) watch(d)
                if (fresh.isEmpty() && !quiet) snack = "No workflow runs yet — push a commit to trigger one"
                val run = fresh.firstOrNull { it.id == selectedRun }
                if (run != null) {
                    if (run.status != "completed") {
                        runJobs = GitHubApi.jobs(token, name, run.id)
                    } else {
                        val was = before.firstOrNull { it.id == run.id }
                        if (was != null && was.status != "completed") finished = run // just finished: fetch its log
                    }
                }
            } catch (e: Throwable) {
                if (!quiet) snack = e.message ?: e.toString()
            } finally {
                loadingRuns = false
            }
            finished?.let { loadBuild(it) }
        }
    }

    /** Opens a run: a running one shows live step progress, a finished one shows its log / errors. */
    fun loadBuild(run: GhRun) {
        val d = current ?: return
        selectedRun = run.id
        loadingLog = true
        viewModelScope.launch(Dispatchers.IO) {
            try {
                val token = store.token ?: error("Not signed in")
                val name = fullName(d) ?: error("This repository has no GitHub origin")
                val jobs = GitHubApi.jobs(token, name, run.id)
                runJobs = jobs
                if (run.status != "completed") { buildView = null; return@launch } // logs exist only after the job ends
                val failed = jobs.filter { it.conclusion == "failure" || it.conclusion == "timed_out" || it.conclusion == "cancelled" }
                val pick = failed.ifEmpty { jobs }.take(2)
                if (pick.isEmpty()) error("No jobs for this run yet")
                val lines = pick.flatMap { BuildLog.clean(GitHubApi.jobLog(token, name, it.id)) }
                buildView = BuildView(run.id, run.title, BuildLog.errors(lines), lines)
            } catch (e: Throwable) {
                snack = e.message ?: e.toString()
            } finally {
                loadingLog = false
            }
        }
    }

    var artifactRuns by mutableStateOf<Map<Long, GhRun>>(emptyMap())
    private val watching = java.util.Collections.synchronizedSet(HashSet<String>())

    /** Polls while the app process is alive and notifies when a run finishes. */
    fun watch(d: File) {
        val token = store.token ?: return
        if (!watching.add(d.path)) return
        viewModelScope.launch(Dispatchers.IO) {
            try {
                val name = fullName(d) ?: return@launch
                val active = HashSet<Long>()
                var idle = 0
                var polls = 0
                while (idle < 8 && polls++ < 480) {
                    runCatching { GitHubApi.runs(token, name) }.onSuccess { list ->
                        list.forEach { r ->
                            if (r.status != "completed") active.add(r.id)
                            else if (active.remove(r.id)) Notify.run(ctx, name, r)
                        }
                        idle = if (active.isEmpty()) idle + 1 else 0
                    }
                    kotlinx.coroutines.delay(15_000)
                }
            } finally {
                watching.remove(d.path)
            }
        }
    }

    fun deleteBadRuns() {
        val d = current ?: return
        bg("Deleting runs…") {
            val token = store.token ?: error("Not signed in")
            val name = fullName(d) ?: error("This repository has no GitHub origin")
            var n = 0
            for (status in listOf("cancelled", "failure", "timed_out", "startup_failure")) {
                GitHubApi.runs(token, name, "per_page=100&status=$status").forEach {
                    GitHubApi.deleteRun(token, name, it.id); n++
                }
            }
            selectedRun = null; buildView = null; runJobs = emptyList()
            runs = GitHubApi.runs(token, name)
            snack = "Deleted $n run(s)"
        }
    }

    /** Uploads a whole folder as it is (structure and empty folders included). */
    fun importTree(tree: Uri) = bg("Importing folder…", cancellable = true) {
        var files = 0
        fun copy(docId: String, into: File) {
            into.mkdirs()
            val kids = android.provider.DocumentsContract.buildChildDocumentsUriUsingTree(tree, docId)
            ctx.contentResolver.query(kids, arrayOf("document_id", "_display_name", "mime_type"), null, null, null)?.use { c ->
                while (c.moveToNext()) {
                    val out = File(into, c.getString(1).replace('/', '_'))
                    if (out.name == ".git" || out.name == "..") continue
                    if (c.getString(2) == android.provider.DocumentsContract.Document.MIME_TYPE_DIR) copy(c.getString(0), out)
                    else {
                        val u = android.provider.DocumentsContract.buildDocumentUriUsingTree(tree, c.getString(0))
                        ctx.contentResolver.openInputStream(u)?.use { i -> out.outputStream().use { o -> i.copyTo(o) } }
                        files++
                    }
                }
            }
        }
        val root = android.provider.DocumentsContract.getTreeDocumentId(tree)
        val top = root.substringAfterLast('/').substringAfterLast(':').ifBlank { "upload" }
        copy(root, File(dir, top))
        snack = "Uploaded folder $top ($files file(s))"
        afterChange()
    }

    /** rerun | rerunFailed | cancel | delete */
    fun runAction(run: GhRun, action: String) {
        val d = current ?: return
        bg("Working…") {
            val token = store.token ?: error("Not signed in")
            val name = fullName(d) ?: error("This repository has no GitHub origin")
            when (action) {
                "rerun" -> GitHubApi.rerun(token, name, run.id, false)
                "rerunFailed" -> GitHubApi.rerun(token, name, run.id, true)
                "cancel" -> GitHubApi.cancelRun(token, name, run.id)
                "delete" -> GitHubApi.deleteRun(token, name, run.id)
            }
            if (action == "delete" && selectedRun == run.id) { selectedRun = null; buildView = null; runJobs = emptyList() }
            if (action == "rerun" || action == "rerunFailed") buildView = null
            snack = when (action) {
                "rerun" -> "Run restarted"; "rerunFailed" -> "Re-running failed jobs"
                "cancel" -> "Cancel requested"; else -> "Run deleted"
            }
            delay(1500) // GitHub needs a moment before the new state shows up
            runs = GitHubApi.runs(token, name)
        }
    }

    /** Reads the workflow file on [ref] and returns whether it can be run by hand and which inputs it asks for. */
    private fun readSpec(token: String, repo: String, w: GhWorkflow, ref: String): WorkflowYaml.Spec = try {
        WorkflowYaml.parse(GitHubApi.workflowFile(token, repo, w.path, ref))
    } catch (e: IOException) {
        throw IOException("Cannot read ${w.path} on $ref: ${e.message}")
    }

    /** Starts the workflow by hand: always shows the form (branch + inputs) first; asks which one when there are several. */
    fun runWorkflow() {
        val d = current ?: return
        bg("Loading workflows…") {
            val token = store.token ?: error("Not signed in")
            val name = fullName(d) ?: error("This repository has no GitHub origin")
            val list = GitHubApi.workflows(token, name)
            when {
                list.isEmpty() -> snack = "No active workflows in this repository"
                list.size == 1 -> openRunForm(d, list[0])
                else -> workflowChoices = list
            }
        }
    }

    fun dispatchWorkflow(w: GhWorkflow) {
        val d = current ?: return
        workflowChoices = emptyList()
        bg("Reading ${w.name}…") { openRunForm(d, w) }
    }

    private fun openRunForm(d: File, w: GhWorkflow) {
        val token = store.token ?: error("Not signed in")
        val name = fullName(d) ?: error("This repository has no GitHub origin")
        val branches = runCatching { GitHubApi.branches(token, name) }.getOrDefault(emptyList())
        val local = status?.branch?.ifBlank { null }
        val ref = when {
            local != null && (branches.isEmpty() || local in branches) -> local
            else -> listOf("main", "master").firstOrNull { it in branches } ?: branches.firstOrNull() ?: "main"
        }
        val sp = readSpec(token, name, w, ref)
        workflowForm = WorkflowForm(w, ref, branches.ifEmpty { listOf(ref) }, sp.dispatch, sp.inputs)
    }

    /** The user picked another branch in the form: the inputs can differ there, so read them again. */
    fun changeFormRef(ref: String) {
        val f = workflowForm ?: return
        val d = current ?: return
        workflowForm = f.copy(ref = ref)
        bg("Reading ${f.workflow.name}…") {
            val token = store.token ?: error("Not signed in")
            val name = fullName(d) ?: error("This repository has no GitHub origin")
            val sp = readSpec(token, name, f.workflow, ref)
            val now = workflowForm
            if (now != null && now.workflow.id == f.workflow.id && now.ref == ref)
                workflowForm = now.copy(dispatchable = sp.dispatch, inputs = sp.inputs)
        }
    }

    fun cancelForm() { workflowForm = null }

    /** "Run" in the form: starts the workflow on the chosen branch with the typed inputs. */
    fun runForm(values: Map<String, String>) {
        val f = workflowForm ?: return
        val d = current ?: return
        workflowForm = null
        // blank optional inputs are left out so the default from the workflow file applies
        val send = values.filter { (k, v) -> v.isNotBlank() || f.inputs.firstOrNull { it.name == k }?.type == "boolean" }
        bg("Starting ${f.workflow.name}…") {
            val token = store.token ?: error("Not signed in")
            val name = fullName(d) ?: error("This repository has no GitHub origin")
            GitHubApi.dispatch(token, name, f.workflow.id, f.ref, send)
            snack = "Started \"${f.workflow.name}\" on ${f.ref}"
            delay(2000)
            runs = GitHubApi.runs(token, name)
        }
    }

    // ---------- releases & artifacts ----------

    var releases by mutableStateOf<List<GhRelease>>(emptyList())
    var artifacts by mutableStateOf<List<GhArtifact>>(emptyList())
    var loadingReleases by mutableStateOf(false)
    var loadingArtifacts by mutableStateOf(false)

    fun loadReleases() {
        val d = current ?: return
        if (loadingReleases) return
        loadingReleases = true
        viewModelScope.launch(Dispatchers.IO) {
            try {
                val name = fullName(d) ?: error("This repository has no GitHub origin")
                releases = GitHubApi.releases(store.token ?: error("Not signed in"), name)
                if (releases.isEmpty()) snack = "No releases in this repository"
            } catch (e: Throwable) {
                snack = e.message ?: e.toString()
            } finally {
                loadingReleases = false
            }
        }
    }

    fun loadArtifacts() {
        val d = current ?: return
        if (loadingArtifacts) return
        loadingArtifacts = true
        viewModelScope.launch(Dispatchers.IO) {
            try {
                val name = fullName(d) ?: error("This repository has no GitHub origin")
                val token = store.token ?: error("Not signed in")
                artifactRuns = GitHubApi.runs(token, name, "per_page=100").associateBy { it.id }
                artifacts = GitHubApi.artifacts(token, name).sortedByDescending { it.date }
                if (artifacts.isEmpty()) snack = "No artifacts in this repository"
            } catch (e: Throwable) {
                snack = e.message ?: e.toString()
            } finally {
                loadingArtifacts = false
            }
        }
    }

    fun deleteRelease(r: GhRelease) {
        val d = current ?: return
        bg("Deleting release…") {
            val token = store.token ?: error("Not signed in")
            val name = fullName(d) ?: error("This repository has no GitHub origin")
            GitHubApi.deleteRelease(token, name, r.id, r.tag)
            releases = releases.filter { it.id != r.id }
            snack = "Deleted release ${r.name.ifBlank { r.tag }}"
        }
    }

    fun deleteArtifact(a: GhArtifact) {
        val d = current ?: return
        bg("Deleting artifact…") {
            val token = store.token ?: error("Not signed in")
            val name = fullName(d) ?: error("This repository has no GitHub origin")
            GitHubApi.deleteArtifact(token, name, a.id)
            artifacts = artifacts.filter { it.id != a.id }
            snack = "Deleted artifact ${a.name}"
        }
    }

    private fun repoFullName(): String? = (current?.let { runCatching { fullName(it) }.getOrNull() }).also { if (it == null) snack = "This repository has no GitHub origin" }
    fun assetPath(a: GhAsset): String? = repoFullName()?.let { GitHubApi.assetPath(it, a.id) }
    fun artifactPath(a: GhArtifact): String? = repoFullName()?.let { GitHubApi.artifactPath(it, a.id) }

    fun cancelDownload() { dlCancel = true; download = download?.copy(phase = "Cancelling…") }

    /**
     * Downloads a release asset / artifact zip ([path] from assetPath / artifactPath). The file is fetched into the
     * app cache first (progress, speed, resume after network errors, cancel) and only then copied to the document the
     * user picked - so a failed download never leaves an empty file behind.
     */
    fun downloadTo(path: String, label: String, uri: Uri, expectedSize: Long) {
        if (download != null) {
            snack = "A download is already running"
            viewModelScope.launch(Dispatchers.IO) { runCatching { DocumentsContract.deleteDocument(ctx.contentResolver, uri) } }
            return
        }
        dlCancel = false
        download = DownloadState(label, "Connecting…", 0, expectedSize, 0)
        viewModelScope.launch(Dispatchers.IO) {
            val part = File(ctx.cacheDir, "download-${System.nanoTime()}.part")
            var ok = false
            try {
                val token = store.token ?: error("Not signed in")
                val t0 = System.nanoTime()
                GitHubApi.download(token, path, part, expectedSize, { dlCancel }, { p -> download = download?.copy(phase = p) }) { done, total ->
                    val secs = (System.nanoTime() - t0) / 1e9
                    download = DownloadState(label, "Downloading…", done, total, if (secs > 0.5) (done / secs).toLong() else 0L)
                }
                download = download?.copy(phase = "Saving…")
                val os = ctx.contentResolver.openOutputStream(uri, "wt") ?: error("Cannot write there")
                os.use { out -> part.inputStream().use { it.copyTo(out, 256 * 1024) } }
                ok = true
                snack = "Downloaded $label (${FileOps.humanSize(part.length())})"
            } catch (e: Throwable) {
                snack = if (e is CancelledException || dlCancel) "Download cancelled" else (e.message ?: e.toString())
            } finally {
                if (!ok) runCatching { DocumentsContract.deleteDocument(ctx.contentResolver, uri) }
                part.delete()
                download = null
            }
        }
    }

    // ---------- repository settings (rename, visibility, description) ----------

    fun openSettings(repoName: String) = bg("Loading repository…") {
        repoSettings = GitHubApi.repo(store.token ?: error("Not signed in"), repoName)
    }

    fun openSettingsFor(f: File) = bg("Loading repository…") {
        val name = remoteFor(f)?.fullName ?: fullName(f) ?: error("This repository has no GitHub origin")
        repoSettings = GitHubApi.repo(store.token ?: error("Not signed in"), name)
    }

    fun openSettingsCurrent() { current?.let { openSettingsFor(it) } }

    /** Applies the changes on GitHub; after a rename the local folder and the `origin` URL follow. */
    fun saveRepoSettings(old: RemoteRepo, newName: String, description: String, isPrivate: Boolean, archived: Boolean) = bg("Saving…") {
        val token = store.token ?: error("Not signed in")
        val n = newName.trim()
        require(Regex("[A-Za-z0-9._-]{1,100}").matches(n) && n != "." && n != "..") { "Name may only contain letters, digits, '.', '_' and '-'" }
        val renamed = n != old.fullName.substringAfter('/')
        val u = GitHubApi.updateRepo(
            token, old.fullName,
            name = if (renamed) n else null,
            description = if (description != old.description) description else null,
            isPrivate = if (isPrivate != old.isPrivate) isPrivate else null,
            archived = if (archived != old.archived) archived else null
        )
        remote = if (remote.any { it.fullName == old.fullName }) remote.map { if (it.fullName == old.fullName) u else it } else listOf(u) + remote
        saveRemoteCache(remote)
        val notes = mutableListOf<String>()
        if (u.fullName != old.fullName) {
            val oldName = old.fullName.replace("/", "__")
            val oldDir = local.firstOrNull { it.name == oldName }
            if (oldDir != null) {
                val wasOpen = current?.canonicalPath == oldDir.canonicalPath
                git.release()
                val target = FileOps.moveInto(oldDir, root, u.fullName.replace("/", "__"), busybox)
                runCatching { git.setOrigin(target, u.cloneUrl) }
                if (store.lastRepo == oldName) store.lastRepo = target.name
                scanLocal()
                if (wasOpen) open(target)
                notes.add("renamed to ${u.fullName} (also on this device)")
            } else notes.add("renamed to ${u.fullName}")
        }
        if (u.isPrivate != old.isPrivate) notes.add(if (u.isPrivate) "now private" else "now public")
        if (u.archived != old.archived) notes.add(if (u.archived) "archived" else "unarchived")
        if (u.description != old.description) notes.add("description updated")
        repoSettings = null
        snack = if (notes.isEmpty()) "Nothing changed" else notes.joinToString(", ").replaceFirstChar { it.uppercase() }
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
        if (store.token != null) { remote = loadRemoteCache(); refreshRepos() }
    }

    /** Re-opens the repository that was open last time (not after a crash). Call once, after the first composition. */
    fun restoreLastRepo() {
        if (store.token == null || crashedLastLaunch || current != null || screen != Screen.HOME) return
        local.firstOrNull { it.name == store.lastRepo && File(it, ".git").exists() }?.let {
            try { open(it) } catch (e: Throwable) { current = null; screen = Screen.HOME; snack = "Could not reopen ${it.name}: ${e.message}" }
        }
    }
}
