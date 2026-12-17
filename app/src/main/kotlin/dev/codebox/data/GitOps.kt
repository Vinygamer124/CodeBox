package dev.codebox.data

import org.eclipse.jgit.api.CreateBranchCommand
import org.eclipse.jgit.api.Git
import org.eclipse.jgit.api.ListBranchCommand
import org.eclipse.jgit.api.Status
import org.eclipse.jgit.lib.BranchTrackingStatus
import org.eclipse.jgit.lib.NullProgressMonitor
import org.eclipse.jgit.lib.PersonIdent
import org.eclipse.jgit.lib.ProgressMonitor
import org.eclipse.jgit.lib.Repository
import org.eclipse.jgit.storage.file.FileRepositoryBuilder
import org.eclipse.jgit.transport.CredentialsProvider
import org.eclipse.jgit.transport.RefSpec
import org.eclipse.jgit.transport.RemoteRefUpdate
import org.eclipse.jgit.transport.URIish
import org.eclipse.jgit.transport.UsernamePasswordCredentialsProvider
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

data class Change(val code: String, val path: String)
data class RepoStatus(val branch: String, val changes: List<Change>, val ahead: Int, val behind: Int, val remote: String)

/**
 * Reports "task 42%" style text (only when the visible text changes), a 0..1 fraction for a progress bar,
 * and lets the UI cancel the running JGit operation.
 */
class Progress(
    private val onFraction: ((Float?) -> Unit)? = null,
    private val cancelled: () -> Boolean = { false },
    private val report: (String) -> Unit
) : ProgressMonitor {
    private var title = ""
    private var total = 0
    private var done = 0
    private var last = ""
    private var lastFrac = -1f
    override fun start(totalTasks: Int) {}
    override fun beginTask(t: String?, totalWork: Int) {
        title = t.orEmpty(); total = totalWork; done = 0; lastFrac = -1f
        push(title)
        onFraction?.invoke(if (total > 0) 0f else null)
    }
    override fun update(completed: Int) {
        done += completed
        if (total > 0) {
            push("$title ${done * 100 / total}%")
            val f = done.toFloat() / total
            if (f - lastFrac >= 0.01f || f >= 1f) { lastFrac = f; onFraction?.invoke(f.coerceIn(0f, 1f)) }
        }
    }
    override fun endTask() {}
    override fun isCancelled() = cancelled()
    private fun push(s: String) { if (s != last) { last = s; report(s) } }
}

class GitOps(private val store: Store) {

    /** The folder that holds all cloned repositories (set by the view model). */
    @Volatile var reposRoot: File? = null

    /** "https://github.com/owner/repo.git" -> "owner__repo" (the folder name CodeBox uses for clones). */
    fun dirNameFor(url: String): String {
        val m = Regex("([^/:]+)/([^/]+?)(?:\\.git)?/?$").find(url.trim())
        return if (m != null) "${m.groupValues[1]}__${m.groupValues[2]}" else "repo-${System.currentTimeMillis()}"
    }

    /** Drops JGit's cached repositories and pack-file handles so a repo folder can be deleted/moved cleanly. */
    fun release() {
        try { org.eclipse.jgit.lib.RepositoryCache.clear() } catch (e: Throwable) { }
        try { org.eclipse.jgit.storage.file.WindowCacheConfig().install() } catch (e: Throwable) { }
    }

    private val usage = "usage: git <status|add|commit|log|diff|pull|push|fetch|clone|checkout|branch|merge|remote|rm|restore|init|config>\n"

    // The token is only ever offered to github.com — never to arbitrary hosts.
    private fun credsFor(url: String?): CredentialsProvider? =
        if (url != null && Regex("^https://([^/@]*@)?github\\.com/").containsMatchIn(url))
            UsernamePasswordCredentialsProvider(store.login.ifBlank { "git" }, store.token.orEmpty())
        else null

