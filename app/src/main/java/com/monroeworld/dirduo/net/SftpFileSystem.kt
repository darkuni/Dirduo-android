package com.monroeworld.dirduo.net

import com.jcraft.jsch.ChannelSftp
import com.jcraft.jsch.ChannelShell
import com.jcraft.jsch.HostKey
import com.jcraft.jsch.HostKeyRepository
import com.jcraft.jsch.JSch
import com.jcraft.jsch.JSchException
import com.jcraft.jsch.Session
import com.jcraft.jsch.SftpException
import com.jcraft.jsch.UserInfo
import com.monroeworld.dirduo.vfs.FileSystem
import com.monroeworld.dirduo.vfs.Node
import com.monroeworld.dirduo.vfs.isSafeName
import com.monroeworld.dirduo.vfs.joinPath
import java.io.FilterInputStream
import java.io.FilterOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.security.MessageDigest

fun sha256Hex(b: ByteArray) = MessageDigest.getInstance("SHA-256").digest(b).joinToString("") { "%02x".format(it) }

/** Trusts the key from the first connection and refuses any other, like ssh's known_hosts. */
private class PinnedHost(private val pin: () -> String?, private val learn: (String) -> Unit) : HostKeyRepository {
    override fun check(host: String, key: ByteArray): Int {
        val fp = sha256Hex(key)
        val known = pin() ?: run { learn(fp); return HostKeyRepository.OK }
        return if (known == fp) HostKeyRepository.OK else HostKeyRepository.CHANGED
    }
    override fun add(k: HostKey?, ui: UserInfo?) {}
    override fun remove(h: String?, t: String?) {}
    override fun remove(h: String?, t: String?, k: ByteArray?) {}
    override fun getKnownHostsRepositoryID() = "dirduo"
    override fun getHostKey(): Array<HostKey> = emptyArray()
    override fun getHostKey(h: String?, t: String?): Array<HostKey> = emptyArray()
}

class SshLink(private val s: Server, private val onPin: (String) -> Unit) {
    private var pin = s.pin
    private var session: Session? = null

    @Synchronized fun session(): Session {
        session?.let { if (it.isConnected) return it }
        try {
            val n = JSch().apply { hostKeyRepository = PinnedHost({ pin }) { pin = it; onPin(it) } }.getSession(s.user, s.host, s.port)
            n.setPassword(s.password)
            n.setConfig("StrictHostKeyChecking", "yes")
            n.setConfig("PreferredAuthentications", "password,keyboard-interactive")
            n.userInfo = object : UserInfo, com.jcraft.jsch.UIKeyboardInteractive {
                override fun getPassphrase() = null
                override fun getPassword() = s.password
                override fun promptPassword(m: String?) = true
                override fun promptPassphrase(m: String?) = false
                override fun promptYesNo(m: String?) = false
                override fun showMessage(m: String?) {}
                override fun promptKeyboardInteractive(d: String?, n: String?, i: String?, p: Array<out String>, e: BooleanArray?) = Array(p.size) { s.password }
            }
            n.serverAliveInterval = 20_000
            n.connect(10_000)
            session = n
            return n
        } catch (e: JSchException) {
            val m = e.message.orEmpty()
            throw IOException(when {
                m.contains("HostKey has been changed", true) -> "${s.title} shows a different key than before. If you reinstalled it, remove and add the server again."
                m.contains("Auth", true) -> "${s.title} didn't accept that name or password"
                else -> "Can't reach ${s.title}: $m"
            }, e)
        }
    }

    fun shell(cols: Int, rows: Int): ChannelShell = (session().openChannel("shell") as ChannelShell).apply { setPtyType("xterm-256color", cols, rows, 0, 0) }
    @Synchronized fun close() { session?.disconnect(); session = null }
}

class SftpFileSystem(private val s: Server, onPin: (String) -> Unit) : FileSystem {
    override val id = "sftp:${s.id}"
    override val label = s.title
    override val writable = true
    val link = SshLink(s, onPin)

    private fun real(path: String) = ("/" + s.folder.trim('/') + path).replace(Regex("/+"), "/")
    /** jsch treats * ? [ ] and backslash as patterns; file names mean them literally. */
    private fun quote(path: String) = real(path).replace(Regex("([\\\\*?\\[\\]])"), "\\\\$1")

    private fun channel(): ChannelSftp = try { (link.session().openChannel("sftp") as ChannelSftp).apply { connect(10_000) } }
        catch (e: JSchException) { throw IOException(e.message, e) }

    private fun <T> sftp(block: (ChannelSftp) -> T): T {
        val c = channel()
        try { return block(c) } catch (e: SftpException) { throw IOException(e.message ?: "Server refused", e) } finally { c.disconnect() }
    }

    override fun list(path: String): List<Node> = sftp { c ->
        c.ls(quote(path)).mapNotNull { e ->
            if (!isSafeName(e.filename)) return@mapNotNull null
            val p = joinPath(path, e.filename)
            val a = if (e.attrs.isLink) runCatching { c.stat(quote(p)) }.getOrDefault(e.attrs) else e.attrs
            Node(p, a.isDir, if (a.isDir) 0 else a.size, a.mTime.toLong() * 1000)
        }
    }
    override fun stat(path: String): Node? = sftp { c ->
        try { c.stat(quote(path)).let { Node(path, it.isDir, if (it.isDir) 0 else it.size, it.mTime.toLong() * 1000) } }
        catch (e: SftpException) { if (e.id == ChannelSftp.SSH_FX_NO_SUCH_FILE) null else throw e }
    }
    override fun isLink(path: String) = sftp { it.lstat(quote(path)).isLink }
    override fun read(path: String, offset: Long): InputStream {
        val c = channel()
        try { return object : FilterInputStream(c.get(quote(path), null, offset)) { override fun close() { try { super.close() } finally { c.disconnect() } } } }
        catch (e: SftpException) { c.disconnect(); throw IOException(e.message, e) }
    }
    override fun write(path: String): OutputStream {
        val c = channel()
        try { return object : FilterOutputStream(c.put(quote(path))) {
            override fun write(b: ByteArray, off: Int, len: Int) = out.write(b, off, len)
            override fun close() { try { super.close() } finally { c.disconnect() } }
        } } catch (e: SftpException) { c.disconnect(); throw IOException(e.message, e) }
    }
    override fun mkdir(path: String) = sftp { it.mkdir(quote(path)) }
    override fun delete(path: String) = sftp { c -> if (c.lstat(quote(path)).isDir) c.rmdir(quote(path)) else c.rm(quote(path)) }
    override fun rename(from: String, to: String) {
        if (stat(to) != null) throw IOException("$to already exists")
        sftp { it.rename(quote(from), quote(to)) }
    }
    override fun setModified(path: String, time: Long) { if (time > 0) sftp { it.setMtime(quote(path), (time / 1000).toInt()) } }
    override fun close() = link.close()
}
