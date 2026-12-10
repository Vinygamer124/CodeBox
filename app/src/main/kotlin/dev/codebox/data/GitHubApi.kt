package dev.codebox.data

import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

data class GhUser(val login: String, val id: Long, val name: String)
data class RemoteRepo(val fullName: String, val cloneUrl: String, val isPrivate: Boolean, val description: String)
data class GhRun(
    val id: Long, val title: String, val status: String, val conclusion: String,
    val branch: String, val sha: String, val created: String
)
data class GhAsset(val id: Long, val name: String, val size: Long)
data class GhRelease(val id: Long, val tag: String, val name: String, val prerelease: Boolean, val date: String, val assets: List<GhAsset>)
data class GhArtifact(val id: Long, val name: String, val size: Long, val expired: Boolean, val date: String)
data class GhJob(val id: Long, val name: String, val conclusion: String)

private fun JSONObject.str(k: String): String = if (isNull(k)) "" else optString(k)

object GitHubApi {
    private const val API = "https://api.github.com"

    private fun open(url: String, token: String?): HttpURLConnection {
        val c = URL(url).openConnection() as HttpURLConnection
        c.connectTimeout = 15_000
        c.readTimeout = 40_000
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
        if (json != null) {
            c.doOutput = true
            c.setRequestProperty("Content-Type", "application/json")
            c.outputStream.use { it.write(json.toString().toByteArray(Charsets.UTF_8)) }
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
        return RemoteRepo(o.getString("full_name"), o.getString("clone_url"), o.optBoolean("private"), o.str("description"))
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
                all.add(RemoteRepo(o.getString("full_name"), o.getString("clone_url"), o.optBoolean("private"), o.str("description")))
            }
            if (arr.length() < 100) break
        }
        return all
    }

    fun runs(token: String, repo: String): List<GhRun> {
        val arr = JSONObject(get("$API/repos/$repo/actions/runs?per_page=12", token)).getJSONArray("workflow_runs")
        return (0 until arr.length()).map { i ->
            val o = arr.getJSONObject(i)
            GhRun(
                o.getLong("id"), o.str("display_title").ifBlank { o.str("name") }, o.str("status"),
                o.str("conclusion"), o.str("head_branch"), o.str("head_sha").take(7), o.str("created_at")
            )
        }
    }

    fun jobs(token: String, repo: String, runId: Long): List<GhJob> {
        val arr = JSONObject(get("$API/repos/$repo/actions/runs/$runId/jobs?per_page=30", token)).getJSONArray("jobs")
        return (0 until arr.length()).map { i ->
            val o = arr.getJSONObject(i)
            GhJob(o.getLong("id"), o.str("name"), o.str("conclusion"))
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
                (0 until a.length()).map { j -> a.getJSONObject(j).let { GhAsset(it.getLong("id"), it.str("name"), it.optLong("size")) } }
            )
        }
    }

    fun artifacts(token: String, repo: String): List<GhArtifact> {
        val arr = JSONObject(get("$API/repos/$repo/actions/artifacts?per_page=30", token)).getJSONArray("artifacts")
        return (0 until arr.length()).map { i ->
            val o = arr.getJSONObject(i)
            GhArtifact(o.getLong("id"), o.str("name"), o.optLong("size_in_bytes"), o.optBoolean("expired"), o.str("created_at"))
        }
    }

    fun assetPath(repo: String, id: Long) = "repos/$repo/releases/assets/$id"
    fun artifactPath(repo: String, id: Long) = "repos/$repo/actions/artifacts/$id/zip"

    /** Streams a release asset / artifact zip into [out]. GitHub answers with a 302 to a pre-signed URL (no token there). */
    fun download(token: String, path: String, out: java.io.OutputStream, onBytes: (Long) -> Unit) {
        var c = open("$API/$path", token)
        c.setRequestProperty("Accept", "application/octet-stream")
        c.instanceFollowRedirects = false
        var code = c.responseCode
        if (code in 300..399) {
            val loc = c.getHeaderField("Location") ?: throw IOException("Download redirect missing")
            c = open(loc, null)
            c.setRequestProperty("Accept", "*/*")
            c.readTimeout = 60_000
            code = c.responseCode
        }
        if (code !in 200..299) { body(c); throw IOException("Download failed ($code)") }
        c.inputStream.use { i ->
            val buf = ByteArray(64 * 1024)
            var total = 0L
            var lastReport = 0L
            while (true) {
                val n = i.read(buf)
                if (n < 0) break
                out.write(buf, 0, n)
                total += n
                if (total - lastReport >= 256 * 1024) { lastReport = total; onBytes(total) }
            }
            onBytes(total)
        }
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
