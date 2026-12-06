package dev.codebox.data

import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

data class CmdResult(val out: String = "", val err: String = "", val code: Int = 0)

private class Tok(val s: String, val op: Boolean = false, val glob: Boolean = false)
private class Seg(val cmds: List<List<Tok>>, val next: String)

/**
 * Small bash-like shell: quotes, $VARS, ~, globs, pipes, && || ;, > >>.
 * Common commands are implemented natively (Android has no GNU userland);
 * unknown commands fall back to the device's /system/bin tools.
 */
class Shell(
    private val git: GitOps,
    homeDir: File,
    start: File,
    private val busybox: File? = null,
    /** Private app folder for the BusyBox applet symlinks (symlinks cannot live on shared storage). */
    private val toolsDir: File? = null
) {
    val home: File = homeDir.canonicalFile
    var cwd: File = start.canonicalFile
    private val env = mutableMapOf("HOME" to home.path, "USER" to "codebox", "SHELL" to "codebox-sh")

    /** Link to the Termux app (null = not wired up). */
    var termux: TermuxLink? = null
    /** true = every line is executed by Termux's bash instead of the built-in shell. */
    var useTermux = false
    /** Called by the `edit <file>` command. */
    var onEdit: ((File) -> Unit)? = null

    fun prompt(): String {
        val p = cwd.path
        val shown = if (p == home.path) "~" else if (p.startsWith(home.path + "/")) "~" + p.removePrefix(home.path) else p
        return (if (useTermux) "[termux] " else "") + "$shown $"
    }

    /** If the folder we were in has been deleted (rm -rf, deleted from the Files tab, ...) step up to one that exists. */
    private fun fixCwd() {
        if (cwd.isDirectory) return
        var c: File? = cwd.parentFile
        while (c != null && !c.isDirectory) c = c.parentFile
        cwd = if (c != null && FileOps.isInside(c, home)) c else if (home.isDirectory) home else (c ?: home)
    }

    // ---------- parsing ----------

    private fun getVar(k: String): String = if (k == "PWD") cwd.path else env[k] ?: ""

    private fun variable(s: String, start: Int, sb: StringBuilder): Int {
        var i = start + 1
        if (i < s.length && s[i] == '{') {
            val end = s.indexOf('}', i)
            if (end > 0) { sb.append(getVar(s.substring(i + 1, end))); return end + 1 }
            sb.append('$'); return start + 1
        }
        val b = i
        while (i < s.length && (s[i].isLetterOrDigit() || s[i] == '_')) i++
        if (i == b) { sb.append('$'); return start + 1 }
        sb.append(getVar(s.substring(b, i)))
        return i
    }

    private fun tokenize(line: String): List<Tok> {
        val out = mutableListOf<Tok>()
        val sb = StringBuilder()
        var has = false
        var glob = false
        fun flush() {
            if (has) { out.add(Tok(sb.toString(), false, glob)); sb.setLength(0); has = false; glob = false }
        }
        var i = 0
        val n = line.length
        while (i < n) {
            val c = line[i]
            when {
                c == '\'' -> {
                    has = true; i++
                    while (i < n && line[i] != '\'') { sb.append(line[i]); i++ }
                    if (i >= n) throw IllegalArgumentException("unterminated '")
                    i++
                }
                c == '"' -> {
                    has = true; i++
                    while (i < n && line[i] != '"') {
                        if (line[i] == '\\' && i + 1 < n && (line[i + 1] == '"' || line[i + 1] == '\\' || line[i + 1] == '$')) {
                            sb.append(line[i + 1]); i += 2
                        } else if (line[i] == '$') {
                            i = variable(line, i, sb)
                        } else {
                            sb.append(line[i]); i++
                        }
                    }
                    if (i >= n) throw IllegalArgumentException("unterminated \"")
                    i++
                }
                c == '\\' && i + 1 < n && (line[i + 1] == '\n' || line[i + 1] == '\r') -> i += 2
                c == '\\' && i + 1 < n -> { has = true; sb.append(line[i + 1]); i += 2 }
                c == '$' -> { has = true; i = variable(line, i, sb) }
                c == '~' && !has && (i + 1 >= n || line[i + 1] == '/' || line[i + 1].isWhitespace()) -> {
                    has = true; sb.append(home.path); i++
                }
                c == '\r' -> { flush(); i++ }
                c == '\n' -> {
                    // A pasted multi-line script: each line is its own command (like ';'), except after && || |
                    flush()
                    val last = out.lastOrNull()?.takeIf { it.op }?.s
                    if (last != "&&" && last != "||" && last != "|") out.add(Tok(";", true))
                    i++
                }
                c.isWhitespace() -> { flush(); i++ }
                c == '#' && !has -> { while (i < n && line[i] != '\n') i++ }
                c == '|' || c == '&' || c == ';' || c == '>' -> {
                    flush()
                    val two = if (i + 1 < n) line.substring(i, i + 2) else ""
                    if (two == "||" || two == "&&" || two == ">>") {
                        out.add(Tok(two, true)); i += 2
                    } else if (c == '&') {
                        throw IllegalArgumentException("background jobs (&) are not supported")
                    } else {
                        out.add(Tok(c.toString(), true)); i++
                    }
                }
                else -> {
                    has = true
                    if (c == '*' || c == '?' || c == '[') glob = true
                    sb.append(c); i++
                }
            }
        }
        flush()
        return out
    }

    private fun globRegex(g: String, ignoreCase: Boolean): Regex {
        val sb = StringBuilder()
        var i = 0
        while (i < g.length) {
            val c = g[i]
            val close = if (c == '[') g.indexOf(']', i + 2) else -1
            when {
                c == '*' -> sb.append(".*")
                c == '?' -> sb.append('.')
                close > 0 -> {   // [abc], [a-z], [!.] / [^.]
                    var body = g.substring(i + 1, close)
                    val neg = body.startsWith("!") || body.startsWith("^")
                    if (neg) body = body.substring(1)
                    body = body.replace("\\", "\\\\").replace("[", "\\[").replace("^", "\\^").replace("&", "\\&")
                    sb.append(if (neg) "[^" else "[").append(body).append(']')
                    i = close
                }
                else -> sb.append(Regex.escape(c.toString()))
            }
            i++
        }
        return Regex(sb.toString(), if (ignoreCase) setOf(RegexOption.IGNORE_CASE) else emptySet())
    }

    private fun expandGlob(p: String): List<String> {
        val dirPart = p.substringBeforeLast('/', "")
        val pat = p.substringAfterLast('/')
        if (dirPart.contains('*') || dirPart.contains('?')) return listOf(p)
        val dir = if (dirPart.isEmpty() && !p.startsWith("/")) cwd else resolve(dirPart.ifEmpty { "/" })
        val rx = globRegex(pat, false)
        val hits = dir.listFiles()
            ?.filter { rx.matches(it.name) && (pat.startsWith(".") || !it.name.startsWith(".")) }
            ?.map { it.name }?.sorted().orEmpty()
        return if (hits.isEmpty()) listOf(p) else hits.map { if (dirPart.isEmpty()) it else "$dirPart/$it" }
    }

    fun resolve(p: String): File = when {
        p == "~" -> home
        File(p).isAbsolute -> File(p)
        else -> File(cwd, p)
    }

    // ---------- execution ----------

    fun run(rawLine: String): CmdResult {
        fixCwd()
        val r = if (useTermux) runInTermux(rawLine) else runBuiltin(rawLine)
        val gone = !cwd.isDirectory
        fixCwd()
        return if (gone) CmdResult(r.out, r.err + "note: the folder you were in no longer exists - moved to ${cwd.path}\n", r.code) else r
    }

    private fun runInTermux(line: String): CmdResult {
        val t0 = line.trim()
        if (t0 == "help") return CmdResult(HELP)
        if (t0 == "edit" || t0.startsWith("edit ")) {
            val arg = t0.removePrefix("edit").trim().trim('"', '\'')
            return dispatch(if (arg.isEmpty()) listOf("edit") else listOf("edit", arg), null)
        }
        val link = termux ?: return fail("Termux bridge is not available")
        link.ready(cwd)?.let { return fail(it) }
        // Run the line, then report the final directory so `cd` keeps working between commands.
        val script = line + "\n__cb_ec=\$?\nprintf '\\n__CBPWD__%s' \"\$PWD\"\nexit \$__cb_ec\n"
        val r = link.run(script, cwd, null)
        val marker = "\n__CBPWD__"
        val idx = r.out.lastIndexOf(marker)
        if (idx < 0) return r
        val d = File(r.out.substring(idx + marker.length).trim())
        if (d.isDirectory) cwd = d.canonicalFile
        return CmdResult(r.out.substring(0, idx), r.err, r.code)
    }

    private fun q(s: String) = "'" + s.replace("'", "'\\''") + "'"

    /** A single command that the device does not have: try it in Termux. null = Termux is not usable. */
    private fun viaTermux(a: List<String>, stdin: String?): CmdResult? {
        val t = termux ?: return null
        if (t.ready(cwd) != null) return null
        return t.run(a.joinToString(" ") { q(it) }, cwd, stdin)
    }

    private fun runBuiltin(rawLine: String): CmdResult {
        val line = rawLine.replace("2>&1", "").replace("2>/dev/null", "")
        val toks = try { tokenize(line) } catch (e: IllegalArgumentException) {
            return CmdResult(err = "syntax error: ${e.message}\n", code = 2)
        }
        if (toks.isEmpty()) return CmdResult()

        val segs = mutableListOf<Seg>()
        var cmds = mutableListOf<List<Tok>>()
        var cur = mutableListOf<Tok>()
        for (t in toks) {
            if (t.op && t.s == "|") {
                cmds.add(cur); cur = mutableListOf()
            } else if (t.op && (t.s == "&&" || t.s == "||" || t.s == ";")) {
                cmds.add(cur); segs.add(Seg(cmds, t.s)); cmds = mutableListOf(); cur = mutableListOf()
            } else {
                cur.add(t)
            }
        }
        cmds.add(cur); segs.add(Seg(cmds, ""))

        val out = StringBuilder()
        val err = StringBuilder()
        var prev = 0
        var gate = ";"
        for (seg in segs) {
            val go = when (gate) {
                "&&" -> prev == 0
                "||" -> prev != 0
                else -> true
            }
            if (go) {
                val r = runPipeline(seg.cmds)
                out.append(r.out); err.append(r.err); prev = r.code
            }
            gate = seg.next
        }
        return CmdResult(out.toString(), err.toString(), prev)
    }

    private fun runPipeline(cmds: List<List<Tok>>): CmdResult {
        var input: String? = null
        val err = StringBuilder()
        var last = CmdResult()
        for (c in cmds) {
            if (c.isEmpty()) continue
            var args = c
            var target: String? = null
            var append = false
            val ri = c.indexOfFirst { it.op && (it.s == ">" || it.s == ">>") }
            if (ri >= 0) {
                val t = c.getOrNull(ri + 1) ?: return CmdResult(err = "syntax error near '>'\n", code = 2)
                target = t.s; append = c[ri].s == ">>"
                args = c.subList(0, ri) + c.drop(ri + 2)
            }
            val words = args.flatMap { if (it.glob) expandGlob(it.s) else listOf(it.s) }
            if (words.isEmpty()) continue
            val r = dispatch(words, input)
            err.append(r.err)
            if (target != null) {
                try {
                    if (target != "/dev/null") {
                        val f = resolve(target)
                        if (append) f.appendText(r.out) else f.writeText(r.out)
                    }
                } catch (e: IOException) {
                    err.append("$target: ${e.message}\n")
                }
                input = ""
                last = CmdResult("", "", r.code)
            } else {
                input = r.out
                last = r
            }
        }
        return CmdResult(last.out, err.toString(), last.code)
    }

    private fun fail(msg: String, code: Int = 1) = CmdResult(err = "$msg\n", code = code)

    private fun dispatch(a: List<String>, stdin: String?): CmdResult = try {
        when (a[0]) {
            "cd" -> cd(a)
            "pwd" -> CmdResult(cwd.path + "\n")
            "echo" -> {
                val nl = a.getOrNull(1) != "-n"
                CmdResult(a.drop(if (nl) 1 else 2).joinToString(" ") + if (nl) "\n" else "")
            }
            "ls" -> ls(a)
            "cat" -> cat(a, stdin)
            "mkdir" -> mkdir(a)
            "touch" -> touch(a)
            "rm" -> rm(a)
            "cp" -> cp(a)
            "mv" -> mv(a)
            "head" -> headTail(a, stdin, true)
            "tail" -> headTail(a, stdin, false)
            "wc" -> wc(a, stdin)
            "grep", "egrep" -> grep(a, stdin)
            "find" -> find(a)
            "sed" -> sed(a, stdin)
            "unzip" -> unzip(a)
            "zip" -> zip(a)
            "git" -> git.cli(a.drop(1), cwd)
            "export" -> {
                for (kv in a.drop(1)) if (kv.contains('=')) env[kv.substringBefore('=')] = kv.substringAfter('=')
                CmdResult()
            }
            "env" -> CmdResult(env.entries.joinToString("\n") { "${it.key}=${it.value}" } + "\n")
            "whoami" -> CmdResult("codebox\n")
            "true" -> CmdResult()
            "false" -> CmdResult(code = 1)
            "help" -> CmdResult(HELP)
            "edit", "open" -> {
                val f = resolve(a.getOrNull(1) ?: return fail("usage: edit <file>", 2))
                if (f.isDirectory) fail("edit: ${a[1]}: Is a directory")
                else {
                    if (!f.exists()) { f.parentFile?.mkdirs(); f.createNewFile() }
                    val cb = onEdit ?: return fail("edit: editor not available")
                    cb(f)
                    CmdResult("Opening ${f.name} in the editor…\n")
                }
            }
            "bash", "sh" ->
                if (busybox != null) external(listOf(busybox.path, "sh") + a.drop(1), stdin)
                else external(listOf("/system/bin/sh") + a.drop(1), stdin)
            else -> {
                val r = if (busybox != null && a[0] in applets) external(listOf(busybox.path, a[0]) + a.drop(1), stdin)
                else external(a, stdin)
                if (r.code != 127) r
                else viaTermux(a, stdin) ?: CmdResult(
                    err = "${a[0]}: command not found\n" +
                        "tip: switch to Termux (Terminal tab > Termux) to use its full package set.\n",
                    code = 127
                )
            }
        }
    } catch (e: Exception) {
        CmdResult(err = "${a[0]}: ${e.message ?: e.toString()}\n", code = 1)
    }

    // ---------- BusyBox (optional, bundled as libbusybox.so) ----------

    /** Applet names reported by `busybox --list` (empty when BusyBox is not bundled). */
    private val applets: Set<String> by lazy {
        val bb = busybox ?: return@lazy emptySet<String>()
        try {
            val p = ProcessBuilder(bb.path, "--list").redirectErrorStream(true).start()
            val out = p.inputStream.bufferedReader().readText()
            p.waitFor(5, TimeUnit.SECONDS)
            out.lines().map { it.trim() }.filter { it.isNotEmpty() }.toSet()
        } catch (e: Exception) { emptySet() }
    }

    /** Symlinks applet -> libbusybox.so so that `sh -c 'sort | tr'` finds the applets through PATH. */
    private val binDir: File? by lazy {
        val bb = busybox ?: return@lazy null
        try {
            val dir = File(toolsDir ?: home.parentFile ?: home, "bb-bin").apply { mkdirs() }
            for (name in applets) {
                val link = File(dir, name)
                if (!link.exists()) java.nio.file.Files.createSymbolicLink(link.toPath(), bb.toPath())
            }
            dir
        } catch (e: Exception) { null }
    }

    private fun external(a: List<String>, stdin: String?): CmdResult {
        val pb = ProcessBuilder(a).directory(cwd).redirectErrorStream(true)
        pb.environment()["HOME"] = home.path
        binDir?.let { pb.environment()["PATH"] = it.path + ":" + (System.getenv("PATH") ?: "/system/bin") }
        val p = try { pb.start() } catch (e: IOException) {
            return CmdResult(err = "${a[0]}: command not found\n", code = 127)
        }
        thread {
            try { p.outputStream.use { o -> if (stdin != null) o.write(stdin.toByteArray()) } } catch (e: IOException) {}
        }
        val sb = StringBuilder()
        val reader = thread { sb.append(p.inputStream.bufferedReader().readText()) }
        if (!p.waitFor(60, TimeUnit.SECONDS)) {
            p.destroy(); reader.join(1000)
            return CmdResult(sb.toString(), "timed out after 60s\n", 124)
        }
        reader.join()
        return CmdResult(sb.toString(), "", p.exitValue())
    }

    // ---------- builtins ----------

    private fun cd(a: List<String>): CmdResult {
        val target = if (a.size < 2) home else resolve(a[1])
        val c = target.canonicalFile
        if (!c.isDirectory) return fail("cd: ${a.getOrElse(1) { "" }}: No such directory")
        cwd = c
        return CmdResult()
    }

    private fun ls(a: List<String>): CmdResult {
        val flags = a.drop(1).filter { it.startsWith("-") && it.length > 1 }.joinToString("")
        val long = 'l' in flags
        val all = 'a' in flags
        val targets = a.drop(1).filter { !it.startsWith("-") }.ifEmpty { listOf(".") }
        val out = StringBuilder()
        val err = StringBuilder()
        val fmt = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US)
        for (p in targets) {
            val f = resolve(p)
            if (!f.exists()) { err.append("ls: $p: No such file or directory\n"); continue }
            if (targets.size > 1 && f.isDirectory) out.append("$p:\n")
            val items = if (f.isDirectory) {
                f.listFiles()?.filter { all || !it.name.startsWith(".") }
                    ?.sortedWith(compareBy({ !it.isDirectory }, { it.name.lowercase() })).orEmpty()
            } else listOf(f)
            for (x in items) {
                val name = x.name + if (x.isDirectory) "/" else ""
                if (long) out.append("${if (x.isDirectory) "d" else "-"} ${x.length().toString().padStart(9)} ${fmt.format(Date(x.lastModified()))} $name\n")
                else out.append(name).append('\n')
            }
        }
        return CmdResult(out.toString(), err.toString(), if (err.isEmpty()) 0 else 1)
    }

    private fun cat(a: List<String>, stdin: String?): CmdResult {
        val files = a.drop(1)
        if (files.isEmpty()) return CmdResult(stdin.orEmpty())
        val out = StringBuilder()
        val err = StringBuilder()
        for (p in files) {
            val f = resolve(p)
            when {
                !f.exists() -> err.append("cat: $p: No such file or directory\n")
                f.isDirectory -> err.append("cat: $p: Is a directory\n")
                f.length() > 5_000_000 -> err.append("cat: $p: file too large\n")
                else -> out.append(f.readText())
            }
        }
        return CmdResult(out.toString(), err.toString(), if (err.isEmpty()) 0 else 1)
    }

    private fun mkdir(a: List<String>): CmdResult {
        val err = StringBuilder()
        for (p in a.drop(1).filter { !it.startsWith("-") }) {
            val f = resolve(p)
            if (f.exists()) { if (!a.contains("-p")) err.append("mkdir: $p: File exists\n") }
            else if (!f.mkdirs()) err.append("mkdir: $p: cannot create directory\n")
        }
        return CmdResult("", err.toString(), if (err.isEmpty()) 0 else 1)
    }

    private fun touch(a: List<String>): CmdResult {
        for (p in a.drop(1).filter { !it.startsWith("-") }) {
            val f = resolve(p)
            if (f.exists()) f.setLastModified(System.currentTimeMillis()) else { f.parentFile?.mkdirs(); f.createNewFile() }
        }
        return CmdResult()
    }

    private fun rm(a: List<String>): CmdResult {
        val flags = a.drop(1).filter { it.startsWith("-") }.joinToString("")
        val rec = 'r' in flags || 'R' in flags
        val force = 'f' in flags
        val err = StringBuilder()
        val notes = StringBuilder()
        for (p in a.drop(1).filter { !it.startsWith("-") }) {
            // Same safety net as GNU rm: `rm -rf .` / `rm -rf ..` would wipe the folder you are standing in.
            if (p == "." || p == ".." || p.endsWith("/.") || p.endsWith("/..")) {
                err.append("rm: refusing to remove '.' or '..' directory: skipping '$p'\n"); continue
            }
            val f = resolve(p)
            val exists = f.exists() || Files.isSymbolicLink(f.toPath())
            val canon = f.canonicalPath
            when {
                !exists -> if (!force) err.append("rm: $p: No such file or directory\n")
                f.isDirectory && !Files.isSymbolicLink(f.toPath()) && !rec -> err.append("rm: $p: is a directory (use -r)\n")
                canon == "/" || canon == home.path || home.path.startsWith("$canon/") ->
                    err.append("rm: refusing to remove '$p' (that is the folder holding all repositories)\n")
                else -> {
                    val failed = FileOps.deleteTree(f, busybox)
                    if (failed.isNotEmpty()) err.append("rm: cannot remove '$p': ${failed.first()}\n")
                    else if (f.name == ".git")
                        notes.append("note: .git removed - this folder is no longer a Git repository. Run 'git init', or delete the folder from the Home screen.\n")
                }
            }
        }
        return CmdResult("", err.toString() + notes.toString(), if (err.isEmpty()) 0 else 1)
    }

    private fun cp(a: List<String>): CmdResult {
        val rec = a.drop(1).any { it.startsWith("-") && ('r' in it || 'R' in it || 'a' in it) }
        val p = a.drop(1).filter { !it.startsWith("-") }
        if (p.size < 2) return fail("cp: missing destination operand")
        val dst = resolve(p.last())
        val err = StringBuilder()
        for (s in p.dropLast(1).map { resolve(it) }) {
            if (!s.exists()) { err.append("cp: ${s.name}: No such file or directory\n"); continue }
            if (s.isDirectory && !rec) { err.append("cp: -r not specified; omitting directory '${s.name}'\n"); continue }
            val target = if (dst.isDirectory) File(dst, s.name) else dst
            if (s.isDirectory && FileOps.isInside(target, s)) { err.append("cp: cannot copy '${s.name}' into itself\n"); continue }
            if (s.isDirectory) s.copyRecursively(target, true) else s.copyTo(target, true)
        }
        return CmdResult("", err.toString(), if (err.isEmpty()) 0 else 1)
    }

    private fun mv(a: List<String>): CmdResult {
        val p = a.drop(1).filter { !it.startsWith("-") }
        if (p.size < 2) return fail("mv: missing destination operand")
        val dst = resolve(p.last())
        val err = StringBuilder()
        for (s in p.dropLast(1).map { resolve(it) }) {
            if (!s.exists()) { err.append("mv: ${s.name}: No such file or directory\n"); continue }
            val target = if (dst.isDirectory) File(dst, s.name) else dst
            if (s.isDirectory && FileOps.isInside(target, s)) { err.append("mv: cannot move '${s.name}' into itself\n"); continue }
            if (!s.renameTo(target)) {
                if (s.isDirectory) { s.copyRecursively(target, true); FileOps.deleteTree(s, busybox) }
                else { s.copyTo(target, true); s.delete() }
            }
        }
        return CmdResult("", err.toString(), if (err.isEmpty()) 0 else 1)
    }

    private fun headTail(a: List<String>, stdin: String?, head: Boolean): CmdResult {
        var n = 10
        val files = mutableListOf<String>()
        var i = 1
        while (i < a.size) {
            val s = a[i]
            if (s == "-n") { n = a.getOrNull(i + 1)?.toIntOrNull() ?: 10; i++ }
            else if (s.startsWith("-n")) n = s.drop(2).toIntOrNull() ?: 10
            else if (s.length > 1 && s[0] == '-' && s.drop(1).all(Char::isDigit)) n = s.drop(1).toInt()
            else files.add(s)
            i++
        }
        fun cut(t: String): String {
            val ls = t.split("\n").let { if (it.lastOrNull() == "") it.dropLast(1) else it }
            val r = if (head) ls.take(n) else ls.takeLast(n)
            return r.joinToString("\n") + if (r.isEmpty()) "" else "\n"
        }
        if (files.isEmpty()) return CmdResult(cut(stdin.orEmpty()))
        val out = StringBuilder()
        for (p in files) {
            val f = resolve(p)
            if (!f.isFile) return fail("${a[0]}: $p: No such file")
            if (files.size > 1) out.append("==> $p <==\n")
            out.append(cut(f.readText()))
        }
        return CmdResult(out.toString())
    }

    private fun wc(a: List<String>, stdin: String?): CmdResult {
        val flags = a.drop(1).filter { it.startsWith("-") }.joinToString("")
        val files = a.drop(1).filter { !it.startsWith("-") }
        fun line(name: String, t: String): String {
            val cols = mutableListOf<Int>()
            if (flags.isEmpty() || 'l' in flags) cols.add(t.count { it == '\n' })
            if (flags.isEmpty() || 'w' in flags) cols.add(t.split(Regex("\\s+")).count { it.isNotEmpty() })
            if (flags.isEmpty() || 'c' in flags) cols.add(t.toByteArray().size)
            return cols.joinToString(" ") + if (name.isEmpty()) "\n" else " $name\n"
        }
        if (files.isEmpty()) return CmdResult(line("", stdin.orEmpty()))
        val out = StringBuilder()
        for (p in files) {
            val f = resolve(p)
            if (!f.isFile) return fail("wc: $p: No such file")
            out.append(line(p, f.readText()))
        }
        return CmdResult(out.toString())
    }

    private fun grep(a: List<String>, stdin: String?): CmdResult {
        var rec = false; var ic = false; var num = false; var inv = false
        var listOnly = false; var count = false; var fixed = false; var ext = a[0] == "egrep"
        val rest = mutableListOf<String>()
        for (s in a.drop(1)) {
            if (s.startsWith("--")) continue
            if (s.startsWith("-") && s.length > 1) {
                for (ch in s.drop(1)) {
                    when (ch) {
                        'r', 'R' -> rec = true
                        'i' -> ic = true
                        'n' -> num = true
                        'v' -> inv = true
                        'l' -> listOnly = true
                        'c' -> count = true
                        'F' -> fixed = true
                        'E' -> ext = true
                        else -> {}
                    }
                }
            } else rest.add(s)
        }
        var pattern = rest.firstOrNull() ?: return fail("usage: grep [-rinvlcFE] pattern [files]", 2)
        if (!ext && !fixed) pattern = pattern.replace("\\|", "|")
        val opts = if (ic) setOf(RegexOption.IGNORE_CASE) else emptySet()
        val rx = try { if (fixed) Regex(Regex.escape(pattern), opts) else Regex(pattern, opts) }
        catch (e: Exception) { return fail("grep: invalid pattern", 2) }
        val targets = rest.drop(1)
        val out = StringBuilder()
        var matched = false

        fun scan(text: String, label: String?) {
            var c = 0
            val lines = text.split("\n").let { if (it.lastOrNull() == "") it.dropLast(1) else it }
            lines.forEachIndexed { i, l ->
                if (rx.containsMatchIn(l) != inv) {
                    c++; matched = true
                    if (!listOnly && !count) {
                        if (label != null) out.append(label).append(':')
                        if (num) out.append(i + 1).append(':')
                        out.append(l).append('\n')
                    }
                }
            }
            if (count) { if (label != null) out.append(label).append(':'); out.append(c).append('\n') }
            else if (listOnly && c > 0) out.append(label ?: "(standard input)").append('\n')
        }

        fun readable(f: File) = f.length() < 5_000_000 && FileOps.isProbablyText(f)

        if (targets.isEmpty() && !rec) {
            scan(stdin.orEmpty(), null)
        } else {
            val args = targets.ifEmpty { listOf(".") }
            val err = StringBuilder()
            for (arg in args) {
                val f = resolve(arg)
                when {
                    !f.exists() -> err.append("grep: $arg: No such file or directory\n")
                    f.isFile -> if (readable(f)) scan(f.readText(), if (args.size > 1 || rec) arg else null)
                    !rec -> err.append("grep: $arg: Is a directory\n")
                    else -> f.walkTopDown().onEnter { it.name != ".git" }.filter { it.isFile }.sortedBy { it.path }.forEach {
                        if (readable(it)) scan(it.readText(), arg.trimEnd('/') + "/" + it.relativeTo(f).path)
                    }
                }
            }
            if (err.isNotEmpty()) return CmdResult(out.toString(), err.toString(), 2)
        }
        return CmdResult(out.toString(), "", if (matched) 0 else 1)
    }

    private fun find(a: List<String>): CmdResult {
        val paths = mutableListOf<String>()
        var name: Regex? = null
        var type: Char? = null
        var maxDepth = Int.MAX_VALUE
        var i = 1
        while (i < a.size) {
            when (a[i]) {
                "-name" -> { i++; name = globRegex(a.getOrNull(i).orEmpty(), false) }
                "-iname" -> { i++; name = globRegex(a.getOrNull(i).orEmpty(), true) }
                "-type" -> { i++; type = a.getOrNull(i)?.firstOrNull() }
                "-maxdepth" -> { i++; maxDepth = (a.getOrNull(i)?.toIntOrNull() ?: Int.MAX_VALUE).coerceAtLeast(1) }
                else -> if (!a[i].startsWith("-")) paths.add(a[i])
            }
            i++
        }
        val out = StringBuilder()
        for (p in paths.ifEmpty { listOf(".") }) {
            val root = resolve(p)
            if (!root.exists()) return fail("find: $p: No such file or directory")
            for (f in root.walkTopDown().maxDepth(maxDepth)) {
                if (type == 'f' && !f.isFile) continue
                if (type == 'd' && !f.isDirectory) continue
                if (name != null && !name.matches(f.name)) continue
                val r = f.relativeTo(root).path
                out.append(if (r.isEmpty()) p else p.trimEnd('/') + "/" + r).append('\n')
            }
        }
        return CmdResult(out.toString())
    }

    // sed: s/re/rep/[gi], and Np, N,Mp, $p, /re/p, Nd, N,Md, /re/d  (-n, -i supported)
    private fun sed(a: List<String>, stdin: String?): CmdResult {
        var quiet = false
        var inPlace = false
        var script: String? = null
        val files = mutableListOf<String>()
        var i = 1
        while (i < a.size) {
            val s = a[i]
            if (s == "-e") { i++; script = a.getOrNull(i) }
            else if (s.length > 1 && s[0] == '-' && script == null) {
                for (ch in s.drop(1)) { if (ch == 'n') quiet = true else if (ch == 'i') inPlace = true }
            }
            else if (script == null) script = s
            else files.add(s)
            i++
        }
        val sc = script ?: return fail("sed: missing script", 2)
        val tx = try { compileSed(sc) } catch (e: IllegalArgumentException) { return fail("sed: ${e.message}", 2) }
        fun process(text: String): String {
            val lines = text.split("\n").let { if (it.lastOrNull() == "") it.dropLast(1) else it }
            val res = tx(lines, quiet)
            return res.joinToString("\n") + if (res.isEmpty()) "" else "\n"
        }
        if (files.isEmpty()) return CmdResult(process(stdin.orEmpty()))
        val out = StringBuilder()
        for (p in files) {
            val f = resolve(p)
            if (!f.isFile) return fail("sed: $p: No such file")
            val r = process(f.readText())
            if (inPlace) f.writeText(r) else out.append(r)
        }
        return CmdResult(out.toString())
    }

    private fun convertRep(r: String): String {
        val sb = StringBuilder()
        var i = 0
        while (i < r.length) {
            val c = r[i]
            if (c == '\\' && i + 1 < r.length) {
                val n = r[i + 1]
                when {
                    n.isDigit() -> sb.append('$').append(n)
                    n == 'n' -> sb.append('\n')
                    n == 't' -> sb.append('\t')
                    n == '\\' || n == '$' -> sb.append('\\').append(n)
                    else -> sb.append(n)
                }
                i += 2
            } else if (c == '&') {
                sb.append("\$0"); i++
            } else if (c == '$') {
                sb.append("\\\$"); i++
            } else {
                sb.append(c); i++
            }
        }
        return sb.toString()
    }

    private fun compileSed(script: String): (List<String>, Boolean) -> List<String> {
        val s = script.trim()
        if (s.length > 1 && s[0] == 's' && !s[1].isLetterOrDigit() && s[1] != ' ') {
            val d = s[1]
            val parts = mutableListOf<String>()
            val cur = StringBuilder()
            var i = 2
            while (i < s.length && parts.size < 2) {
                val c = s[i]
                if (c == '\\' && i + 1 < s.length) {
                    if (s[i + 1] == d) cur.append(d) else { cur.append(c); cur.append(s[i + 1]) }
                    i += 2
                } else if (c == d) {
                    parts.add(cur.toString()); cur.setLength(0); i++
                } else {
                    cur.append(c); i++
                }
            }
            if (parts.size < 2) throw IllegalArgumentException("unterminated 's' command")
            val flags = s.substring(i)
            val rx = Regex(parts[0], if ('i' in flags || 'I' in flags) setOf(RegexOption.IGNORE_CASE) else emptySet())
            val rep = convertRep(parts[1])
            val global = 'g' in flags
            val printOnly = 'p' in flags
            return { lines, quiet ->
                val changed = lines.map { l -> if (global) rx.replace(l, rep) else rx.replaceFirst(l, rep) }
                if (quiet && printOnly) changed.filterIndexed { idx, l -> l != lines[idx] } else if (quiet) emptyList() else changed
            }
        }
        val m = Regex("^(?:(\\d+|[$])(?:,(\\d+|[$]))?|/(.+)/)\\s*([pd])$").find(s)
            ?: throw IllegalArgumentException("unsupported script '$script' (supported: s/a/b/[gi], Np, N,Mp, /re/p, Nd, /re/d)")
        val cmd = m.groupValues[4][0]
        val re = m.groupValues[3].takeIf { it.isNotEmpty() }?.let { Regex(it) }
        val from = m.groupValues[1]
        val to = m.groupValues[2]
        return { lines, quiet ->
            val total = lines.size
            fun num(x: String) = if (x == "$") total else x.toInt()
            val sel = lines.indices.filter { idx ->
                val n = idx + 1
                when {
                    re != null -> re.containsMatchIn(lines[idx])
                    to.isEmpty() -> n == num(from)
                    else -> n in num(from)..num(to)
                }
            }.toSet()
            if (cmd == 'd') lines.filterIndexed { idx, _ -> idx !in sel }
            else if (quiet) lines.filterIndexed { idx, _ -> idx in sel }
            else lines.flatMapIndexed { idx, l -> if (idx in sel) listOf(l, l) else listOf(l) }
        }
    }

    private fun unzip(a: List<String>): CmdResult {
        val args = a.drop(1)
        var dest = cwd
        var list = false
        var strip = false
        var file: String? = null
        var i = 0
        while (i < args.size) {
            when {
                args[i] == "-d" -> { i++; dest = resolve(args.getOrNull(i).orEmpty()) }
                args[i] == "-l" -> list = true
                args[i] == "-s" || args[i] == "--strip" -> strip = true
                args[i].startsWith("-") -> {}
                else -> if (file == null) file = args[i]
            }
            i++
        }
        val f = resolve(file ?: return fail("usage: unzip [-l] [-s] [-d dir] file.zip", 2))
        if (!f.isFile) return fail("unzip: ${file}: No such file")
        if (list) return CmdResult(FileOps.listZip(f).joinToString("\n") + "\n")
        val out = StringBuilder()
        val n = FileOps.unzip(f, dest, strip) { out.append("  inflating: $it\n") }
        out.append("$n file(s) extracted to ${dest.path}\n")
        return CmdResult(out.toString())
    }

    private fun zip(a: List<String>): CmdResult {
        val args = a.drop(1).filter { !it.startsWith("-") }
        if (args.size < 2) return fail("usage: zip [-r] out.zip files...", 2)
        var outFile = resolve(args[0])
        if (!outFile.name.endsWith(".zip")) outFile = File(outFile.path + ".zip")
        val items = args.drop(1).mapNotNull { p ->
            val f = resolve(p)
            if (!f.exists()) null
            else f to (if (File(p).isAbsolute) f.name else p.removePrefix("./").trimEnd('/').ifEmpty { "." })
        }
        if (items.isEmpty()) return fail("zip: nothing to add")
        outFile.parentFile?.mkdirs()
        FileOps.zip(outFile.outputStream(), items, outFile)
        return CmdResult("created ${outFile.name} (${FileOps.humanSize(outFile.length())})\n")
    }

    companion object {
        const val HELP = """CodeBox shell — bash-like, runs fully on-device.
Syntax: quotes, variables, ~, globs (* ?), pipes |, && || ;, redirects > >>
Built-in: cd pwd ls [-la] cat echo mkdir [-p] touch rm [-rf] cp [-r] mv edit <file>
          head tail wc grep [-rinvlcF] find [-name -iname -type -maxdepth]
          sed (s/a/b/g, Np, N,Mp, /re/d; -n -i) zip [-r] unzip [-l -s -d]
          export env whoami clear help
Git:      git status|add|commit -m|log|diff|pull|push|fetch|clone|checkout [-b]|branch|merge|remote|rm|restore|init|config
Anything else: BusyBox applets and the device's own tools; if a command is still missing and Termux is
connected, it runs in Termux automatically. Switch the Terminal tab to "Termux" to run EVERY line in
Termux's bash (python, node, clang, ssh, pkg ...). Setup: Terminal tab > Termux setup.
"""
    }
}
