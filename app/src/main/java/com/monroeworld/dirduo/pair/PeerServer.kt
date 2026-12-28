package com.monroeworld.dirduo.pair

import com.monroeworld.dirduo.vfs.Node
import com.monroeworld.dirduo.vfs.isSafeName
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.Closeable
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.EOFException
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Semaphore
import javax.net.ssl.SSLServerSocket
import javax.net.ssl.SSLSocket
import kotlin.concurrent.thread

/** What the server needs from the app. Called on connection threads. */
interface PeerPolicy {
    val deviceName: String
    /** Top-level folders a peer sees, by display name. */
    fun roots(): Map<String, File>
    /** Asked again for every request and every chunk, so a revoke bites mid-transfer. Null = not paired. */
    fun access(fingerprint: String): Access?
    /** True only while the pairing screen is open. */
    val pairingOpen: Boolean
    /** Shows the code; blocks until the person answers. */
    fun confirm(peer: Peer, code: String): Boolean
    fun paired(peer: Peer)
}

class PeerServer(private val identity: Identity, private val policy: PeerPolicy, port: Int = 0) : Closeable {
    private val socket = (identity.sslContext.serverSocketFactory.createServerSocket(port) as SSLServerSocket)
        .apply { needClientAuth = true }
    val port: Int get() = socket.localPort
    private val clients = ConcurrentHashMap.newKeySet<SSLSocket>()
    private val slots = Semaphore(32)
    private val pairing = Semaphore(1)

    fun start() {
        thread(isDaemon = true, name = "peer-accept") {
            while (!socket.isClosed) {
                val s = try { socket.accept() as SSLSocket } catch (e: IOException) { continue }
                if (!slots.tryAcquire()) { s.close(); continue }
                clients += s
                thread(isDaemon = true, name = "peer-conn") {
                    try { s.use(::serve) } catch (_: Exception) {
                    } finally { clients -= s; slots.release() }
                }
            }
        }
    }

    override fun close() {
        socket.close()
        clients.forEach { runCatching { it.close() } }
    }

    private fun serve(s: SSLSocket) {
        s.soTimeout = 15_000
        s.tcpNoDelay = true
        val fp = s.handshakeFingerprint()
        s.soTimeout = 60_000
        val inp = DataInputStream(BufferedInputStream(s.inputStream, CHUNK))
        val out = DataOutputStream(BufferedOutputStream(s.outputStream, CHUNK))
        while (true) {
            val op = try { inp.readUnsignedByte() } catch (e: EOFException) { return }
            if (op == Op.PAIR) return pair(s, fp, inp, out)
            if (policy.access(fp) == null) return out.fail("This device isn't paired")
            if (!handle(op, fp, inp, out)) return
            out.flush()
        }
    }

    private fun pair(s: SSLSocket, fp: String, inp: DataInputStream, out: DataOutputStream) {
        val peer = Peer(fp, cleanDeviceName(inp.readUTF()))
        val commit = inp.readNonce()
        if (!policy.pairingOpen) return out.fail("Open the pairing screen on the other device first")
        if (!pairing.tryAcquire()) return out.fail("Already pairing with another device")
        try {
            val nonce = newNonce()
            out.ok(); out.write(nonce); out.writeUTF(policy.deviceName); out.flush()
            val clientNonce = inp.readNonce()
            if (!MessageDigest.isEqual(commit, commitment(clientNonce))) throw IOException("Bad commitment")
            s.soTimeout = PAIR_TIMEOUT_MS
            val mine = policy.confirm(peer, pairingCode(fp, identity.fingerprint, clientNonce, nonce))
            out.writeBoolean(mine); out.flush()
            if (inp.readBoolean() && mine) policy.paired(peer)
        } finally { pairing.release() }
    }

    /** Null means the list of roots itself. Anything that leaves its root, symlinks included, is refused. */
    private fun resolve(path: String): File? {
        val parts = path.split('/').filter { it.isNotEmpty() }
        if (parts.isEmpty()) return null
        if (!parts.all(::isSafeName)) throw IOException("Bad path")
        val root = policy.roots()[parts[0]]?.canonicalFile ?: throw IOException("No such storage")
        val f = parts.drop(1).fold(root) { d, n -> File(d, n) }
        val real = f.canonicalPath
        if (real != root.path && !real.startsWith(root.path.trimEnd('/') + "/")) throw IOException("Outside shared storage")
        return f
    }

