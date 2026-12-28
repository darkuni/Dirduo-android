package com.monroeworld.dirduo.jobs

import com.monroeworld.dirduo.vfs.FileSystem
import com.monroeworld.dirduo.vfs.Node
import com.monroeworld.dirduo.vfs.isSafeName
import com.monroeworld.dirduo.vfs.joinPath
import java.io.IOException
import java.util.concurrent.CancellationException

enum class Clash { REPLACE, REPLACE_IF_NEWER, SKIP, KEEP_BOTH }
data class ClashAnswer(val choice: Clash, val forAll: Boolean)
data class Failure(val path: String, val reason: String)

data class Progress(
    val current: String = "",
    val filesDone: Int = 0,
    val filesTotal: Int = 0,
    val bytesDone: Long = 0,
    val bytesTotal: Long = 0,
)

/** How a running job talks to whoever is watching it. */
interface JobHost {
    /** Blocks while paused; throws CancellationException once cancelled. */
    fun checkpoint()
    fun progress(p: Progress)
    fun clash(incoming: Node, existing: Node): ClashAnswer
}

/** Copies, moves and deletes between any two file systems. One bad file is recorded, and the rest carry on. */
class Transfer(private val host: JobHost) {
    val failures = mutableListOf<Failure>()
    private var p = Progress()
    private var standing: Clash? = null

    private fun update(change: Progress.() -> Progress) { p = p.change(); host.progress(p) }

    private inline fun <T> guard(path: String, block: () -> T): T? =
        try { block() } catch (e: CancellationException) { throw e } catch (e: Exception) {
            failures += Failure(path, e.message ?: e.javaClass.simpleName)
            null
        }

    private fun measure(fs: FileSystem, n: Node) {
        host.checkpoint()
        if (!n.isDir) { p = p.copy(filesTotal = p.filesTotal + 1, bytesTotal = p.bytesTotal + n.size); return }
        // Unreadable folders are reported once, by the pass that does the work.
        val kids = try { fs.list(n.path) } catch (e: IOException) { return }
        kids.forEach { measure(fs, it) }
        host.progress(p)
    }

    fun copy(from: FileSystem, items: List<Node>, to: FileSystem, destDir: String, move: Boolean) {
        items.forEach { measure(from, it) }
        items.forEach { n ->
            guard(n.path) {
                val target = joinPath(destDir, n.name)
                val same = from.id == to.id
                if (same && n.isDir && (destDir == n.path || destDir.startsWith(n.path.trimEnd('/') + "/")))
                    throw IOException("Can't put a folder inside itself")
                if (same && move && target == n.path) return@guard
                if (same && move && to.stat(target) == null) {
                    // Same storage: a rename is instant. If it can't be done, fall through to copy and delete.
                    try {
                        from.rename(n.path, target)
                        return@guard
                    } catch (e: IOException) { }
                }
                put(from, n, to, destDir, move)
            }
        }
    }

    /** True when everything under [n] arrived, which is the only time a move may delete the original. */
    private fun put(from: FileSystem, n: Node, to: FileSystem, destDir: String, move: Boolean): Boolean {
        host.checkpoint()
        if (!isSafeName(n.name)) throw IOException("Unusable name")
        var target = joinPath(destDir, n.name)
        val there = to.stat(target)
        val sameFile = from.id == to.id && target == n.path
        if (n.isDir) {
            if (there != null && !there.isDir) throw IOException("A file with this name is in the way")
            if (sameFile) target = freeName(to, destDir, n)
            if (there == null || sameFile) to.mkdir(target)
            var all = true
            from.list(n.path).forEach { kid -> all = (guard(kid.path) { put(from, kid, to, target, move) } == true) && all }
            guard(target) { to.setModified(target, n.modified) }
            if (move && all) from.delete(n.path)
            return all
        }
        var backup: String? = null
        if (there != null) {
            if (there.isDir) throw IOException("A folder with this name is in the way")
            val choice = if (sameFile) Clash.KEEP_BOTH else standing ?: host.clash(n, there).let { a ->
                if (a.forAll) standing = a.choice
                a.choice
            }
            when (choice) {
                Clash.SKIP -> return skipped(n)
                Clash.REPLACE_IF_NEWER -> if (n.modified <= there.modified) return skipped(n)
                Clash.KEEP_BOTH -> target = freeName(to, destDir, n)
                Clash.REPLACE -> {}
            }
            if (choice != Clash.KEEP_BOTH) backup = freeName(to, destDir, Node(joinPath(destDir, ".${n.name}.ddold"), false))
        }
        update { copy(current = n.name) }
        val before = p.bytesDone
        // The old file is set aside, not overwritten, so a copy that dies halfway can put it back.
        if (backup != null) to.rename(target, backup)
        try {
            var copied = 0L
            from.read(n.path).use { i ->
                val o = to.write(target)
                var finished = false
                try {
                    val buf = ByteArray(256 * 1024)
                    while (true) {
                        host.checkpoint()
                        val c = i.read(buf)
                        if (c < 0) break
                        o.write(buf, 0, c)
                        copied += c
                        update { copy(bytesDone = bytesDone + c) }
                    }
                    finished = true
                } finally {
                    if (finished) o.close() else runCatching { o.close() }
                }
            }
            val landed = to.stat(target)?.size ?: throw IOException("The copy didn't arrive")
            if (landed != copied) throw IOException("The copy is incomplete")
        } catch (e: Throwable) {
            runCatching { to.delete(target) }
            if (backup != null) runCatching { to.rename(backup, target) }
            p = p.copy(bytesDone = before)
            throw e
        }
        if (backup != null) guard(backup) { to.delete(backup) }
        guard(target) { to.setModified(target, n.modified) }
        if (move) from.delete(n.path)
        update { copy(filesDone = filesDone + 1) }
        return true
    }

