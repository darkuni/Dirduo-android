package com.monroeworld.dirduo.vfs

import java.io.File
import java.io.IOException

/** Turns a path sent by another machine into a file, and refuses anything outside the shared roots, links included. */
class Jail(private val roots: () -> Map<String, File>) {
    /** Null means the list of roots itself. */
    fun resolve(path: String): File? {
        val parts = path.split('/').filter { it.isNotEmpty() }
        if (parts.isEmpty()) return null
        if (!parts.all(::isSafeName)) throw IOException("Bad path")
        val root = roots()[parts[0]]?.canonicalFile ?: throw IOException("No such storage")
        val f = parts.drop(1).fold(root) { d, n -> File(d, n) }
        val real = f.canonicalPath
        if (real != root.path && !real.startsWith(root.path.trimEnd(File.separatorChar) + File.separator)) throw IOException("Outside shared storage")
        return f
    }

    /** Something inside a root, never a root itself. */
    fun item(path: String): File =
        resolve(path)?.takeIf { path.trim('/').contains('/') } ?: throw IOException("Can't change this folder")
}