    private fun ident() = PersonIdent(
        store.gitName.ifBlank { "CodeBox" },
        store.gitEmail.ifBlank { "codebox@users.noreply.github.com" }
    )

    private fun originOf(g: Git): String? = g.repository.config.getString("remote", "origin", "url")

    fun open(dir: File): Git {
        val b = FileRepositoryBuilder().findGitDir(dir)
        if (b.gitDir == null) throw IOException("fatal: not a git repository (or any parent directory)")
        return Git(b.setMustExist(true).build())
    }

    fun originUrl(dir: File): String? = open(dir).use { originOf(it) }

    /** Points `origin` at [url] (used after a repository was renamed on GitHub). */
    fun setOrigin(dir: File, url: String) {
        open(dir).use { g ->
            val cfg = g.repository.config
            cfg.setString("remote", "origin", "url", url)
            if (cfg.getString("remote", "origin", "fetch") == null)
                cfg.setString("remote", "origin", "fetch", "+refs/heads/*:refs/remotes/origin/*")
            cfg.save()
        }
    }

    // ---- high level (used by the UI) ----

    fun clone(url: String, dir: File, pm: ProgressMonitor = NullProgressMonitor.INSTANCE) {
        dir.parentFile?.mkdirs()
        Git.cloneRepository().setURI(url).setDirectory(dir)
            .setCredentialsProvider(credsFor(url)).setProgressMonitor(pm).call().close()
    }

    /**
     * Creates a brand-new repository in [dir] (branch `main`, README.md, first commit). When [remoteUrl] is given it is
     * registered as `origin` and the first commit is pushed there.
     */
    fun createNew(dir: File, name: String, remoteUrl: String?, pm: ProgressMonitor = NullProgressMonitor.INSTANCE): String {
        dir.mkdirs()
        return Git.init().setDirectory(dir).setInitialBranch("main").call().use { g ->
            val readme = File(dir, "README.md")
            if (!readme.exists()) readme.writeText("# $name\n")
            stageAll(g)
            val sb = StringBuilder(doCommit(g, "Initial commit")).append('\n')
            if (remoteUrl != null) {
                val cfg = g.repository.config
                cfg.setString("remote", "origin", "url", remoteUrl)
                cfg.setString("remote", "origin", "fetch", "+refs/heads/*:refs/remotes/origin/*")
                cfg.save()
                sb.append(pushG(g, pm))
            }
            sb.toString()
        }
    }

    private fun codes(s: Status): List<Change> {
        val l = mutableListOf<Change>()
        s.conflicting.forEach { l.add(Change("UU", it)) }
        s.added.forEach { l.add(Change("A ", it)) }
        s.changed.forEach { l.add(Change("M ", it)) }
        s.removed.forEach { l.add(Change("D ", it)) }
        s.modified.forEach { l.add(Change(" M", it)) }
        s.missing.forEach { l.add(Change(" D", it)) }
        s.untracked.forEach { l.add(Change("??", it)) }
        return l
    }

    fun status(dir: File): RepoStatus = open(dir).use { g ->
        val s = g.status().call()
        val repo = g.repository
        val branch = repo.branch.orEmpty()
        val t = try { BranchTrackingStatus.of(repo, branch) } catch (e: Exception) { null }
        RepoStatus(branch, codes(s), t?.aheadCount ?: 0, t?.behindCount ?: 0, originOf(g).orEmpty())
    }

    private fun statusText(dir: File): String {
        val st = status(dir)
        val sb = StringBuilder("On branch ${st.branch}\n")
        if (st.ahead > 0) sb.append("Your branch is ahead by ${st.ahead} commit(s).\n")
        if (st.behind > 0) sb.append("Your branch is behind by ${st.behind} commit(s).\n")
        if (st.changes.isEmpty()) sb.append("nothing to commit, working tree clean\n")
        else st.changes.forEach { sb.append("${it.code} ${it.path}\n") }
        return sb.toString()
    }

