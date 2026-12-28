package com.monroeworld.dirduo.net

import com.monroeworld.dirduo.vfs.FileSystem
import com.monroeworld.dirduo.vfs.Node
import com.monroeworld.dirduo.vfs.isSafeName
import com.monroeworld.dirduo.vfs.joinPath
import com.monroeworld.dirduo.vfs.parentPath
import org.apache.commons.net.ftp.FTP
import org.apache.commons.net.ftp.FTPClient
import org.apache.commons.net.ftp.FTPFile
import org.apache.commons.net.ftp.FTPReply
import org.apache.commons.net.ftp.FTPSClient
import java.io.FilterInputStream
import java.io.FilterOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import java.time.Duration
import java.util.concurrent.ConcurrentLinkedDeque
import javax.net.ssl.X509TrustManager

class FtpFileSystem(private val s: Server, private val onPin: (String) -> Unit) : FileSystem {
    override val id = "ftp:${s.id}"
    override val label = s.title
    override val writable = true
    @Volatile private var pin = s.pin
    private val idle = ConcurrentLinkedDeque<FTPClient>()

    private fun connect(): FTPClient {
        val c = if (s.kind == Kind.FTPS) FTPSClient(false).apply {
            // Home servers sign their own certificates, so the first one seen is remembered and has to stay the same.
            trustManager = object : X509TrustManager {
                override fun checkClientTrusted(c: Array<out X509Certificate>?, a: String?) = throw CertificateException()
                override fun checkServerTrusted(chain: Array<out X509Certificate>, a: String?) {
                    val fp = sha256Hex(chain[0].encoded)
                    val known = pin
                    if (known == null) { pin = fp; onPin(fp) } else if (known != fp) throw CertificateException("${s.title} shows a different certificate than before")
                }
                override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
            }
        } else FTPClient()
        try {
            c.connectTimeout = 8_000
            c.defaultTimeout = 15_000
            c.setDataTimeout(Duration.ofSeconds(30))
            c.controlEncoding = "UTF-8"
            c.connect(s.host, s.port)
            if (!FTPReply.isPositiveCompletion(c.replyCode)) throw IOException("${s.title} refused the connection")
            if (!c.login(s.user.ifBlank { "anonymous" }, s.password)) throw IOException("${s.title} didn't accept that name or password")
            if (c is FTPSClient) { c.execPBSZ(0); c.execPROT("P") }
            c.enterLocalPassiveMode()
            c.setFileType(FTP.BINARY_FILE_TYPE)
            return c
        } catch (e: Throwable) { runCatching { c.disconnect() }; throw e }
    }

    private fun take(): FTPClient {
        while (true) {
            val c = idle.pollLast() ?: return connect()
            if (runCatching { c.sendNoOp() }.getOrDefault(false)) return c
            runCatching { c.disconnect() }
        }
    }
    private fun drop(c: FTPClient) { runCatching { c.disconnect() } }
    private fun <T> ftp(block: (FTPClient) -> T): T { val c = take(); try { return block(c).also { idle.addLast(c) } } catch (e: Throwable) { drop(c); throw e } }
    private fun FTPClient.must(ok: Boolean) { if (!ok) throw IOException(replyString?.trim()?.ifEmpty { null } ?: "Server refused") }
    /** A line break inside a name would be read as a second command. */
    private fun real(path: String): String {
        if (path.any { it == '\r' || it == '\n' }) throw IOException("Unusable name")
        return ("/" + s.folder.trim('/') + path).replace(Regex("/+"), "/").let { if (it.length > 1) it.trimEnd('/') else it }
    }
    private fun node(dir: String, f: FTPFile) = Node(joinPath(dir, f.name), f.isDirectory, if (f.isDirectory) 0 else f.size, f.timestamp?.timeInMillis ?: 0)

    override fun list(path: String): List<Node> = ftp { c ->
        // Changing into the folder first avoids servers that split LIST arguments at spaces.
        c.must(c.changeWorkingDirectory(real(path)))
        val l = if (c.hasFeature("MLST")) c.mlistDir() else c.listFiles()
        c.must(FTPReply.isPositiveCompletion(c.replyCode))
        l.filter { it != null && isSafeName(it.name) }.map { node(path, it) }
    }
    override fun stat(path: String): Node? = if (path == "/") Node("/", true) else {
        val want = path.trimEnd('/').substringAfterLast('/')
        try { list(parentPath(path)).firstOrNull { it.name == want } } catch (e: IOException) { if (parentPath(path) == "/") throw e else null }
    }
    override fun read(path: String, offset: Long): InputStream {
        val c = take()
        try {
            c.restartOffset = offset
            val i = c.retrieveFileStream(real(path)) ?: throw IOException(c.replyString)
            return object : FilterInputStream(i) {
                private var end = false
                private var shut = false
                override fun read() = super.read().also { if (it < 0) end = true }
                override fun read(b: ByteArray, o: Int, l: Int) = super.read(b, o, l).also { if (it < 0) end = true }
                override fun close() {
                    if (shut) return
                    shut = true
                    super.close()
                    if (!end) return drop(c)
                    if (!runCatching { c.completePendingCommand() }.getOrDefault(false)) { drop(c); throw IOException("The download was cut short") }
                    idle.addLast(c)
                }
            }
        } catch (e: Throwable) { drop(c); throw e }
    }
    override fun write(path: String): OutputStream {
        val c = take()
        try {
            val o = c.storeFileStream(real(path)) ?: throw IOException(c.replyString)
            return object : FilterOutputStream(o) {
                private var shut = false
                override fun write(b: ByteArray, off: Int, len: Int) = out.write(b, off, len)
                override fun close() {
                    if (shut) return
                    shut = true
                    try { super.close(); c.must(c.completePendingCommand()); idle.addLast(c) } catch (e: Throwable) { drop(c); throw e }
                }
            }
        } catch (e: Throwable) { drop(c); throw e }
    }
    override fun mkdir(path: String) = ftp { it.must(it.makeDirectory(real(path))) }
    override fun delete(path: String) { val dir = stat(path)?.isDir ?: throw IOException("Already gone"); ftp { it.must(if (dir) it.removeDirectory(real(path)) else it.deleteFile(real(path))) } }
    override fun rename(from: String, to: String) { if (stat(to) != null) throw IOException("$to already exists"); ftp { it.must(it.rename(real(from), real(to))) } }
    override fun close() { while (true) drop(idle.pollLast() ?: return) }
}
