package com.monroeworld.dirduo.net

import com.monroeworld.dirduo.vfs.FileSystem
import com.monroeworld.dirduo.vfs.Node
import com.monroeworld.dirduo.vfs.isSafeName
import com.monroeworld.dirduo.vfs.joinPath
import jcifs.CIFSContext
import jcifs.config.PropertyConfiguration
import jcifs.context.BaseContext
import jcifs.smb.NtlmPasswordAuthenticator
import jcifs.smb.SmbFile
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.Properties

class SmbFileSystem(private val s: Server) : FileSystem {
    override val id = "smb:${s.id}"
    override val label = s.title
    override val writable = true
    private val context: CIFSContext by lazy {
        val p = Properties().apply {
            // SMB1 is left off: it has no real protection, and anything from the last 15 years speaks SMB2.
            setProperty("jcifs.smb.client.minVersion", "SMB202")
            setProperty("jcifs.smb.client.maxVersion", "SMB311")
            setProperty("jcifs.smb.client.responseTimeout", "20000")
            setProperty("jcifs.smb.client.connTimeout", "8000")
            setProperty("jcifs.resolveOrder", "DNS")
        }
        val base = BaseContext(PropertyConfiguration(p))
        if (s.user.isBlank()) base.withGuestCrendentials()
        else base.withCredentials(NtlmPasswordAuthenticator(s.user.substringBefore('\\', ""), s.user.substringAfter('\\'), s.password))
    }

    private fun file(path: String, dir: Boolean = false): SmbFile {
        val p = joinPath("/" + s.folder.trim('/'), path.trim('/')).replace(Regex("/+"), "/").trim('/')
        // '#' and '?' are legal in names but special in the address, and jcifs takes the rest as written.
        val url = "smb://${s.host}:${s.port}/" + p + if (dir && p.isNotEmpty()) "/" else ""
        return SmbFile(url, context)
    }

    override fun list(path: String): List<Node> = file(path, true).use { d ->
        // jcifs asks for the list of shares on port 445 whatever port was given.
        if (s.port != 445 && s.folder.isBlank() && path == "/") throw IOException("On port ${s.port}, fill in the share's name in this server's settings")
        d.listFiles().mapNotNull { f ->
            val name = f.name.trimEnd('/')
            f.use { if (!isSafeName(name) || name.endsWith("$")) null else Node(joinPath(path, name), it.isDirectory, if (it.isDirectory) 0 else it.length(), it.lastModified()) }
        }
    }
    override fun stat(path: String): Node? = file(path).use { if (!it.exists()) null else Node(path, it.isDirectory, if (it.isDirectory) 0 else it.length(), it.lastModified()) }
    override fun read(path: String, offset: Long): InputStream = file(path).inputStream.also { s -> var n = offset; while (n > 0) { val k = s.skip(n); if (k <= 0) break; n -= k } }
    override fun write(path: String): OutputStream = file(path).outputStream
    override fun mkdir(path: String) = file(path, true).use { it.mkdir() }
    override fun delete(path: String) {
        val dir = stat(path)?.isDir ?: throw IOException("Already gone")
        // jcifs empties folders by itself; the job engine must have done that first.
        if (dir && list(path).isNotEmpty()) throw IOException("Folder isn't empty")
        file(path, dir).use { it.delete() }
    }
    override fun rename(from: String, to: String) { val dir = stat(from)?.isDir == true; file(from, dir).use { a -> file(to, dir).use { b -> a.renameTo(b) } } }
    override fun setModified(path: String, time: Long) { if (time > 0) file(path).use { it.setLastModified(time) } }
    override fun close() { runCatching { context.close() } }
}
