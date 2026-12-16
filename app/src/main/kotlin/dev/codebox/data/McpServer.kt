package dev.codebox.data

import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.concurrent.Callable
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

/**
 * Minimal MCP server (Streamable HTTP transport, JSON responses only) embedded in CodeBox.
 *
 * It listens on 127.0.0.1 only. To let Claude (which connects from Anthropic's cloud) reach it, expose the port
 * through an HTTPS tunnel (e.g. `cloudflared tunnel --url http://127.0.0.1:PORT` in Termux) and add
 *   https://<tunnel-host>/<token>/mcp
 * as a custom connector. The secret token inside the URL is the only credential, so keep it private.
 * `Authorization: Bearer <token>` on `/mcp` is accepted too.
 */
class McpServer(
    private val git: GitOps,
    private val rootProvider: () -> File,
    private val busybox: File?,
    private val toolsDir: File,
    private val token: String,
    val port: Int
) {
    init { require(token.length >= 16) { "token too short" } }

    @Volatile private var server: ServerSocket? = null
    private val pool: ExecutorService = Executors.newCachedThreadPool()
    private val toolLock = Any()
    private val shells = HashMap<String, Shell>()

    val running: Boolean get() = server?.isClosed == false

    fun start() {
        if (running) return
        val s = ServerSocket(port, 20, InetAddress.getByName("127.0.0.1"))
        server = s
        pool.execute {
            while (!s.isClosed) {
                val c = try { s.accept() } catch (e: IOException) { break }
                pool.execute { handle(c) }
            }
        }
    }

    fun stop() {
        try { server?.close() } catch (_: IOException) { }
        server = null
        pool.shutdownNow()
    }

    // ------------------------------------------------------------------ HTTP

    private class Req(val method: String, val path: String, val headers: Map<String, String>, val body: ByteArray)

    private fun readReq(inp: InputStream): Req? {
        val head = ByteArrayOutputStream()
        var last4 = 0
        while (true) {
            val b = inp.read()
            if (b < 0) return null
            head.write(b)
            last4 = (last4 shl 8) or b
            if (last4 == 0x0D0A0D0A) break
            if (head.size() > 32 * 1024) return null
        }
        val lines = head.toString("ISO-8859-1").split("\r\n")
        val parts = lines[0].split(" ")
        if (parts.size < 2) return null
        val headers = HashMap<String, String>()
        for (l in lines.drop(1)) {
            val i = l.indexOf(':')
            if (i > 0) headers[l.substring(0, i).trim().lowercase()] = l.substring(i + 1).trim()
        }
        val len = headers["content-length"]?.toIntOrNull() ?: 0
        if (len < 0 || len > MAX_BODY) return null
        val body = ByteArray(len)
        var off = 0
        while (off < len) {
            val n = inp.read(body, off, len - off)
            if (n < 0) return null
            off += n
        }
        return Req(parts[0].uppercase(), parts[1].substringBefore('?'), headers, body)
    }

    private fun send(c: Socket, code: Int, reason: String, body: String = "", type: String = "application/json") {
        val b = body.toByteArray(StandardCharsets.UTF_8)
        val h = "HTTP/1.1 $code $reason\r\nContent-Type: $type; charset=utf-8\r\nContent-Length: ${b.size}\r\n" +
            "Access-Control-Allow-Origin: *\r\nAccess-Control-Allow-Headers: *\r\nAccess-Control-Allow-Methods: POST, GET, DELETE, OPTIONS\r\n" +
            "Connection: close\r\n\r\n"
        c.getOutputStream().apply { write(h.toByteArray(StandardCharsets.ISO_8859_1)); write(b); flush() }
    }

    private fun sameToken(a: String): Boolean =
        MessageDigest.isEqual(a.toByteArray(), token.toByteArray())

    private fun handle(c: Socket) {
        try {
            c.soTimeout = 30_000
            val r = readReq(c.getInputStream()) ?: return
            val segs = r.path.trim('/').split('/')
            val bearer = r.headers["authorization"]?.removePrefix("Bearer ")?.trim()
            val authed = when {
                segs.size == 2 && segs[1] == "mcp" && sameToken(segs[0]) -> true
                segs.size == 1 && segs[0] == "mcp" && bearer != null && sameToken(bearer) -> true
                else -> false
            }
            when {
                r.method == "OPTIONS" -> send(c, 204, "No Content")
                !authed -> send(c, 404, "Not Found", "{\"error\":\"not found\"}")
                r.method == "POST" -> {
                    val out = try { dispatchBody(String(r.body, StandardCharsets.UTF_8)) } catch (e: Exception) {
                        error(JSONObject.NULL, -32700, "Parse error: ${e.message}").toString()
                    }
                    if (out == null) send(c, 202, "Accepted") else send(c, 200, "OK", out)
                }
                r.method == "DELETE" -> send(c, 200, "OK")
                else -> send(c, 405, "Method Not Allowed", "{\"error\":\"use POST\"}")
            }
        } catch (_: Exception) {
        } finally {
            try { c.close() } catch (_: IOException) { }
        }
    }

    // ------------------------------------------------------------------ JSON-RPC

    private fun error(id: Any?, code: Int, msg: String) =
        JSONObject().put("jsonrpc", "2.0").put("id", id ?: JSONObject.NULL)
            .put("error", JSONObject().put("code", code).put("message", msg))

    /** Returns the HTTP body, or null when the message(s) were only notifications. */
    private fun dispatchBody(body: String): String? {
        val t = body.trim()
        if (t.startsWith("[")) {
            val arr = JSONArray(t)
            val res = JSONArray()
            for (i in 0 until arr.length()) rpc(arr.getJSONObject(i))?.let { res.put(it) }
            return if (res.length() == 0) null else res.toString()
        }
        return rpc(JSONObject(t))?.toString()
    }

    private fun rpc(m: JSONObject): JSONObject? {
        val id = if (m.has("id")) m.get("id") else null
        val method = m.optString("method")
        if (id == null) return null // notification (e.g. notifications/initialized)
        val ok = { result: JSONObject -> JSONObject().put("jsonrpc", "2.0").put("id", id).put("result", result) }
        return when (method) {
            "initialize" -> ok(
                JSONObject()
                    .put("protocolVersion", m.optJSONObject("params")?.optString("protocolVersion").orEmpty().ifEmpty { "2025-06-18" })
                    .put("capabilities", JSONObject().put("tools", JSONObject().put("listChanged", false)))
                    .put("serverInfo", JSONObject().put("name", "codebox").put("version", "1.0"))
                    .put(
                        "instructions",
                        "Tools operate on the git repositories stored in the CodeBox Android app. " +
                            "Call list_repos first, then use the repo folder name in every other tool. " +
                            "Edit files, then git_commit and git_push to publish."
                    )
            )
            "ping" -> ok(JSONObject())
            "tools/list" -> ok(JSONObject().put("tools", toolList()))
            "tools/call" -> {
                val p = m.optJSONObject("params") ?: JSONObject()
                val name = p.optString("name")
                val args = p.optJSONObject("arguments") ?: JSONObject()
                ok(callTool(name, args))
            }
            else -> error(id, -32601, "Method not found: $method")
        }
    }

    // ------------------------------------------------------------------ tools

    private fun tool(name: String, desc: String, props: Map<String, Pair<String, String>>, required: List<String>): JSONObject {
        val p = JSONObject()
        for ((k, v) in props) p.put(k, JSONObject().put("type", v.first).put("description", v.second))
        return JSONObject().put("name", name).put("description", desc).put(
            "inputSchema",
            JSONObject().put("type", "object").put("properties", p).put("required", JSONArray(required))
        )
    }

    private val REPO = "repo" to ("string" to "Repository folder name from list_repos (e.g. owner__name)")
    private val PATH = "path" to ("string" to "Path relative to the repository root")

    private fun toolList(): JSONArray = JSONArray().apply {
        put(tool("list_repos", "List repositories on the device.", emptyMap(), emptyList()))
        put(tool("clone_repo", "Clone a GitHub repository by URL into CodeBox.", mapOf("url" to ("string" to "https://github.com/owner/name")), listOf("url")))
        put(tool("create_repo", "Create a new local repository (README + first commit on main). Not pushed anywhere.", mapOf("name" to ("string" to "Folder/repo name")), listOf("name")))
        put(tool("list_files", "List files and folders. depth 1 = direct children (default), up to 6 for a tree.", mapOf(REPO, PATH, "depth" to ("integer" to "1-6")), listOf("repo")))
        put(tool("read_file", "Read a text file. Large files are returned in chunks via offset/limit (characters).", mapOf(REPO, PATH, "offset" to ("integer" to "start character, default 0"), "limit" to ("integer" to "max characters, default 60000")), listOf("repo", "path")))
        put(tool("write_file", "Create or overwrite a file (parent folders are created).", mapOf(REPO, PATH, "content" to ("string" to "Full file content")), listOf("repo", "path", "content")))
        put(tool("edit_file", "Replace text in a file. old_text must match exactly once unless replace_all is true.", mapOf(REPO, PATH, "old_text" to ("string" to "Exact text to find"), "new_text" to ("string" to "Replacement"), "replace_all" to ("boolean" to "Replace every occurrence")), listOf("repo", "path", "old_text", "new_text")))
        put(tool("make_dir", "Create a folder (and parents).", mapOf(REPO, PATH), listOf("repo", "path")))
        put(tool("delete_path", "Delete a file or folder (recursive). Cannot touch .git.", mapOf(REPO, PATH), listOf("repo", "path")))
        put(tool("move_path", "Move/rename a file or folder inside the repository.", mapOf(REPO, "from" to ("string" to "Source path"), "to" to ("string" to "Destination path")), listOf("repo", "from", "to")))
        put(tool("search", "Search text in files (plain text or regex).", mapOf(REPO, "query" to ("string" to "Text or regex"), PATH, "regex" to ("boolean" to "Treat query as regex")), listOf("repo", "query")))
        put(tool("run_command", "Run a shell command in the repository (CodeBox shell, or Termux if enabled). 120 s timeout.", mapOf(REPO, "command" to ("string" to "Command line"), "dir" to ("string" to "Working folder relative to repo, default root")), listOf("repo", "command")))
        put(tool("git_status", "Show branch and changed files.", mapOf(REPO), listOf("repo")))
        put(tool("git_diff", "Show uncommitted changes (unified diff).", mapOf(REPO, "staged" to ("boolean" to "Staged changes only")), listOf("repo")))
        put(tool("git_log", "Recent commits.", mapOf(REPO, "count" to ("integer" to "default 20")), listOf("repo")))
        put(tool("git_commit", "Stage everything and commit.", mapOf(REPO, "message" to ("string" to "Commit message")), listOf("repo", "message")))
        put(tool("git_pull", "Pull from origin.", mapOf(REPO), listOf("repo")))
        put(tool("git_push", "Push the current branch to origin (uses the GitHub token saved in CodeBox).", mapOf(REPO), listOf("repo")))
        put(tool("git_branches", "List branches.", mapOf(REPO), listOf("repo")))
        put(tool("git_checkout", "Switch branch, optionally creating it.", mapOf(REPO, "branch" to ("string" to "Branch name"), "create" to ("boolean" to "Create it")), listOf("repo", "branch")))
    }

    private fun callTool(name: String, a: JSONObject): JSONObject {
        val text = try {
            synchronized(toolLock) { run(name, a) }
        } catch (e: ToolError) {
            return result(e.message ?: "error", true)
        } catch (e: Exception) {
            return result("${e.javaClass.simpleName}: ${e.message}", true)
        }
        return result(text, false)
    }

    private fun result(text: String, isError: Boolean): JSONObject {
        val t = if (text.length > MAX_OUT) text.take(MAX_OUT) + "\n…[truncated ${text.length - MAX_OUT} chars]" else text
        return JSONObject().put("content", JSONArray().put(JSONObject().put("type", "text").put("text", t))).put("isError", isError)
    }

    private class ToolError(msg: String) : Exception(msg)

    private fun repoDir(a: JSONObject): File {
        val root = rootProvider().canonicalFile
        val n = a.optString("repo")
        if (n.isEmpty() || n.contains('/') || n.contains('\\') || n == "." || n == "..") throw ToolError("Invalid repo name: '$n'. Call list_repos.")
        val d = File(root, n).canonicalFile
        if (d.parentFile != root || !d.isDirectory) throw ToolError("Repository '$n' not found. Call list_repos.")
        git.reposRoot = root
        return d
    }

    /** Resolves [rel] inside [repo]; refuses anything that escapes it, and (for writes) anything inside .git. */
    private fun inRepo(repo: File, rel: String, write: Boolean = false): File {
        val f = File(repo, rel.trimStart('/')).canonicalFile
        if (f != repo && !f.path.startsWith(repo.path + File.separator)) throw ToolError("Path escapes the repository: $rel")
        val top = f.relativeTo(repo).path.substringBefore(File.separatorChar)
        if (write && top == ".git") throw ToolError("Refusing to modify .git")
        return f
    }

    private fun run(name: String, a: JSONObject): String {
        when (name) {
            "list_repos" -> {
                val root = rootProvider()
                val dirs = root.listFiles { f -> f.isDirectory }?.sortedBy { it.name }.orEmpty()
                if (dirs.isEmpty()) return "No repositories. Use clone_repo or create_repo."
                return dirs.joinToString("\n") { d ->
                    val g = File(d, ".git").exists()
                    val info = if (g) try { git.status(d).let { "branch ${it.branch}, ${it.changes.size} change(s), origin ${it.remote}" } } catch (e: Exception) { "git error" } else "no .git"
                    "${d.name}  [$info]"
                }
            }
            "clone_repo" -> {
                val url = a.getString("url").trim()
                val root = rootProvider().also { git.reposRoot = it }
                val dir = File(root, git.dirNameFor(url))
                if (dir.exists()) throw ToolError("${dir.name} already exists")
                try { git.clone(url, dir) } catch (e: Exception) { FileOps.deleteTree(dir, busybox); throw e }
                return "Cloned into ${dir.name}"
            }
            "create_repo" -> {
                val n = a.getString("name").trim()
                if (!Regex("[A-Za-z0-9._-]+").matches(n) || n.startsWith(".")) throw ToolError("Use letters, digits, . _ - only")
                val dir = File(rootProvider(), n)
                if (dir.exists()) throw ToolError("$n already exists")
                return git.createNew(dir, n, null)
            }
            "list_files" -> {
                val repo = repoDir(a)
                val base = inRepo(repo, a.optString("path"))
                if (!base.isDirectory) throw ToolError("Not a folder: ${a.optString("path")}")
                val depth = a.optInt("depth", 1).coerceIn(1, 6)
                val sb = StringBuilder()
                var count = 0
                fun walk(d: File, lvl: Int) {
                    for (k in d.listFiles().orEmpty().sortedWith(compareBy({ !it.isDirectory }, { it.name.lowercase() }))) {
                        if (k.name == ".git" && lvl == 1 && d == repo) continue
                        if (++count > 2000) return
                        sb.append("  ".repeat(lvl - 1)).append(k.name).append(if (k.isDirectory) "/" else "  (${FileOps.humanSize(k.length())})").append('\n')
                        if (k.isDirectory && lvl < depth && k.name != ".git") walk(k, lvl + 1)
                    }
                }
                walk(base, 1)
                return sb.toString().ifEmpty { "(empty)" } + if (count > 2000) "…list cut at 2000 entries" else ""
            }
            "read_file" -> {
                val f = inRepo(repoDir(a), a.getString("path"))
                if (!f.isFile) throw ToolError("Not a file: ${a.getString("path")}")
                if (!FileOps.isProbablyText(f)) throw ToolError("Binary file (${FileOps.humanSize(f.length())})")
                val txt = f.readText()
                val off = a.optInt("offset", 0).coerceIn(0, txt.length)
                val lim = a.optInt("limit", 60000).coerceIn(1, MAX_OUT)
                val end = minOf(txt.length, off + lim)
                return txt.substring(off, end) + if (end < txt.length) "\n…[more: total ${txt.length} chars, next offset $end]" else ""
            }
            "write_file" -> {
                val f = inRepo(repoDir(a), a.getString("path"), true)
                if (f.isDirectory) throw ToolError("Is a folder")
                f.parentFile?.mkdirs()
                val content = a.getString("content")
                f.writeText(content)
                return "Wrote ${a.getString("path")} (${content.length} chars)"
            }
            "edit_file" -> {
                val f = inRepo(repoDir(a), a.getString("path"), true)
                if (!f.isFile) throw ToolError("Not a file")
                val old = a.getString("old_text")
                if (old.isEmpty()) throw ToolError("old_text is empty")
                val txt = f.readText()
                var n = 0
                var at = txt.indexOf(old)
                while (at >= 0) { n++; at = txt.indexOf(old, at + old.length) }
                if (n == 0) throw ToolError("old_text not found")
                val all = a.optBoolean("replace_all", false)
                if (n > 1 && !all) throw ToolError("old_text matches $n times; add context or set replace_all")
                f.writeText(txt.replace(old, a.getString("new_text")))
                return "Edited ${a.getString("path")} ($n replacement(s))"
            }
            "make_dir" -> {
                val f = inRepo(repoDir(a), a.getString("path"), true)
                if (!f.isDirectory && !f.mkdirs()) throw ToolError("Cannot create folder")
                return "OK"
            }
            "delete_path" -> {
                val repo = repoDir(a)
                val f = inRepo(repo, a.getString("path"), true)
                if (f == repo) throw ToolError("Refusing to delete the repository root")
                val failed = FileOps.deleteTree(f, busybox)
                if (failed.isNotEmpty()) throw ToolError("Could not delete: ${failed.first()}")
                return "Deleted ${a.getString("path")}"
            }
            "move_path" -> {
                val repo = repoDir(a)
                val src = inRepo(repo, a.getString("from"), true)
                val dst = inRepo(repo, a.getString("to"), true)
                if (src == repo || !src.exists()) throw ToolError("Source not found")
                if (dst.exists()) throw ToolError("Destination exists")
                dst.parentFile?.mkdirs()
                if (!src.renameTo(dst)) throw ToolError("Move failed")
                return "Moved"
            }
            "search" -> {
                val repo = repoDir(a)
                val base = inRepo(repo, a.optString("path"))
                val q = a.getString("query")
                val rx = if (a.optBoolean("regex", false)) Regex(q) else null
                val sb = StringBuilder()
                var hits = 0
                fun scan(f: File) {
                    if (hits >= 200) return
                    if (f.isDirectory) {
                        if (f.name == ".git" || f.name == "node_modules" || f.name == "build") return
                        f.listFiles()?.sortedBy { it.name }?.forEach { scan(it) }
                    } else if (f.length() < 1_000_000 && FileOps.isProbablyText(f)) {
                        f.useLines { ls ->
                            ls.forEachIndexed { i, l ->
                                if (hits < 200 && (rx?.containsMatchIn(l) ?: l.contains(q))) {
                                    hits++
                                    sb.append(f.relativeTo(repo).path).append(':').append(i + 1).append(": ").append(l.take(240)).append('\n')
                                }
                            }
                        }
                    }
                }
                scan(base)
                return sb.toString().ifEmpty { "No matches" }
            }
            "run_command" -> {
                val repo = repoDir(a)
                val cwd = inRepo(repo, a.optString("dir"))
                val sh = shells.getOrPut(repo.path) { Shell(git, rootProvider(), repo, busybox, toolsDir) }
                sh.cwd = cwd
                val fut = pool.submit(Callable { sh.run(a.getString("command")) })
                val r = try { fut.get(120, TimeUnit.SECONDS) } catch (e: TimeoutException) {
                    fut.cancel(true); throw ToolError("Timed out after 120 s")
                }
                return buildString {
                    append(r.out)
                    if (r.err.isNotEmpty()) append("\n[stderr]\n").append(r.err)
                    append("\n[exit ${r.code}]")
                }
            }
            "git_status" -> {
                val s = git.status(repoDir(a))
                return "On branch ${s.branch} (ahead ${s.ahead}, behind ${s.behind}) origin ${s.remote}\n" +
                    (if (s.changes.isEmpty()) "clean" else s.changes.joinToString("\n") { "${it.code} ${it.path}" })
            }
            "git_diff" -> return git.diff(repoDir(a), a.optBoolean("staged", false)).ifEmpty { "No changes" }
            "git_log" -> return git.log(repoDir(a), a.optInt("count", 20).coerceIn(1, 100))
            "git_commit" -> return git.commitAll(repoDir(a), a.getString("message"))
            "git_pull" -> return git.pull(repoDir(a))
            "git_push" -> return git.push(repoDir(a))
            "git_branches" -> return git.branches(repoDir(a)).joinToString("\n")
            "git_checkout" -> {
                git.switchBranch(repoDir(a), a.getString("branch"), a.optBoolean("create", false))
                return "On ${a.getString("branch")}"
            }
            else -> throw ToolError("Unknown tool: $name")
        }
    }

    companion object {
        private const val MAX_BODY = 8 * 1024 * 1024
        private const val MAX_OUT = 100_000
    }
}