    private fun rootMsg(e: Throwable): String {
        var t: Throwable = e
        while (t.cause != null && t.cause !== t) t = t.cause!!
        return t.javaClass.simpleName + ": " + (t.message ?: "no details")
    }

    /** Stages [paths]; when it fails, retries file by file so the error names the file and the real cause. */
    private fun addSafe(g: Git, paths: Collection<String>, update: Boolean = false) {
        if (paths.isEmpty()) return
        try {
            val c = g.add().setUpdate(update)
            paths.forEach { c.addFilepattern(it) }
            c.call()
        } catch (e: Throwable) {
            if (e is CancelledException) throw e
            for (p in paths) {
                try {
                    g.add().setUpdate(update).addFilepattern(p).call()
                } catch (e2: Throwable) {
                    val size = File(g.repository.workTree, p).let { if (it.isFile) " (${FileOps.humanSize(it.length())})" else "" }
                    throw IOException("Cannot stage $p$size - ${rootMsg(e2)}")
                }
            }
            throw IOException("Cannot stage files - ${rootMsg(e)}")
        }
    }

    private fun stageAll(g: Git) {
        // Chunk files are uploaded one by one by pushPending(), never together with a normal commit.
        val skip = Chunker.DIR + "/"
        val s = g.status().call()
        addSafe(g, (s.untracked + s.modified + s.conflicting).filter { !it.startsWith(skip) })
        addSafe(g, s.missing.filter { !it.startsWith(skip) }, update = true) // picks up deletions
    }

    private fun doCommit(g: Git, msg: String): String {
        val c = g.commit().setMessage(msg).setAuthor(ident()).setCommitter(ident()).call()
        return "[${g.repository.branch} ${c.name.take(7)}] $msg"
    }

    fun commitAll(dir: File, msg: String): String = open(dir).use { g ->
        stageAll(g)
        val s = g.status().call()
        when {
            s.isClean -> "Nothing to commit"
            File(g.repository.workTree, Chunker.DIR).exists() &&
                s.added.isEmpty() && s.changed.isEmpty() && s.removed.isEmpty() && s.conflicting.isEmpty() ->
                "Nothing to commit (chunk files are uploaded by Push / Sync)"
            else -> doCommit(g, msg)
        }
    }

    private fun pullG(g: Git, pm: ProgressMonitor): String {
        val r = g.pull().setCredentialsProvider(credsFor(originOf(g))).setProgressMonitor(pm).call()
        if (!r.isSuccessful) {
            val conflicts = r.mergeResult?.conflicts?.keys?.joinToString(", ").orEmpty()
            throw IOException("Pull failed: ${r.mergeResult?.mergeStatus ?: "rebase problem"}" +
                if (conflicts.isNotEmpty()) "\nConflicts: $conflicts" else "")
        }
        return "Pull OK: ${r.mergeResult?.mergeStatus ?: "up to date"}"
    }

    fun pull(dir: File, pm: ProgressMonitor = NullProgressMonitor.INSTANCE) = open(dir).use { pullG(it, pm) }

