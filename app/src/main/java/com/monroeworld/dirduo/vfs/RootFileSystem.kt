package com.monroeworld.dirduo.vfs

import java.io.FilterInputStream
import java.io.FilterOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.TimeUnit

/** The whole system, through su, on devices whose owner has rooted them. [su] is replaceable so tests can use plain sh. */
class RootFileSystem(private val su: List<String> = listOf("su", "-c")) : FileSystem {
    override val id = "root"
    override val label = "Root"
    override val writable = true

    /** Single quotes make everything literal to the shell, except a single quote itself. */
    private fun q(s: String) = "'" + s.replace("'", "'\\''") + "'"
    private fun start(cmd: String): Process = try { ProcessBuilder(su + cmd).start() } catch (e: IOException) { throw IOException("This device isn't rooted, or root was refused") }

    private fun run(cmd: String): String {
        val p = start(cmd)
        p.outputStream.close()
        var err = ""
        val t = kotlin.concurrent.thread { err = runCatching { p.errorStream.readBytes().decodeToString() }.getOrDefault("") }
        val out = p.inputStream.readBytes().decodeToString()
        if (!p.waitFor(30, TimeUnit.SECONDS)) { p.destroy(); throw IOException("Root didn't answer") }
        t.join(1000)
        if (p.exitValue() != 0) throw IOException(err.trim().lines().firstOrNull()?.ifEmpty { null } ?: "Root refused that")
        return out
    }

    private fun parse(path: String, l: String): Node? {
        val f = l.split('|', limit = 4)
        if (f.size < 3) return null
        val dir = f[0] == "directory"
        return Node(path, dir, if (dir) 0 else f[1].toLongOrNull() ?: 0, (f[2].toLongOrNull() ?: 0) * 1000)
    }

    override fun list(path: String): List<Node> =
        // -L follows links, so a link to a folder opens like one; broken links fall back to the link itself.
        run("cd ${q(path)} && for f in * .*; do [ \"\$f\" = . ] || [ \"\$f\" = .. ] || { [ -e \"\$f\" ] || [ -L \"\$f\" ]; } || continue; [ \"\$f\" = . ] || [ \"\$f\" = .. ] || stat -L -c '%F|%s|%Y|%n' \"./\$f\" 2>/dev/null || stat -c '%F|%s|%Y|%n' \"./\$f\"; done")
            .lines().mapNotNull { l -> val n = l.split('|', limit = 4).getOrNull(3)?.removePrefix("./") ?: return@mapNotNull null; if (isSafeName(n)) parse(joinPath(path, n), l) else null }

    override fun stat(path: String): Node? = run("if [ -e ${q(path)} ] || [ -L ${q(path)} ]; then stat -L -c '%F|%s|%Y' ${q(path)} 2>/dev/null || stat -c '%F|%s|%Y' ${q(path)}; fi").trim().ifEmpty { null }?.let { parse(path, it) }
    override fun isLink(path: String) = run("[ -L ${q(path)} ] && echo y || echo n").trim() == "y"

    override fun read(path: String, offset: Long): InputStream {
        val p = start(if (offset > 0) "tail -c +${offset + 1} ${q(path)}" else "cat ${q(path)}")
        p.outputStream.close()
        return object : FilterInputStream(p.inputStream) {
            override fun read() = super.read().also { if (it < 0) check() }
            override fun read(b: ByteArray, o: Int, l: Int) = super.read(b, o, l).also { if (it < 0) check() }
            private fun check() { if (p.waitFor() != 0) throw IOException("Root couldn't read that file") }
            override fun close() { super.close(); p.destroy() }
        }
    }

    override fun write(path: String): OutputStream {
        val p = start("cat > ${q(path)}")
        return object : FilterOutputStream(p.outputStream) {
            private var shut = false
            override fun write(b: ByteArray, off: Int, len: Int) = out.write(b, off, len)
            override fun close() { if (shut) return; shut = true; super.close(); if (p.waitFor() != 0) throw IOException("Root couldn't write there. System folders are often read-only.") }
        }
    }

    override fun mkdir(path: String) { run("mkdir ${q(path)}") }
    override fun delete(path: String) { run("if [ -d ${q(path)} ] && [ ! -L ${q(path)} ]; then rmdir ${q(path)}; else rm ${q(path)}; fi") }
    override fun rename(from: String, to: String) { run("if [ -e ${q(to)} ]; then echo 'That name is taken' >&2; exit 1; fi; mv ${q(from)} ${q(to)}") }
    override fun setModified(path: String, time: Long) { if (time > 0) run("touch -c -d @${time / 1000} ${q(path)}") }

    companion object { fun available() = (System.getenv("PATH").orEmpty().split(':') + listOf("/system/bin", "/system/xbin", "/sbin", "/su/bin", "/debug_ramdisk")).any { java.io.File(it, "su").exists() } }
}
