package com.monroeworld.dirduo.vfs

import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream

class LocalFileSystem(override val id: String = "local", override val label: String = "Device") : FileSystem {
    override val writable = true

    private fun node(f: File): Node {
        val dir = f.isDirectory
        return Node(f.path, dir, if (dir) 0 else f.length(), f.lastModified())
    }

    override fun list(path: String): List<Node> =
        (File(path).listFiles() ?: throw IOException("Can't open $path")).map(::node)

    override fun stat(path: String): Node? = File(path).takeIf { it.exists() }?.let(::node)

    override fun read(path: String, offset: Long): InputStream {
        val s = FileInputStream(path)
        try {
            if (offset > 0) s.channel.position(offset)
        } catch (e: IOException) {
            s.close()
            throw e
        }
        return s
    }

    override fun write(path: String): OutputStream = FileOutputStream(path)

    override fun mkdir(path: String) {
        val f = File(path)
        if (!f.mkdir() && !f.isDirectory) throw IOException("Can't create $path")
    }

    override fun delete(path: String) {
        if (!File(path).delete()) throw IOException("Can't delete $path")
    }

    override fun rename(from: String, to: String) {
        val target = File(to)
        // Shared storage ignores case, so a case-only rename finds "itself" at the target.
        if (target.exists() && !from.equals(to, ignoreCase = true)) throw IOException("$to already exists")
        if (!File(from).renameTo(target)) throw IOException("Can't rename $from")
    }

    override fun isLink(path: String) = java.nio.file.Files.isSymbolicLink(File(path).toPath())

    override fun setModified(path: String, time: Long) {
        if (time > 0) File(path).setLastModified(time)
    }
}
