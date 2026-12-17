package dev.codebox.data

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.security.MessageDigest
import java.util.Locale

data class ChunkPart(val name: String, val size: Long, val sha256: String)

/** One big file that was cut into [parts]. [dir] is the repo-relative folder that holds the parts. */
data class ChunkedFile(val path: String, val size: Long, val sha256: String, val dir: String, val parts: List<ChunkPart>)

/**
 * Smart chunking for files GitHub would refuse (> 100 MB).
 *
 * Layout inside the repository:
 *   .codebox-chunks/<manifest-hash>.json      what to join (one manifest can list several big files)
 *   .codebox-chunks/<file-hash>/0001.part ... the pieces, each below 100 MB
 *   .github/workflows/codebox-merge-chunks.yml joins the pieces on GitHub and publishes the result as a release asset
 */
object Chunker {
    /** Files bigger than this are split. */
    const val LIMIT = 100_000_000L

    /** Upper bound of one piece (GitHub blocks single files above 100 MiB). */
    const val MAX_CHUNK = 90L * 1024 * 1024

    /** A release asset can be 2 GiB at most. */
    const val MAX_FILE = 2L * 1024 * 1024 * 1024 - 1

    const val DIR = ".codebox-chunks"
    const val WORKFLOW = ".github/workflows/codebox-merge-chunks.yml"
    private const val MARK = "# codebox-merge-chunks v"

    /** Balanced pieces: 250 MB -> 3 x 83.4 MB instead of 90 + 90 + 70. */
    fun chunkSize(total: Long): Long {
        val n = (total + MAX_CHUNK - 1) / MAX_CHUNK
        return (total + n - 1) / n
    }

    private fun hex(b: ByteArray): String {
        val sb = StringBuilder(b.size * 2)
        for (x in b) sb.append(String.format(Locale.US, "%02x", x.toInt() and 0xff))
        return sb.toString()
    }

    /**
     * Reads exactly [total] bytes from [src] and stores them as pieces below `.codebox-chunks/<sha256 of the file>/`.
     * The whole file is never written to disk a second time. [onBytes] gets the number of bytes handled so far.
     */
    fun split(
        src: InputStream, total: Long, path: String, root: File,
        cancelled: () -> Boolean, onBytes: (Long) -> Unit
    ): ChunkedFile {
        if (total <= 0) throw IOException("Unknown file size")
        if (total > MAX_FILE) throw IOException("${FileOps.humanSize(total)} is too big: a GitHub release file can be 2 GB at most")
        val base = File(root, DIR)
        base.mkdirs()
        val tmp = File(base, ".tmp-${System.nanoTime()}")
        tmp.mkdirs()
        try {
            val per = chunkSize(total)
            val whole = MessageDigest.getInstance("SHA-256")
            val parts = ArrayList<ChunkPart>()
            val buf = ByteArray(1 shl 20)
            var left = total
            var done = 0L
            var n = 0
            while (left > 0) {
                n++
                val name = String.format(Locale.US, "%04d.part", n)
                val want = minOf(per, left)
                val md = MessageDigest.getInstance("SHA-256")
                var wrote = 0L
                FileOutputStream(File(tmp, name)).use { out ->
                    while (wrote < want) {
                        if (cancelled()) throw CancelledException()
                        val r = src.read(buf, 0, minOf(buf.size.toLong(), want - wrote).toInt())
                        if (r < 0) throw IOException("The file ended early ($done of $total bytes)")
                        out.write(buf, 0, r)
                        md.update(buf, 0, r)
                        whole.update(buf, 0, r)
                        wrote += r
                        done += r
                        onBytes(done)
                    }
                }
                parts.add(ChunkPart(name, wrote, hex(md.digest())))
                left -= wrote
            }
            val sha = hex(whole.digest())
            val rel = "$DIR/${sha.take(16)}"
            val dest = File(root, rel)
            if (dest.exists()) dest.deleteRecursively()
            if (!tmp.renameTo(dest)) throw IOException("Could not store the chunks in $rel")
            return ChunkedFile(path, total, sha, rel, parts)
        } finally {
            if (tmp.exists()) tmp.deleteRecursively()
        }
    }

    /** A file name that is safe as a release asset name and unique inside one manifest. */
    private fun assetName(path: String, used: MutableSet<String>): String {
        var base = path.substringAfterLast('/').replace(Regex("[^A-Za-z0-9._-]"), "_").trim('.')
        if (base.isEmpty()) base = "file"
        var name = base
        var k = 2
        while (!used.add(name)) { name = "$k-$base"; k++ }
        return name
    }

    /**
     * Writes `.codebox-chunks/<id>.json` for [files] and returns the id. The id is a hash of the files
     * (path + sha256 + size), so two different uploads never share a manifest and the same upload gives the same one.
     */
    fun writeManifest(root: File, files: List<ChunkedFile>): String {
        val md = MessageDigest.getInstance("SHA-256")
        for (f in files.sortedBy { it.path }) md.update("${f.path}\n${f.sha256}\n${f.size}\n".toByteArray(Charsets.UTF_8))
        val id = hex(md.digest()).take(16)
        val used = HashSet<String>()
        val arr = JSONArray()
        for (f in files) {
            val chunks = JSONArray()
            for (p in f.parts) chunks.put(JSONObject().put("name", p.name).put("size", p.size).put("sha256", p.sha256))
            arr.put(
                JSONObject().put("path", f.path).put("asset", assetName(f.path, used)).put("size", f.size)
                    .put("sha256", f.sha256).put("dir", f.dir).put("chunks", chunks)
            )
        }
        val json = JSONObject().put("version", 1).put("id", id).put("files", arr)
        val d = File(root, DIR)
        d.mkdirs()
        File(d, "$id.json").writeText(json.toString(2) + "\n")
        return id
    }

    private fun versionOf(text: String): Int? =
        Regex("^" + Regex.escape(MARK) + "(\\d+)", RegexOption.MULTILINE).find(text)?.groupValues?.get(1)?.toIntOrNull()

    /** True when the repository has no merge workflow yet, or one that is older than the bundled one. */
    fun workflowNeedsWrite(existing: String?, bundled: String): Boolean {
        if (existing == null) return true
        val have = versionOf(existing) ?: return false // somebody else's file with this name: leave it alone
        return have < (versionOf(bundled) ?: 0)
    }
}
