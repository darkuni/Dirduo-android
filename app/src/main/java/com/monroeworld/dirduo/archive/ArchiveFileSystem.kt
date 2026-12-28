package com.monroeworld.dirduo.archive

import com.github.junrar.Archive
import com.monroeworld.dirduo.vfs.FileSystem
import com.monroeworld.dirduo.vfs.Node
import com.monroeworld.dirduo.vfs.isSafeName
import com.monroeworld.dirduo.vfs.joinPath
import com.monroeworld.dirduo.vfs.parentPath
import org.apache.commons.compress.archivers.sevenz.SevenZFile
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.apache.commons.compress.archivers.zip.ZipFile
import org.apache.commons.compress.compressors.CompressorException
import org.apache.commons.compress.compressors.CompressorStreamFactory
import java.io.BufferedInputStream
import java.io.File
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream

private class Entry(val name: String, val isDir: Boolean, val size: Long, val time: Long)

private interface Reader {
    fun entries(): List<Entry>
    fun open(name: String): InputStream
}

/** An archive as a read-only folder. Entry names come from strangers, so anything trying to climb out is left out. */
class ArchiveFileSystem(private val file: File) : FileSystem {
    override val id = "archive:${file.path}:${file.lastModified()}:${file.length()}"
    override val label: String = file.name
    override val writable = false
    private val raw = HashMap<String, String>()
    private val tree = HashMap<String, MutableList<Node>>().apply { put("/", mutableListOf()) }
    private val nodes = HashMap<String, Node>().apply { put("/", Node("/", true)) }
    private val reader: Reader = when (kindOf(file.name)) {
        "zip" -> ZipReader(file)
        "7z" -> SevenZReader(file)
        "rar" -> RarReader(file)
        else -> TarReader(file)
    }

    init {
        for (e in reader.entries()) {
            val parts = e.name.replace('\\', '/').split('/').filter { it.isNotEmpty() && it != "." }
            if (parts.isEmpty() || !parts.all(::isSafeName)) continue
            val path = "/" + parts.joinToString("/")
            if (path in nodes) continue
            addDirs(parentPath(path))
            add(Node(path, e.isDir, if (e.isDir) 0 else maxOf(e.size, 0), e.time))
            raw[path] = e.name
        }
    }

    private fun addDirs(path: String) {
        if (path in nodes) return
        addDirs(parentPath(path))
        add(Node(path, true))
    }

    private fun add(n: Node) {
        nodes[n.path] = n
        tree.getOrPut(parentPath(n.path)) { mutableListOf() } += n
    }

    override fun list(path: String) = nodes[path]?.takeIf { it.isDir }?.let { tree[path].orEmpty() } ?: throw IOException("Not a folder")
    override fun stat(path: String) = nodes[path]
    override fun read(path: String, offset: Long): InputStream {
        val s = reader.open(raw[path] ?: throw IOException("Not in this archive"))
        var left = offset
        while (left > 0) { val n = s.skip(left); if (n <= 0) { if (s.read() < 0) break; left-- } else left -= n }
        return s
    }
    private fun no(): Nothing = throw IOException("Archives are read-only. Copy the files out to change them.")
    override fun write(path: String): OutputStream = no()
    override fun mkdir(path: String): Unit = no()
    override fun delete(path: String): Unit = no()
    override fun rename(from: String, to: String): Unit = no()

    companion object {
        fun kindOf(name: String): String? {
            val n = name.lowercase()
            return when {
                n.endsWith(".zip") || n.endsWith(".jar") || n.endsWith(".cbz") || n.endsWith(".apk") || n.endsWith(".epub") -> "zip"
                n.endsWith(".7z") -> "7z"
                n.endsWith(".rar") || n.endsWith(".cbr") -> "rar"
                n.endsWith(".tar") || n.endsWith(".tgz") || n.endsWith(".txz") || n.endsWith(".tbz2") ||
                    listOf("gz", "xz", "bz2").any { n.endsWith(".tar.$it") } -> "tar"
                else -> null
            }
        }
    }
}

private fun InputStream.alsoClose(c: AutoCloseable) = object : FilterInputStream(this) {
    override fun close() { try { super.close() } finally { c.close() } }
}

/** Each read opens its own handle, so two panes can copy out of one archive at the same time. */
private class ZipReader(val f: File) : Reader {
    private fun zip() = ZipFile.builder().setFile(f).get()
    override fun entries() = zip().use { z -> z.entries.asSequence().map { Entry(it.name, it.isDirectory, it.size, it.time) }.toList() }
    override fun open(name: String): InputStream {
        val z = zip()
        try {
            val e = z.getEntry(name) ?: throw IOException("Not in this archive")
            if (!z.canReadEntryData(e)) throw IOException(if (e.generalPurposeBit.usesEncryption()) "This archive has a password" else "Unknown compression")
            return z.getInputStream(e).alsoClose(z)
        } catch (e: Throwable) { z.close(); throw e }
    }
}

private class SevenZReader(val f: File) : Reader {
    private fun seven() = SevenZFile.builder().setFile(f).setMaxMemoryLimitKb(256 * 1024).get()
    override fun entries() = seven().use { z -> z.entries.map { Entry(it.name ?: "", it.isDirectory, it.size, if (it.hasLastModifiedDate) it.lastModifiedDate.time else 0) } }
    override fun open(name: String): InputStream {
        val z = seven()
        try {
            val e = z.entries.firstOrNull { it.name == name } ?: throw IOException("Not in this archive")
            return z.getInputStream(e).alsoClose(z)
        } catch (e: Throwable) { z.close(); throw e }
    }
}

private class RarReader(val f: File) : Reader {
    private fun <T> rar(block: (Archive) -> T): T {
        val a = try { Archive(f) } catch (e: com.github.junrar.exception.UnsupportedRarV5Exception) { throw IOException("RAR5 archives aren't supported yet") }
        catch (e: com.github.junrar.exception.RarException) { throw IOException("Can't read this RAR: ${e.message ?: e.javaClass.simpleName}") }
        return try { block(a) } catch (e: Throwable) { a.close(); throw e }
    }
    override fun entries() = rar { a -> a.fileHeaders.map { Entry(it.fileName, it.isDirectory, it.fullUnpackSize, it.mTime?.time ?: 0) }.also { a.close() } }
    override fun open(name: String): InputStream = rar { a ->
        val h = a.fileHeaders.firstOrNull { it.fileName == name } ?: throw IOException("Not in this archive")
        if (h.isEncrypted) throw IOException("This archive has a password")
        a.getInputStream(h).alsoClose(a)
    }
}

private class TarReader(val f: File) : Reader {
    private fun tar(): TarArchiveInputStream {
        val b = BufferedInputStream(f.inputStream())
        return try {
            TarArchiveInputStream(try { CompressorStreamFactory(true).createCompressorInputStream(b) } catch (e: CompressorException) { b })
        } catch (e: Throwable) { b.close(); throw e }
    }
    override fun entries() = tar().use { t ->
        generateSequence { t.nextEntry }.filter { it.isDirectory || it.isFile }.map { Entry(it.name, it.isDirectory, it.size, it.lastModifiedDate?.time ?: 0) }.toList()
    }
    override fun open(name: String): InputStream {
        val t = tar()
        try {
            while (true) if ((t.nextEntry ?: throw IOException("Not in this archive")).name == name) return t
        } catch (e: Throwable) { t.close(); throw e }
    }
}
