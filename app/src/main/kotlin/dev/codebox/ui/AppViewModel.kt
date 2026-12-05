package dev.codebox.ui

import android.app.Application
import android.net.Uri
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
import dev.codebox.data.Progress
import dev.codebox.data.RemoteRepo
import dev.codebox.data.RepoStatus
import dev.codebox.data.Shell
import dev.codebox.data.Store
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext
import org.eclipse.jgit.lib.ProgressMonitor
import java.io.File

enum class Screen { LOGIN, HOME, WORK }
data class TermLine(val text: String, val kind: Int) // 0 = command, 1 = output, 2 = error
data class BuildView(val runId: Long, val title: String, val errors: List<String>, val full: List<String>)

class AppViewModel(app: Application) : AndroidViewModel(app) {
    private val ctx = app
    val store = Store(app)
    val git = GitOps(store)
    val root: File = File(app.filesDir, "repos").apply { mkdirs() }.canonicalFile
    // BusyBox ships as jniLibs/arm64-v8a/libbusybox.so (extracted to nativeLibraryDir, the only place Android lets apps exec from).
    private val busybox: File? = File(app.applicationInfo.nativeLibraryDir, "libbusybox.so").takeIf { it.exists() && it.canExecute() }

    var screen by mutableStateOf(if (store.token != null) Screen.HOME else Screen.LOGIN)
    var busy by mutableStateOf<String?>(null)
    var snack by mutableStateOf<String?>(null)
    var userName by mutableStateOf(store.login)

    var remote by mutableStateOf<List<RemoteRepo>>(emptyList())
    var local by mutableStateOf<List<File>>(emptyList())
    var current by mutableStateOf<File?>(null)

    // files
    var dir by mutableStateOf(root)
    var entries by mutableStateOf<List<File>>(emptyList())
    var editing by mutableStateOf<File?>(null)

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

    init {
        scanLocal()
        if (store.token != null) {
            refreshRepos()
            local.firstOrNull { it.name == store.lastRepo }?.let { open(it) }
        }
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

    fun scanLocal() {
        local = root.listFiles()?.filter { File(it, ".git").exists() }?.sortedBy { it.name.lowercase() }.orEmpty()
    }

    fun refreshRepos() = bg("Loading repositories…") {
        scanLocal()
        remote = GitHubApi.repos(store.token ?: error("Not signed in"))
    }

    fun dirNameFor(url: String): String {
        val m = Regex("([^/:]+)/([^/]+?)(?:\\.git)?/?$").find(url.trim())
        return if (m != null) "${m.groupValues[1]}__${m.groupValues[2]}" else "repo-${System.currentTimeMillis()}"
    }

    fun clone(url: String, name: String = dirNameFor(url)) = bg("Cloning…") {
        val target = File(root, name)
        if (target.exists()) {
            snack = "Already on device"
            open(target)
            return@bg
        }
        try {
            git.clone(url.trim(), target, Progress { busy = "Cloning… $it" })
        } catch (e: Throwable) {
            target.deleteRecursively()
            throw e
        }
        scanLocal()
        open(target)
    }

    fun open(d: File) {
        current = d
        dir = d
        store.lastRepo = d.name
        val sh = Shell(git, root, d, busybox)
        shell = sh
        term.clear()
        term.add(TermLine("CodeBox shell — type 'help' for commands.", 1))
        history.clear()
        prompt = sh.prompt()
        status = null; runs = emptyList(); buildView = null; editing = null; branches = emptyList()
        screen = Screen.WORK
        refreshFiles()
        refreshStatus()
    }

    fun closeRepo() {
        editing = null
        screen = Screen.HOME
        scanLocal()
    }

    fun deleteLocal(f: File) = bg("Deleting…") {
        f.deleteRecursively()
        if (current == f) current = null
        scanLocal()
    }

    // ---------- files ----------

    fun refreshFiles() {
        if (!dir.exists()) dir = current ?: root
        entries = dir.listFiles()?.filter { it.name != ".git" }
            ?.sortedWith(compareBy({ !it.isDirectory }, { it.name.lowercase() })).orEmpty()
    }

    fun enter(f: File) { dir = f; refreshFiles() }

    fun atRoot(): Boolean = dir.canonicalPath == current?.canonicalPath

    fun up() {
        val c = current ?: return
        if (!atRoot()) { dir = dir.parentFile ?: c; refreshFiles() }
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

    fun delete(f: File) = bg {
        f.deleteRecursively()
        afterChange()
    }

    private fun afterChange() {
        refreshFiles()
        current?.let { runCatching { status = git.status(it) } }
    }

    suspend fun load(f: File): String = withContext(Dispatchers.IO) { f.readText() }

    fun openFile(f: File) {
        when {
            f.length() > 1_000_000 -> snack = "Too large for the editor (>1 MB) — use Export or the terminal"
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

    fun extract(f: File) = bg("Extracting…") {
        val target = File(f.parentFile, f.nameWithoutExtension)
        val n = FileOps.unzip(f, target)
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
        refreshFiles()
        status = try { git.status(d) } catch (e: Throwable) { status }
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
}