    private fun pushG(g: Git, pm: ProgressMonitor, setUpstream: Boolean = true): String {
        val repo = g.repository
        val full = repo.fullBranch.orEmpty()
        if (!full.startsWith("refs/heads/")) throw IOException("Push rejected: HEAD is detached. Checkout a branch first.")
        val br = repo.branch
        val creds = credsFor(originOf(g))

        // Files that are NOT committed are never part of a push - say so loudly.
        val st = g.status().call()
        val uncommitted = st.added.size + st.changed.size + st.removed.size + st.modified.size +
            st.missing.size + st.untracked.size + st.conflicting.size

        // Always push the CURRENT branch to the same-named branch on origin (never rely on config/defaults).
        val results = g.push().setRemote("origin").setRefSpecs(RefSpec("$full:$full"))
            .setCredentialsProvider(creds).setProgressMonitor(pm).call()
        val sb = StringBuilder()
        var ok = true
        var pushedSomething = false
        for (res in results) for (u in res.remoteUpdates) {
            when (u.status) {
                RemoteRefUpdate.Status.UP_TO_DATE -> sb.append("${u.remoteName}: already up to date (no new commit to push)\n")
                RemoteRefUpdate.Status.OK -> {
                    pushedSomething = true
                    sb.append("${u.remoteName}: pushed ${u.expectedOldObjectId?.name?.take(7) ?: "new"}..${u.newObjectId?.name?.take(7)}\n")
                }
                else -> {
                    ok = false
                    sb.append("${u.remoteName}: ${u.status}${u.message?.let { " ($it)" } ?: ""}\n")
                }
            }
        }
        if (!ok) throw IOException("Push rejected:\n$sb")

        // Verify what GitHub really has now.
        try {
            val local = repo.resolve("HEAD")?.name
            val remote = g.lsRemote().setRemote("origin").setHeads(true).setCredentialsProvider(creds).call()
                .firstOrNull { it.name == full }?.objectId?.name
            if (remote != null && local != null) {
                if (remote != local) throw IOException("Push finished but origin/$br is at ${remote.take(7)}, local HEAD is ${local.take(7)}.")
                sb.append("origin/$br = ${remote.take(7)} (matches local HEAD)\n")
            }
        } catch (e: IOException) {
            throw e
        } catch (e: Exception) {
            sb.append("(could not verify remote: ${e.message})\n")
        }

        val cfg = repo.config
        if (setUpstream && cfg.getString("branch", br, "remote") == null) {
            cfg.setString("branch", br, "remote", "origin")
            cfg.setString("branch", br, "merge", "refs/heads/$br")
            cfg.save()
        }
        if (uncommitted > 0)
            sb.append("WARNING: $uncommitted change(s) are NOT committed, so they were NOT pushed. Use Commit, then Push (or just Sync).\n")
        else if (!pushedSomething)
            sb.append("Nothing new was pushed - your local branch has no commits that origin lacks.\n")
        return "Push OK\n$sb"
    }

    fun push(dir: File, pm: ProgressMonitor = NullProgressMonitor.INSTANCE) = open(dir).use { pushG(it, pm) }

    // ---- big files: chunks are pushed one by one, then the manifest + merge workflow ----

    private fun headHas(repo: Repository, rel: String): Boolean = runCatching { repo.resolve("HEAD:$rel") }.getOrNull() != null

    /** Manifests in .codebox-chunks that are not committed yet = uploads that still have to be pushed. */
    private fun pendingIn(g: Git): List<File> {
        val d = File(g.repository.workTree, Chunker.DIR)
        return d.listFiles { f -> f.isFile && f.name.endsWith(".json") }.orEmpty()
            .filter { !headHas(g.repository, "${Chunker.DIR}/${it.name}") }
            .sortedBy { it.name }
    }

    /** Untracked files bigger than [Chunker.LIMIT] (GitHub would refuse them). */
    fun bigUntracked(dir: File): List<String> = open(dir).use { g ->
        val wt = g.repository.workTree
        g.status().call().untracked.filter { !it.startsWith(Chunker.DIR + "/") && File(wt, it).length() > Chunker.LIMIT }.sorted()
    }

    /** Adds [paths] to .git/info/exclude so a big file that was split is no longer staged by Commit / Sync. */
    fun exclude(dir: File, paths: List<String>) {
        open(dir).use { g ->
            val f = File(g.repository.directory, "info/exclude")
            f.parentFile?.mkdirs()
            val text = if (f.exists()) f.readText() else ""
            val have = text.lines().toSet()
            val lines = paths.map {
                "/" + it.replace("\\", "\\\\").replace("[", "\\[").replace("*", "\\*").replace("?", "\\?").replace(" ", "\\ ")
            }.filter { it !in have }
            if (lines.isNotEmpty()) f.appendText((if (text.isNotEmpty() && !text.endsWith("\n")) "\n" else "") + lines.joinToString("\n") + "\n")
        }
    }

