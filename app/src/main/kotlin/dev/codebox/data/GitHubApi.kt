package dev.codebox.data

import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

data class GhUser(val login: String, val id: Long, val name: String)
data class RemoteRepo(
    val fullName: String, val cloneUrl: String, val isPrivate: Boolean, val description: String,
    val htmlUrl: String = "", val archived: Boolean = false, val defaultBranch: String = "main"
)
data class GhRun(
    val id: Long, val title: String, val status: String, val conclusion: String,
    val branch: String, val sha: String, val created: String, val htmlUrl: String = "",
    val workflow: String = ""
)
data class GhAsset(val id: Long, val name: String, val size: Long)
data class GhRelease(
    val id: Long, val tag: String, val name: String, val prerelease: Boolean, val date: String,
    val assets: List<GhAsset>, val htmlUrl: String = ""
)
data class GhArtifact(val id: Long, val name: String, val size: Long, val expired: Boolean, val date: String, val branch: String = "", val runId: Long = 0)
data class GhStep(val name: String, val status: String, val conclusion: String)
data class GhJob(val id: Long, val name: String, val conclusion: String, val status: String = "", val steps: List<GhStep> = emptyList())
data class GhWorkflow(val id: Long, val name: String, val path: String)

class CancelledException : IOException("Cancelled")

private fun JSONObject.str(k: String): String = if (isNull(k)) "" else optString(k)

internal fun parseRepo(o: JSONObject) = RemoteRepo(
    o.getString("full_name"), o.str("clone_url"), o.optBoolean("private"), o.str("description"),
    o.str("html_url"), o.optBoolean("archived"), o.str("default_branch").ifBlank { "main" }
)

object GitHubApi {
    private const val API = "https://api.github.com"

    private fun open(url: String, token: String?): HttpURLConnection {
        val c = URL(url).openConnection() as HttpURLConnection
        c.connectTimeout = 15_000
        c.readTimeout = 40_000
        c.useCaches = false
        c.setRequestProperty("Accept", "application/vnd.github+json")
        c.setRequestProperty("X-GitHub-Api-Version", "2022-11-28")
        c.setRequestProperty("User-Agent", "CodeBox-Android")
        if (token != null) c.setRequestProperty("Authorization", "Bearer $token")
        return c
    }

    private fun body(c: HttpURLConnection): String {
        val code = c.responseCode
        val stream = if (code in 200..299) c.inputStream else c.errorStream
        val text = stream?.bufferedReader()?.use { it.readText() }.orEmpty()
        if (code !in 200..299) {
            val msg = runCatching { JSONObject(text).optString("message") }.getOrNull().orEmpty().ifBlank { text.take(160) }
            throw IOException(
                when (code) {
                    401 -> "GitHub rejected the token (401). It may be wrong or expired."
                    403 -> "GitHub 403: $msg (check token scopes / rate limit)"
                    404 -> "GitHub 404: $msg (not found, or token lacks access)"
                    else -> "GitHub $code: $msg"
                }
            )
        }
        return text
    }

    private fun get(url: String, token: String) = body(open(url, token))

    private fun send(method: String, url: String, token: String, json: JSONObject? = null): String {
        val c = open(url, token)
        c.requestMethod = method
        if (json != null || method == "POST") { // body-less POSTs (cancel, rerun) need an explicit empty body
            c.doOutput = true
            c.setRequestProperty("Content-Type", "application/json")
            c.outputStream.use { it.write((json ?: JSONObject()).toString().toByteArray(Charsets.UTF_8)) }
        }
        return body(c)
    }

    fun user(token: String): GhUser {
        val o = JSONObject(get("$API/user", token))
        return GhUser(o.getString("login"), o.getLong("id"), o.str("name"))
    }

    /** Creates an empty repository on the signed-in account (needs the `repo` scope). */
    fun createRepo(token: String, name: String, description: String, isPrivate: Boolean): RemoteRepo {
        val j = JSONObject().put("name", name).put("private", isPrivate).put("auto_init", false)
        if (description.isNotBlank()) j.put("description", description)
        val o = try {
            JSONObject(send("POST", "$API/user/repos", token, j))
        } catch (e: IOException) {
            if (e.message?.contains("422") == true) throw IOException("GitHub could not create '$name' - a repository with that name probably already exists. (${e.message})")
            throw e
        }
        return parseRepo(o)
    }

