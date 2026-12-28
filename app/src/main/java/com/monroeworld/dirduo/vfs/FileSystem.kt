package com.monroeworld.dirduo.vfs

import java.io.Closeable
import java.io.InputStream
import java.io.OutputStream

/** One row in a pane. [path] is absolute within its [FileSystem] and always uses '/'. */
data class Node(
    val path: String,
    val isDir: Boolean,
    val size: Long = 0,
    val modified: Long = 0,
) {
    val name: String get() = path.trimEnd('/').substringAfterLast('/')
    val ext: String get() = if (isDir) "" else name.substringAfterLast('.', "").lowercase()
    val hidden: Boolean get() = name.startsWith(".")
}

/**
 * Everything DirDuo can browse - storage, archives, servers, paired devices - sits behind this.
 * Calls block and throw IOException; callers run them on Dispatchers.IO.
 */
interface FileSystem : Closeable {
    val id: String
    val label: String
    val writable: Boolean
    fun list(path: String): List<Node>
    fun stat(path: String): Node?
    fun read(path: String, offset: Long = 0): InputStream
    fun write(path: String): OutputStream
    fun mkdir(path: String)
    /** Deletes one file or one empty folder. Recursion belongs to the job engine, so it can report progress. */
    fun delete(path: String)
    fun rename(from: String, to: String)
    fun setModified(path: String, time: Long) {}
    /** A folder that is really a link: deleting it must never empty what it points at. */
    fun isLink(path: String): Boolean = false
    override fun close() {}
}

fun joinPath(dir: String, name: String): String = if (dir.endsWith("/")) dir + name else "$dir/$name"

fun parentPath(path: String): String = path.trimEnd('/').substringBeforeLast('/', "").ifEmpty { "/" }

/** Names that came from another machine must stay inside the folder they were sent to. */
fun isSafeName(name: String): Boolean =
    name.isNotEmpty() && name != "." && name != ".." && name.none { it == '/' || it == '\\' || it == '\u0000' }

/** Folders first, then names with digit runs compared as numbers: audio2 before audio10. */
val naturalOrder: Comparator<Node> =
    compareByDescending<Node> { it.isDir }.then { a, b -> naturalCompare(a.name, b.name) }

fun naturalCompare(a: String, b: String): Int {
    var i = 0
    var j = 0
    while (i < a.length && j < b.length) {
        if (a[i] in '0'..'9' && b[j] in '0'..'9') {
            val si = i
            val sj = j
            while (i < a.length && a[i] in '0'..'9') i++
            while (j < b.length && b[j] in '0'..'9') j++
            val na = a.substring(si, i).trimStart('0')
            val nb = b.substring(sj, j).trimStart('0')
            val c = if (na.length != nb.length) na.length - nb.length else na.compareTo(nb)
            if (c != 0) return c
        } else {
            val c = a[i].lowercaseChar().compareTo(b[j].lowercaseChar())
            if (c != 0) return c
            i++
            j++
        }
    }
    val rest = (a.length - i) - (b.length - j)
    return if (rest != 0) rest else a.compareTo(b)
}