    private fun pushQuiet(g: Git, pm: ProgressMonitor, creds: CredentialsProvider?, full: String) {
        var last: Exception? = null
        for (attempt in 1..3) {
            try {
                val results = g.push().setRemote("origin").setRefSpecs(RefSpec("$full:$full"))
                    .setCredentialsProvider(creds).setProgressMonitor(pm).call()
                val bad = results.flatMap { it.remoteUpdates }
                    .filter { it.status != RemoteRefUpdate.Status.OK && it.status != RemoteRefUpdate.Status.UP_TO_DATE }
                if (bad.isNotEmpty()) {
                    throw IOException("Push rejected: " + bad.joinToString { "${it.remoteName}: ${it.status}${it.message?.let { m -> " ($m)" } ?: ""}" })
                }
                return
            } catch (e: org.eclipse.jgit.api.errors.TransportException) {
                if (pm.isCancelled) throw CancelledException()
                last = e
                if (attempt < 3) Thread.sleep(2000L * attempt) // flaky mobile network: try again
            }
        }
        throw IOException("Push failed after 3 tries: ${last?.message}")
    }

    /**
     * Uploads every split file that is waiting: each piece is committed and pushed on its own (so one push never
     * carries more than ~90 MB and an interrupted upload resumes where it stopped), then the manifest(s) and the
     * merge workflow are pushed last - that final push starts the workflow on GitHub.
     * [step] reports (text, 0..1) for the progress overlay. Returns "" when nothing is waiting.
     */
    fun pushPending(
        dir: File, pm: ProgressMonitor, workflowYaml: String,
        step: (String, Float?) -> Unit, cancelled: () -> Boolean
    ): String = open(dir).use { g -> pushPendingG(g, pm, workflowYaml, step, cancelled) }

    private fun pushPendingG(
        g: Git, pm: ProgressMonitor, workflowYaml: String,
        step: (String, Float?) -> Unit, cancelled: () -> Boolean
    ): String {
        val manifests = pendingIn(g)
        if (manifests.isEmpty()) return ""
        val repo = g.repository
        val wt = repo.workTree
        val full = repo.fullBranch.orEmpty()
        if (!full.startsWith("refs/heads/")) throw IOException("Push rejected: HEAD is detached. Checkout a branch first.")
        val creds = credsFor(originOf(g))

        val rels = ArrayList<String>()
        var fileCount = 0
        for (m in manifests) {
            val files = JSONObject(m.readText()).getJSONArray("files")
            for (i in 0 until files.length()) {
                val f = files.getJSONObject(i)
                fileCount++
                val chunks = f.getJSONArray("chunks")
                for (k in 0 until chunks.length()) rels.add(f.getString("dir") + "/" + chunks.getJSONObject(k).getString("name"))
            }
        }

        val total = rels.size + 1
        var uploaded = 0
        for ((i, rel) in rels.withIndex()) {
            if (cancelled()) throw CancelledException()
            step("Uploading chunk ${i + 1}/${rels.size}", i.toFloat() / total)
            if (!File(wt, rel).isFile) throw IOException("Chunk file $rel is missing - import the big file again")
            if (headHas(repo, rel)) continue // committed by an earlier, interrupted run
            addSafe(g, listOf(rel))
            // [skip ci]: do not start a build for every single piece; the last push (manifest) triggers the real runs.
            g.commit().setOnly(rel).setMessage("Upload chunk ${i + 1}/${rels.size}: ${rel.substringAfterLast('/')} [skip ci]")
                .setAuthor(ident()).setCommitter(ident()).call()
            pushQuiet(g, pm, creds, full)
            uploaded++
        }

        step("Pushing manifest and merge workflow", rels.size.toFloat() / total)
        val paths = ArrayList<String>()
        manifests.forEach { paths.add("${Chunker.DIR}/${it.name}") }
        val wf = File(wt, Chunker.WORKFLOW)
        var wroteWorkflow = false
        if (Chunker.workflowNeedsWrite(if (wf.isFile) wf.readText() else null, workflowYaml)) {
            wf.parentFile?.mkdirs()
            wf.writeText(workflowYaml)
            paths.add(Chunker.WORKFLOW)
            wroteWorkflow = true
        }
        addSafe(g, paths)
        val commit = g.commit()
        paths.forEach { commit.setOnly(it) }
        commit.setMessage("Add chunk manifest ${manifests.joinToString { it.nameWithoutExtension }}" +
            if (wroteWorkflow) " and merge workflow" else "").setAuthor(ident()).setCommitter(ident()).call()
        try {
            pushQuiet(g, pm, creds, full)
        } catch (e: IOException) {
            if (e.message?.contains("workflow", ignoreCase = true) == true)
                throw IOException("GitHub refused the merge workflow file. The token needs the \"workflow\" scope: create a new token with it (repo + workflow) and sign in again.\n${e.message}")
            throw e
        }
        step("Done", 1f)
        val sb = StringBuilder("Uploaded $uploaded of ${rels.size} chunk(s) of $fileCount big file(s).\n")
        sb.append("Manifest pushed: ${manifests.joinToString { it.nameWithoutExtension }}\n")
        sb.append(if (wroteWorkflow) "Created workflow \"CodeBox merge chunks\". " else "")
        sb.append("It joins the pieces on GitHub and publishes the file as a release (Build tab, then Downloads tab).\n")
        return sb.toString()
    }