    /** Permanently deletes a repository on GitHub. Needs the `delete_repo` scope on the token. */
    fun deleteRepo(token: String, fullName: String) {
        try {
            send("DELETE", "$API/repos/$fullName", token)
        } catch (e: IOException) {
            if (e.message?.startsWith("GitHub 403") == true)
                throw IOException("GitHub refused to delete $fullName. The token needs the \"delete_repo\" scope: create a new token with it and sign in again. (${e.message})")
            throw e
        }
    }

    fun repos(token: String): List<RemoteRepo> {
        val all = mutableListOf<RemoteRepo>()
        for (page in 1..5) {
            val arr = JSONArray(get("$API/user/repos?per_page=100&sort=updated&page=$page", token))
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                all.add(parseRepo(o))
            }
            if (arr.length() < 100) break
        }
        return all
    }

    fun runs(token: String, repo: String, query: String = "per_page=30"): List<GhRun> {
        val arr = JSONObject(get("$API/repos/$repo/actions/runs?$query", token)).getJSONArray("workflow_runs")
        return (0 until arr.length()).map { i ->
            val o = arr.getJSONObject(i)
            GhRun(
                o.getLong("id"), o.str("display_title").ifBlank { o.str("name") }, o.str("status"),
                o.str("conclusion"), o.str("head_branch"), o.str("head_sha").take(7), o.str("created_at"), o.str("html_url"), o.str("name")
            )
        }
    }

    fun jobs(token: String, repo: String, runId: Long): List<GhJob> {
        val arr = JSONObject(get("$API/repos/$repo/actions/runs/$runId/jobs?per_page=30", token)).getJSONArray("jobs")
        return (0 until arr.length()).map { i ->
            val o = arr.getJSONObject(i)
            val st = o.optJSONArray("steps") ?: JSONArray()
            GhJob(
                o.getLong("id"), o.str("name"), o.str("conclusion"), o.str("status"),
                (0 until st.length()).map { k -> st.getJSONObject(k).let { GhStep(it.str("name"), it.str("status"), it.str("conclusion")) } }
            )
        }
    }

    fun releases(token: String, repo: String): List<GhRelease> {
        val arr = JSONArray(get("$API/repos/$repo/releases?per_page=20", token))
        return (0 until arr.length()).map { i ->
            val o = arr.getJSONObject(i)
            val a = o.optJSONArray("assets") ?: JSONArray()
            GhRelease(
                o.getLong("id"), o.str("tag_name"), o.str("name"), o.optBoolean("prerelease"),
                o.str("published_at").ifBlank { o.str("created_at") },
                (0 until a.length()).map { j -> a.getJSONObject(j).let { GhAsset(it.getLong("id"), it.str("name"), it.optLong("size")) } },
                o.str("html_url")
            )
        }
    }

    fun artifacts(token: String, repo: String): List<GhArtifact> {
        val arr = JSONObject(get("$API/repos/$repo/actions/artifacts?per_page=100", token)).getJSONArray("artifacts")
        return (0 until arr.length()).map { i ->
            val o = arr.getJSONObject(i)
            GhArtifact(
                o.getLong("id"), o.str("name"), o.optLong("size_in_bytes"), o.optBoolean("expired"), o.str("created_at"),
                o.optJSONObject("workflow_run")?.str("head_branch").orEmpty(),
                o.optJSONObject("workflow_run")?.optLong("id") ?: 0L
            )
        }
    }

    fun assetPath(repo: String, id: Long) = "repos/$repo/releases/assets/$id"
    fun artifactPath(repo: String, id: Long) = "repos/$repo/actions/artifacts/$id/zip"

    /**
     * Resolves a GitHub download endpoint. GitHub answers with a 302 to a pre-signed URL (no token must be sent there).
     * Returns the final URL and whether the token is still needed for it.
     */
    /** Release assets need octet-stream; the Actions artifact endpoint answers 415 to it and wants the JSON Accept. */
    private fun acceptFor(path: String, withToken: Boolean) =
        if (!withToken) "*/*" else if (path.contains("/actions/artifacts/")) "application/vnd.github+json" else "application/octet-stream"

    private fun resolveDownload(token: String, path: String): Pair<String, Boolean> {
        var url = "$API/$path"
        var withToken = true
        for (hop in 1..5) {
            val c = open(url, if (withToken) token else null)
            c.setRequestProperty("Accept", acceptFor(path, withToken))
            c.setRequestProperty("Accept-Encoding", "identity")
            c.instanceFollowRedirects = false
            val code = c.responseCode
            if (code in 300..399) {
                val loc = c.getHeaderField("Location") ?: throw IOException("Download redirect missing")
                url = URL(URL(url), loc).toString()
                withToken = url.startsWith(API)
                c.disconnect()
                continue
            }
            if (code in 200..299) { c.disconnect(); return url to withToken }
            body(c)
            throw IOException("Download failed ($code)")
        }
        throw IOException("Too many redirects")
    }

    /**
     * Downloads [path] into [dest] (a local cache file). Resumes with a Range request after a network error,
     * retries up to 4 times, reports (done, total) and stops quickly when [cancelled] turns true.
     * [total] is 0 when the size is unknown.
     */
    fun download(
        token: String, path: String, dest: java.io.File, expectedTotal: Long,
        cancelled: () -> Boolean, phase: (String) -> Unit, onProgress: (Long, Long) -> Unit
    ) {
        dest.delete()
        var resolved: Pair<String, Boolean>? = null
        var lastErr: Exception? = null
        for (attempt in 1..4) {
            if (cancelled()) throw CancelledException()
            try {
                val target = resolved ?: run { phase("Connecting…"); resolveDownload(token, path).also { resolved = it } }
                val (url, withToken) = target
                val have = if (dest.exists()) dest.length() else 0L
                val c = open(url, if (withToken) token else null)
                c.setRequestProperty("Accept", acceptFor(path, withToken))
                c.setRequestProperty("Accept-Encoding", "identity")
                c.readTimeout = 30_000
                if (have > 0) c.setRequestProperty("Range", "bytes=$have-")
                val code = c.responseCode
                if (code == 416 && have > 0 && have == expectedTotal) { c.disconnect(); onProgress(have, have); return }
                if (code !in 200..299) {
                    resolved = null // pre-signed links expire: ask GitHub for a fresh one next time
                    if (code == 416) dest.delete()
                    body(c)
                    throw IOException("Download failed ($code)")
                }
                val append = code == 206 && have > 0
                if (!append) dest.delete()
                val start = if (append) have else 0L
                val len = c.contentLengthLong
                val total = if (len > 0) start + len else expectedTotal
                phase("Downloading…")
                var done = start
                var lastReport = 0L
                java.io.FileOutputStream(dest, append).use { out ->
                    c.inputStream.use { i ->
                        val buf = ByteArray(64 * 1024)
                        while (true) {
                            if (cancelled()) { c.disconnect(); throw CancelledException() }
                            val n = i.read(buf)
                            if (n < 0) break
                            out.write(buf, 0, n)
                            done += n
                            val now = System.nanoTime()
                            if (now - lastReport > 150_000_000L) { lastReport = now; onProgress(done, total) }
                        }
                    }
                }
                if (total > 0 && done < total) throw IOException("Connection closed early ($done of $total bytes)")
                onProgress(done, if (total > 0) total else done)
                return
            } catch (e: CancelledException) {
                throw e
            } catch (e: Exception) {
                lastErr = e
                if (attempt < 4) { phase("Network problem, retrying ($attempt/3)…"); Thread.sleep(1200L * attempt) }
            }
        }
        throw IOException("Download failed: ${lastErr?.message ?: "network error"}")
    }

    // ---- repository settings ----

    fun repo(token: String, fullName: String): RemoteRepo = parseRepo(JSONObject(get("$API/repos/$fullName", token)))

    /** Renames / edits / changes visibility. Only the arguments that are not null are sent. */
    fun updateRepo(
        token: String, fullName: String, name: String? = null, description: String? = null,
        isPrivate: Boolean? = null, archived: Boolean? = null
    ): RemoteRepo {
        val j = JSONObject()
        if (name != null) j.put("name", name)
        if (description != null) j.put("description", description)
        if (isPrivate != null) j.put("private", isPrivate)
        if (archived != null) j.put("archived", archived)
        return parseRepo(JSONObject(send("PATCH", "$API/repos/$fullName", token, j)))
    }

    // ---- Actions runs ----

    fun rerun(token: String, repo: String, runId: Long, failedOnly: Boolean) {
        send("POST", "$API/repos/$repo/actions/runs/$runId/" + if (failedOnly) "rerun-failed-jobs" else "rerun", token)
    }

    fun cancelRun(token: String, repo: String, runId: Long) { send("POST", "$API/repos/$repo/actions/runs/$runId/cancel", token) }
    fun deleteRun(token: String, repo: String, runId: Long) { send("DELETE", "$API/repos/$repo/actions/runs/$runId", token) }

    fun workflows(token: String, repo: String): List<GhWorkflow> {
        val arr = JSONObject(get("$API/repos/$repo/actions/workflows?per_page=30", token)).getJSONArray("workflows")
        return (0 until arr.length()).map { arr.getJSONObject(it) }
            .filter { it.str("state") == "active" }
            .map { GhWorkflow(it.getLong("id"), it.str("name"), it.str("path")) }
    }

    /** Starts a workflow by hand. [inputs] are the `workflow_dispatch` inputs (GitHub wants every value as a string). */
    fun dispatch(token: String, repo: String, workflowId: Long, ref: String, inputs: Map<String, String> = emptyMap()) {
        val j = JSONObject().put("ref", ref)
        if (inputs.isNotEmpty()) {
            val o = JSONObject()
            for ((k, v) in inputs) o.put(k, v)
            j.put("inputs", o)
        }
        send("POST", "$API/repos/$repo/actions/workflows/$workflowId/dispatches", token, j)
    }

    /** The text of a workflow file (e.g. ".github/workflows/build.yml") as it is on [ref]. */
    fun workflowFile(token: String, repo: String, path: String, ref: String): String {
        val c = open("$API/repos/$repo/contents/$path?ref=" + java.net.URLEncoder.encode(ref, "UTF-8"), token)
        c.setRequestProperty("Accept", "application/vnd.github.raw+json")
        return body(c)
    }

    fun branches(token: String, repo: String): List<String> {
        val arr = JSONArray(get("$API/repos/$repo/branches?per_page=100", token))
        return (0 until arr.length()).map { arr.getJSONObject(it).getString("name") }
    }

    // ---- releases / artifacts ----

    fun deleteArtifact(token: String, repo: String, id: Long) { send("DELETE", "$API/repos/$repo/actions/artifacts/$id", token) }

    /** Deletes the release and (best effort) its tag. */
    fun deleteRelease(token: String, repo: String, id: Long, tag: String) {
        send("DELETE", "$API/repos/$repo/releases/$id", token)
        if (tag.isNotBlank()) try { send("DELETE", "$API/repos/$repo/git/refs/tags/$tag", token) } catch (e: IOException) { }
    }

    /** Job logs answer with a 302 to a pre-signed URL; follow it manually so the token isn't sent to the storage host. */
    fun jobLog(token: String, repo: String, jobId: Long): String {
        val c = open("$API/repos/$repo/actions/jobs/$jobId/logs", token)
        c.instanceFollowRedirects = false
        val code = c.responseCode
        if (code in 300..399) {
            val loc = c.getHeaderField("Location") ?: throw IOException("Log redirect missing")
            val c2 = open(loc, null)
            c2.setRequestProperty("Accept", "*/*")
            return body(c2)
        }
        return body(c)
    }
}
