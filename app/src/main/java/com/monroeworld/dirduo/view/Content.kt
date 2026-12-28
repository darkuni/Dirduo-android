package com.monroeworld.dirduo.view

import android.content.Context
import com.monroeworld.dirduo.jobs.freeName
import com.monroeworld.dirduo.vfs.FileSystem
import com.monroeworld.dirduo.vfs.LocalFileSystem
import com.monroeworld.dirduo.vfs.Node
import com.monroeworld.dirduo.vfs.joinPath
import com.monroeworld.dirduo.vfs.parentPath
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction

/** Something that needs a real file (a PDF, a database, another app) gets one: the original, or a copy in the cache. */
fun localCopy(context: Context, fs: FileSystem, n: Node): File {
    if (fs is LocalFileSystem) return File(n.path)
    val dir = File(context.cacheDir, "open").apply { mkdirs() }
    val week = System.currentTimeMillis() - 7 * 86_400_000L
    dir.listFiles()?.filter { it.lastModified() < week }?.forEach { it.deleteRecursively() }
    val key = "%08x".format((fs.id + n.path + n.modified + n.size).hashCode())
    val f = File(File(dir, key).apply { mkdirs() }, n.name)
    if (!f.exists() || f.length() != n.size) {
        val part = File(f.path + ".part")
        fs.read(n.path).use { i -> part.outputStream().use { i.copyTo(it, 256 * 1024) } }
        if (!part.renameTo(f)) throw IOException("No room to open this file")
    }
    return f
}

fun InputStream.readUpTo(max: Int): ByteArray {
    val out = java.io.ByteArrayOutputStream()
    val b = ByteArray(64 * 1024)
    while (out.size() < max) { val n = read(b, 0, minOf(b.size, max - out.size())); if (n < 0) break; out.write(b, 0, n) }
    return out.toByteArray()
}

/** Null when the bytes aren't clean UTF-8 text, so nobody saves a mangled binary. */
fun decodeText(b: ByteArray): String? = try {
    if (b.any { it == 0.toByte() }) null
    else Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT).onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(b)).toString()
} catch (e: CharacterCodingException) { null }

/** The new text is fully written beside the old file before the old one goes away. */
fun saveText(fs: FileSystem, n: Node, text: String) {
    val dir = parentPath(n.path)
    val fresh = freeName(fs, dir, Node(joinPath(dir, "${n.name}.new"), false))
    val old = freeName(fs, dir, Node(joinPath(dir, "${n.name}.old"), false))
    val bytes = text.toByteArray()
    try {
        fs.write(fresh).use { it.write(bytes) }
        if (fs.stat(fresh)?.size != bytes.size.toLong()) throw IOException("The save didn't finish")
    } catch (e: IOException) { runCatching { fs.delete(fresh) }; throw e }
    fs.rename(n.path, old)
    try { fs.rename(fresh, n.path) } catch (e: IOException) { fs.rename(old, n.path); runCatching { fs.delete(fresh) }; throw e }
    fs.delete(old)
}

fun hexLine(offset: Long, b: ByteArray, from: Int, len: Int): String {
    val hex = StringBuilder()
    val txt = StringBuilder()
    for (i in 0 until 8) {
        if (i < len) {
            val v = b[from + i].toInt() and 0xff
            hex.append("%02X ".format(v)); txt.append(if (v in 32..126) v.toChar() else '.')
        } else hex.append("   ")
        if (i == 3) hex.append(' ')
    }
    return "%08X  %s %s".format(offset, hex, txt)
}

/** "*.jpg", "IMG_20*" or a plain part of the name. */
fun nameMatcher(q: String): (String) -> Boolean {
    if ('*' !in q && '?' !in q) return { it.contains(q, true) }
    val r = Regex(q.map { when (it) { '*' -> ".*"; '?' -> "."; else -> Regex.escape(it.toString()) } }.joinToString(""), RegexOption.IGNORE_CASE)
    return { r.matches(it) }
}

data class Sized(val node: Node, val bytes: Long, val files: Int)

/** Sizes of everything directly inside [dir], biggest first. */
fun measureFolder(fs: FileSystem, dir: String, cancelled: () -> Boolean): List<Sized> {
    fun walk(n: Node): Pair<Long, Int> {
        if (cancelled()) return 0L to 0
        if (!n.isDir) return n.size to 1
        if (fs.isLink(n.path)) return 0L to 0
        var b = 0L; var c = 0
        runCatching { fs.list(n.path) }.getOrDefault(emptyList()).forEach { val (x, y) = walk(it); b += x; c += y }
        return b to c
    }
    return fs.list(dir).map { val (b, c) = walk(it); Sized(it, b, c) }.sortedByDescending { it.bytes }
}

fun searchTree(fs: FileSystem, dir: String, match: (String) -> Boolean, cancelled: () -> Boolean, found: (Node) -> Unit) {
    if (cancelled()) return
    runCatching { fs.list(dir) }.getOrDefault(emptyList()).forEach {
        if (cancelled()) return
        if (match(it.name)) found(it)
        if (it.isDir && !fs.isLink(it.path)) searchTree(fs, it.path, match, cancelled, found)
    }
}
