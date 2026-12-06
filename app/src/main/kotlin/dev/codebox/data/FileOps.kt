package dev.codebox.data

import java.io.File
import java.io.IOException
import java.io.OutputStream
import java.nio.file.Files
import java.nio.file.LinkOption
import java.util.Locale
import java.util.concurrent.TimeUnit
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

    // ------------------------------------------------------------------
    // Safe tree operations (used by the Files tab, the Home screen and the shell)
    // ------------------------------------------------------------------

    private fun present(f: File): Boolean = Files.exists(f.toPath(), LinkOption.NOFOLLOW_LINKS)

    /** True when [child] is [parent] itself or lives somewhere below it. */
    fun isInside(child: File, parent: File): Boolean {
        val c = child.canonicalFile
        val p = parent.canonicalFile
        return c == p || c.path.startsWith(p.path + File.separator)
    }

    /** "name", then "name (1)", "name (2)" ... (extension is kept: "a (1).txt"). */
    fun uniqueTarget(dir: File, name: String): File {
        var t = File(dir, name)
        if (!present(t)) return t
        val dot = name.lastIndexOf('.')
        val stem = if (dot > 0) name.substring(0, dot) else name
        val ext = if (dot > 0) name.substring(dot) else ""
        var n = 1
        while (true) {
            t = File(dir, "$stem ($n)$ext")
            if (!present(t)) return t
            n++
        }
    }

    private fun copyRec(src: File, dst: File) {
        val sp = src.toPath()
        if (Files.isSymbolicLink(sp)) {
            // Shared storage (FUSE/FAT) has no symlinks - skipping them is the only safe option there.
            try { Files.createSymbolicLink(dst.toPath(), Files.readSymbolicLink(sp)) } catch (e: Exception) { }
            return
        }
        if (src.isDirectory) {
            if (!dst.mkdirs() && !dst.isDirectory) throw IOException("Cannot create ${dst.path}")
            src.listFiles()?.forEach { copyRec(it, File(dst, it.name)) }
        } else {
            src.inputStream().use { i -> dst.outputStream().use { o -> i.copyTo(o) } }
            dst.setLastModified(src.lastModified())
        }
    }

    /** Copies [src] (file or folder) into [dstDir]; never overwrites - picks a free name instead. */
    fun copyInto(src: File, dstDir: File, newName: String = src.name): File {
        if (!present(src)) throw IOException("${src.name} no longer exists")
        if (isInside(dstDir, src)) throw IOException("Cannot copy '${src.name}' into itself")
        dstDir.mkdirs()
        val target = uniqueTarget(dstDir, newName)
        copyRec(src, target)
        return target
    }

    /** Moves [src] into [dstDir] (rename when possible, copy + delete across file systems). */
    fun moveInto(src: File, dstDir: File, newName: String = src.name, busybox: File? = null): File {
        if (!present(src)) throw IOException("${src.name} no longer exists")
        if (isInside(dstDir, src)) throw IOException("Cannot move '${src.name}' into itself")
        dstDir.mkdirs()
        val target = uniqueTarget(dstDir, newName)
        try {
            Files.move(src.toPath(), target.toPath())
            return target
        } catch (e: Exception) {
            // fall through to copy + delete
        }
        try {
            copyRec(src, target)
        } catch (e: Exception) {
            deleteTree(target, busybox)
            throw e
        }
        val failed = deleteTree(src, busybox)
        if (failed.isNotEmpty()) throw IOException("Copied, but could not remove the original: ${failed.first()}")
        return target
    }

    private fun nuke(f: File, failed: MutableList<String>) {
        val p = f.toPath()
        if (!Files.isSymbolicLink(p) && f.isDirectory) {
            // A folder that lost its rwx bits (chmod, read-only pack files, ...) cannot be listed or emptied.
            f.setReadable(true, false); f.setWritable(true, false); f.setExecutable(true, false)
            val kids = f.listFiles()
            if (kids != null) for (k in kids) nuke(k, failed)
        }
        var err: String? = null
        try { Files.deleteIfExists(p) } catch (e: Exception) { err = e.message ?: e.javaClass.simpleName }
        if (err != null && present(f)) {
            f.parentFile?.let { it.setWritable(true, false); it.setExecutable(true, false) }
            f.setWritable(true, false)
            try { Files.deleteIfExists(p); err = null } catch (e: Exception) { err = e.message ?: e.javaClass.simpleName }
        }
        if (err != null && present(f) && failed.size < 20) failed.add("${f.path}: $err")
    }

    /**
     * Deletes a file or a whole folder tree. Unlike File.deleteRecursively() this
     *  - never follows symlinks (a link inside a repo can no longer wipe the link's target),
     *  - repairs permissions that block deletion,
     *  - falls back to BusyBox `rm -rf`,
     *  - reports what could not be removed instead of failing silently.
     * Returns an empty list when [target] is gone afterwards.
     */
    fun deleteTree(target: File, busybox: File? = null): List<String> {
        val failed = mutableListOf<String>()
        if (!present(target)) return failed
        nuke(target, failed)
        if (present(target) && busybox != null) {
            try {
                val pr = ProcessBuilder(busybox.path, "rm", "-rf", target.path).redirectErrorStream(true).start()
                pr.inputStream.readBytes()
                pr.waitFor(30, TimeUnit.SECONDS)
            } catch (e: Exception) { }
        }
        if (!present(target)) return emptyList()
        if (failed.isEmpty()) failed.add("${target.path}: still exists")
        return failed
    }
}