    private fun item(path: String) =
        resolve(path)?.takeIf { path.trim('/').contains('/') } ?: throw IOException("Can't change this folder")

    private fun DataOutputStream.node(name: String, f: File) {
        val dir = f.isDirectory
        writeUTF(name); writeBoolean(dir); writeLong(if (dir) 0 else f.length()); writeLong(f.lastModified())
    }

    /** False when the stream is out of step and the connection has to go. */
    private fun handle(op: Int, fp: String, inp: DataInputStream, out: DataOutputStream): Boolean {
        val path = inp.readUTF()
        val arg = when (op) {
            Op.RENAME -> inp.readUTF()
            Op.READ, Op.SET_MODIFIED -> inp.readLong()
            else -> null
        }
        try {
            if (op > Op.READ && policy.access(fp) != Access.FULL) throw IOException("The other device allows reading only")
            when (op) {
                Op.LIST -> {
                    val dir = resolve(path)
                    val kids = if (dir == null) policy.roots().toList()
                    else (dir.listFiles() ?: throw IOException("Can't open $path")).map { it.name to it }
                    out.ok(); out.writeInt(kids.size)
                    kids.forEach { (n, f) -> out.node(n, f) }
                }
                Op.STAT -> {
                    val f = resolve(path)
                    val there = f == null || f.exists()
                    out.ok(); out.writeBoolean(there)
                    if (there) {
                        if (f != null) out.node(f.name, f)
                        else { out.writeUTF(""); out.writeBoolean(true); out.writeLong(0); out.writeLong(0) }
                    }
                }
                Op.READ -> return send(item(path), arg as Long, fp, out)
                Op.WRITE -> return receive(item(path), fp, inp, out)
                Op.MKDIR -> {
                    val f = item(path)
                    if (!f.mkdir() && !f.isDirectory) throw IOException("Can't create $path")
                    out.ok()
                }
                Op.DELETE -> { if (!item(path).delete()) throw IOException("Can't delete $path"); out.ok() }
                Op.RENAME -> {
                    val from = item(path)
                    val to = item(arg as String)
                    if (to.exists() && !from.path.equals(to.path, true)) throw IOException("$arg already exists")
                    if (!from.renameTo(to)) throw IOException("Can't rename $path")
                    out.ok()
                }
                Op.SET_MODIFIED -> { item(path).setLastModified(arg as Long); out.ok() }
                else -> { out.fail("Update DirDuo on the other device"); return false }
            }
        } catch (e: IOException) { out.fail(e.message) } catch (e: SecurityException) { out.fail(e.message) }
        return true
    }

    private fun send(f: File, offset: Long, fp: String, out: DataOutputStream): Boolean {
        f.inputStream().use { s ->
            s.channel.position(offset.coerceAtLeast(0))
            out.ok()
            val buf = ByteArray(CHUNK)
            while (true) {
                if (policy.access(fp) == null) return false
                val n = s.read(buf)
                if (n <= 0) break
                out.writeInt(n); out.write(buf, 0, n)
            }
            out.writeInt(0)
        }
        return true
    }

    /** Lands in a side file first: a dropped connection never leaves half a file under the real name. */
    private fun receive(f: File, fp: String, inp: DataInputStream, out: DataOutputStream): Boolean {
        val part = File(f.parentFile, ".${UUID.randomUUID()}.ddpart")
        try {
            part.outputStream().use { o ->
                out.ok(); out.flush()
                val buf = ByteArray(CHUNK)
                while (true) {
                    val n = inp.readInt()
                    if (n == 0) break
                    if (n < 0 || n > CHUNK || policy.access(fp) != Access.FULL) return false
                    inp.readFully(buf, 0, n); o.write(buf, 0, n)
                }
            }
            if (f.isDirectory || !part.renameTo(f)) throw IOException("Can't write ${f.name}")
            out.ok()
            return true
        } finally { part.delete() }
    }
}