    /** Packs [items] into one zip at [target]. An unfinished zip is never left behind. */
    fun zip(from: FileSystem, items: List<Node>, to: FileSystem, target: String) {
        items.forEach { measure(from, it) }
        try {
            val z = java.util.zip.ZipOutputStream(java.io.BufferedOutputStream(to.write(target), 256 * 1024))
            var finished = false
            try {
                items.forEach { pack(from, it, it.name, z) }
                finished = true
            } finally { if (finished) z.close() else runCatching { z.close() } }
        } catch (e: Throwable) { runCatching { to.delete(target) }; throw e }
    }

    private fun pack(from: FileSystem, n: Node, name: String, z: java.util.zip.ZipOutputStream) {
        host.checkpoint()
        val e = java.util.zip.ZipEntry(if (n.isDir) "$name/" else name).apply { if (n.modified > 0) time = n.modified }
        if (n.isDir) {
            z.putNextEntry(e); z.closeEntry()
            if (!from.isLink(n.path)) from.list(n.path).forEach { pack(from, it, "$name/${it.name}", z) }
            return
        }
        update { copy(current = n.name) }
        from.read(n.path).use { i ->
            z.putNextEntry(e)
            val buf = ByteArray(256 * 1024)
            while (true) { host.checkpoint(); val c = i.read(buf); if (c < 0) break; z.write(buf, 0, c); update { copy(bytesDone = bytesDone + c) } }
            z.closeEntry()
        }
        update { copy(filesDone = filesDone + 1) }
    }

    private fun skipped(n: Node): Boolean {
        update { copy(filesDone = filesDone + 1, bytesDone = bytesDone + n.size) }
        return false
    }

    fun delete(fs: FileSystem, items: List<Node>) {
        items.forEach { measure(fs, it) }
        items.forEach { guard(it.path) { erase(fs, it) } }
    }

    private fun erase(fs: FileSystem, n: Node): Boolean {
        host.checkpoint()
        if (n.isDir && !fs.isLink(n.path)) {
            var all = true
            fs.list(n.path).forEach { kid -> all = (guard(kid.path) { erase(fs, kid) } == true) && all }
            if (!all) return false
        }
        update { copy(current = n.name) }
        fs.delete(n.path)
        if (!n.isDir) update { copy(filesDone = filesDone + 1, bytesDone = bytesDone + n.size) }
        return true
    }
}

/** "photo.jpg" -> "photo (2).jpg", first one that's free. */
fun freeName(fs: FileSystem, dir: String, n: Node): String {
    val dot = if (n.isDir) -1 else n.name.lastIndexOf('.').takeIf { it > 0 } ?: -1
    val stem = if (dot < 0) n.name else n.name.substring(0, dot)
    val ext = if (dot < 0) "" else n.name.substring(dot)
    var i = 2
    var candidate = joinPath(dir, n.name)
    while (fs.stat(candidate) != null) candidate = joinPath(dir, "$stem (${i++})$ext")
    return candidate
}