    private fun fetchG(g: Git, pm: ProgressMonitor): String {
        val r = g.fetch().setCredentialsProvider(credsFor(originOf(g))).setProgressMonitor(pm).call()
        return if (r.trackingRefUpdates.isEmpty()) "Already up to date" else "Fetched ${r.trackingRefUpdates.size} ref(s)"
    }

    fun fetch(dir: File, pm: ProgressMonitor = NullProgressMonitor.INSTANCE) = open(dir).use { fetchG(it, pm) }

    /** Local + remote branch names (remote-only ones are checked out as tracking branches). */
    fun branches(dir: File): List<String> = open(dir).use { g ->
        val locals = g.branchList().call().map { Repository.shortenRefName(it.name) }
        val remotes = g.branchList().setListMode(ListBranchCommand.ListMode.REMOTE).call()
            .map { Repository.shortenRefName(it.name).removePrefix("origin/") }
            .filter { it != "HEAD" }
        (locals + remotes).distinct()
    }

    fun switchBranch(dir: File, name: String, create: Boolean = false) {
        open(dir).use { g -> switchG(g, name, create) }
    }

    private fun switchG(g: Git, name: String, create: Boolean) {
        val repo = g.repository
        val local = repo.findRef("refs/heads/$name") != null
        if (create && !local) {
            g.checkout().setCreateBranch(true).setName(name).call()
        } else if (!local && repo.findRef("refs/remotes/origin/$name") != null) {
            g.checkout().setCreateBranch(true).setName(name)
                .setUpstreamMode(CreateBranchCommand.SetupUpstreamMode.TRACK)
                .setStartPoint("origin/$name").call()
        } else {
            g.checkout().setName(name).call()
        }
    }

