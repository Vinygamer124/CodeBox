package dev.codebox.data

import java.io.File
import java.io.IOException
import java.io.OutputStream
import java.util.Locale
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

object FileOps {
    fun humanSize(n: Long): String = when {
        n < 1024 -> "$n B"
        n < 1024 * 1024 -> "${n / 1024} KB"
        else -> String.format(Locale.US, "%.1f MB", n / 1048576.0)
    }

    fun isProbablyText(f: File): Boolean = try {
        f.inputStream().use { s ->
            val buf = ByteArray(4096)
            val n = s.read(buf)
            (0 until maxOf(n, 0)).none { buf[it].toInt() == 0 }
        }
    } catch (e: IOException) {
        false
    }

    /** Extracts [zip] into [dest]; blocks entries that would escape [dest] (zip-slip). Returns file count. */
    fun unzip(zip: File, dest: File, strip: Boolean = false, onEntry: (String) -> Unit = {}): Int {
        dest.mkdirs()
        val base = dest.canonicalFile
        var count = 0
        ZipFile(zip).use { z ->
            // strip: if every entry sits inside ONE top-level folder (GitHub "Repo-main.zip"), drop that folder.
            var prefix = ""
            if (strip) {
                val names = z.entries().asSequence().map { it.name }.toList()
                val tops = names.map { it.substringBefore('/') }.toSet()
                if (tops.size == 1 && names.all { it.contains('/') }) prefix = tops.first() + "/"
            }
            for (e in z.entries().asSequence()) {
                val rel = if (prefix.isNotEmpty()) e.name.removePrefix(prefix) else e.name
                if (rel.isEmpty()) continue
                val out = File(base, rel).canonicalFile
                if (out != base && !out.path.startsWith(base.path + File.separator)) throw IOException("Blocked unsafe path: ${e.name}")
                if (e.isDirectory) {
                    out.mkdirs()
                } else {
                    out.parentFile?.mkdirs()
                    z.getInputStream(e).use { i -> out.outputStream().use { o -> i.copyTo(o) } }
                    count++
                    onEntry(rel)
                }
            }
        }
        return count
    }

    fun listZip(zip: File): List<String> = ZipFile(zip).use { z ->
        z.entries().asSequence().map { it.name + if (it.isDirectory) "" else "  (${humanSize(it.size)})" }.toList()
    }

    /** items = file to entry-name. [skip] (e.g. the output file itself) is never added. */
    fun zip(out: OutputStream, items: List<Pair<File, String>>, skip: File? = null) {
        ZipOutputStream(out.buffered()).use { z ->
            for ((f, name) in items) add(z, f, name, skip?.canonicalFile)
        }
    }

    private fun add(z: ZipOutputStream, f: File, name: String, skip: File?) {
        if (skip != null && f.canonicalFile == skip) return
        if (f.isDirectory) {
            val base = if (name == "." || name.isEmpty()) "" else name
            val kids = f.listFiles().orEmpty()
            if (kids.isEmpty() && base.isNotEmpty()) {
                z.putNextEntry(ZipEntry("$base/")); z.closeEntry()
            }
            for (k in kids) add(z, k, if (base.isEmpty()) k.name else "$base/${k.name}", skip)
        } else if (f.isFile) {
            z.putNextEntry(ZipEntry(name))
            f.inputStream().use { it.copyTo(z) }
            z.closeEntry()
        }
    }
}