    private fun logText(g: Git, n: Int): String {
        val fmt = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US)
        val sb = StringBuilder()
        for (c in g.log().setMaxCount(n).call()) {
            sb.append("${c.name.take(7)} ${fmt.format(Date(c.commitTime * 1000L))} ${c.authorIdent.name}: ${c.shortMessage}\n")
        }
        return sb.toString()
    }

    fun log(dir: File, n: Int = 30): String = open(dir).use { logText(it, n) }

    fun diff(dir: File, cached: Boolean = false): String = open(dir).use { g ->
        val out = ByteArrayOutputStream()
        g.diff().setCached(cached).setOutputStream(out).call()
        out.toString("UTF-8")
    }

    // ---- `git` inside the terminal ----

    private fun rel(g: Git, cwd: File, p: String): String {
        val wt = g.repository.workTree.canonicalFile
        val f = (if (File(p).isAbsolute) File(p) else File(cwd, p)).canonicalFile
        return f.relativeTo(wt).path.replace(File.separatorChar, '/').ifEmpty { "." }
    }

    fun cli(args: List<String>, cwd: File, pm: ProgressMonitor = NullProgressMonitor.INSTANCE): CmdResult {
        if (args.isEmpty() || args[0] == "help" || args[0] == "--help") return CmdResult(usage)
        val a = args.drop(1)
        return try {
            when (args[0]) {
                "status" -> CmdResult(statusText(cwd))
                "init" -> {
                    Git.init().setDirectory(cwd).call().close()
                    CmdResult("Initialized empty Git repository in ${cwd.path}/.git\n")
                }
                "clone" -> {
                    val url = a.firstOrNull { !it.startsWith("-") } ?: return CmdResult(err = "usage: git clone <url> [dir]\n", code = 1)
                    val rest = a.filter { !it.startsWith("-") }
                    val explicit = rest.getOrNull(1)
                    val managed = reposRoot
                    // Without an explicit folder the clone goes to the top level of the repositories folder
                    // (as owner__repo) - never INSIDE the project you are currently in, which used to show up
                    // as a nested copy in the Files tab.
                    val target = when {
                        explicit != null -> File(cwd, explicit)
                        managed != null -> File(managed, dirNameFor(url))
                        else -> File(cwd, url.trimEnd('/').substringAfterLast('/').removeSuffix(".git"))
                    }
                    if (target.exists()) return CmdResult(err = "fatal: destination path '${target.path}' already exists\n", code = 128)
                    try {
                        clone(url, target, pm)
                    } catch (e: Exception) {
                        FileOps.deleteTree(target)
                        throw e
                    }
                    val nested = explicit != null && managed != null && target.parentFile?.canonicalPath != managed.canonicalPath
                    CmdResult("Cloned into '${target.path}'\n" +
                        if (nested) "warning: this clone sits inside another folder, so it shows up nested in the Files tab.\n" else "")
                }
                "config" -> {
                    val key = a.firstOrNull { !it.startsWith("-") }
                    val v = a.filter { !it.startsWith("-") }.getOrNull(1)
                    when (key) {
                        "user.name" -> if (v != null) { store.gitName = v; CmdResult() } else CmdResult(store.gitName + "\n")
                        "user.email" -> if (v != null) { store.gitEmail = v; CmdResult() } else CmdResult(store.gitEmail + "\n")
                        else -> CmdResult(err = "git config: only user.name and user.email are supported\n", code = 1)
                    }
                }
                else -> open(cwd).use { g -> inRepo(g, args[0], a, cwd, pm) }
            }
        } catch (e: Exception) {
            CmdResult(err = "git: ${e.message ?: e.toString()}\n", code = 1)
        }
    }

    private fun inRepo(g: Git, cmd: String, a: List<String>, cwd: File, pm: ProgressMonitor): CmdResult {
        when (cmd) {
            "add" -> {
                val paths = a.filter { it != "-A" && it != "--all" && it != "-u" }.ifEmpty { listOf(".") }
                for (p in paths) {
                    val r = rel(g, cwd, p)
                    g.add().addFilepattern(r).call()
                    g.add().addFilepattern(r).setUpdate(true).call()
                }
                return CmdResult()
            }
            "rm" -> {
                val cmdRm = g.rm()
                a.filter { !it.startsWith("-") }.forEach { cmdRm.addFilepattern(rel(g, cwd, it)) }
                cmdRm.call()
                return CmdResult()
            }
            "commit" -> {
                val mi = a.indexOfFirst { it == "-m" || it == "-am" || it == "-ma" }
                val msg = if (mi >= 0) a.getOrNull(mi + 1) else null
                if (msg.isNullOrBlank()) return CmdResult(err = "git commit: use -m \"message\"\n", code = 1)
                if (a.any { it == "-a" || it == "-am" || it == "-ma" || it == "--all" }) stageAll(g)
                val s = g.status().call()
                if (s.added.isEmpty() && s.changed.isEmpty() && s.removed.isEmpty())
                    return CmdResult("nothing staged to commit (use git add, or commit -am)\n", "", 1)
                return CmdResult(doCommit(g, msg) + "\n")
            }
            "log" -> {
                var n = 10
                val ni = a.indexOf("-n")
                if (ni >= 0) n = a.getOrNull(ni + 1)?.toIntOrNull() ?: 10
                a.firstOrNull { it.length > 1 && it[0] == '-' && it.drop(1).all(Char::isDigit) }?.let { n = it.drop(1).toInt() }
                return CmdResult(logText(g, n))
            }
            "diff" -> {
                val out = ByteArrayOutputStream()
                g.diff().setCached(a.contains("--cached") || a.contains("--staged")).setOutputStream(out).call()
                return CmdResult(out.toString("UTF-8"))
            }
            "pull" -> return CmdResult(pullG(g, pm) + "\n")
            "push" -> return CmdResult(pushG(g, pm) )
            "fetch" -> return CmdResult(fetchG(g, pm) + "\n")
            "checkout", "switch", "restore" -> {
                val dd = a.indexOf("--")
                if (dd >= 0 || cmd == "restore") {
                    val paths = (if (dd >= 0) a.drop(dd + 1) else a.filter { !it.startsWith("-") }).ifEmpty { listOf(".") }
                    for (p in paths) {
                        if (p == ".") g.checkout().setAllPaths(true).call()
                        else g.checkout().addPath(rel(g, cwd, p)).call()
                    }
                    return CmdResult()
                }
                val create = a.firstOrNull() == "-b" || a.firstOrNull() == "-c"
                val name = (if (create) a.getOrNull(1) else a.firstOrNull()) ?: return CmdResult(err = "usage: git checkout [-b] <branch>\n", code = 1)
                switchG(g, name, create)
                return CmdResult("Switched to branch '$name'\n")
            }
            "branch" -> {
                val names = a.filter { !it.startsWith("-") }
                if (a.contains("-d") || a.contains("-D")) {
                    g.branchDelete().setBranchNames(*names.toTypedArray()).setForce(true).call()
                    return CmdResult("Deleted ${names.joinToString()}\n")
                }
                if (names.isNotEmpty()) {
                    g.branchCreate().setName(names[0]).call()
                    return CmdResult()
                }
                val cur = g.repository.branch
                val list = g.branchList().call().map { Repository.shortenRefName(it.name) }
                return CmdResult(list.joinToString("\n") { (if (it == cur) "* " else "  ") + it } + "\n")
            }
            "merge" -> {
                val target = a.firstOrNull { !it.startsWith("-") } ?: return CmdResult(err = "usage: git merge <branch>\n", code = 1)
                val ref = g.repository.resolve(target) ?: return CmdResult(err = "git: unknown revision $target\n", code = 1)
                val r = g.merge().include(ref).call()
                return CmdResult("Merge: ${r.mergeStatus}\n", "", if (r.mergeStatus.isSuccessful) 0 else 1)
            }
            "remote" -> {
                if (a.firstOrNull() == "add" && a.size >= 3) {
                    g.remoteAdd().setName(a[1]).setUri(URIish(a[2])).call()
                    return CmdResult()
                }
                val names = g.repository.remoteNames
                return CmdResult(names.joinToString("") { n ->
                    val u = g.repository.config.getString("remote", n, "url")
                    if (a.contains("-v")) "$n\t$u (fetch)\n$n\t$u (push)\n" else "$n\n"
                })
            }
            else -> return CmdResult(err = "git: '$cmd' is not supported here.\n$usage", code = 1)
        }
    }
}
