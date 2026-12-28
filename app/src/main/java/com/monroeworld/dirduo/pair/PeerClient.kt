package com.monroeworld.dirduo.pair

import com.monroeworld.dirduo.vfs.FileSystem
import com.monroeworld.dirduo.vfs.Node
import com.monroeworld.dirduo.vfs.isSafeName
import com.monroeworld.dirduo.vfs.joinPath
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.util.concurrent.ConcurrentLinkedDeque
import javax.net.ssl.SSLSocket

private class Conn(identity: Identity, address: InetSocketAddress) {
    val socket = identity.sslContext.socketFactory.createSocket() as SSLSocket
    val fingerprint: String
    val inp: DataInputStream
    val out: DataOutputStream
    var idleSince = 0L

    init {
        try {
            socket.connect(address, 6_000)
            socket.soTimeout = 30_000
            socket.tcpNoDelay = true
            fingerprint = socket.handshakeFingerprint()
            inp = DataInputStream(BufferedInputStream(socket.inputStream, CHUNK))
            out = DataOutputStream(BufferedOutputStream(socket.outputStream, CHUNK))
        } catch (e: Throwable) { close(); throw e }
    }

    fun close() { runCatching { socket.close() } }
}

/** Returns the new peer once both people said the codes match, or null if either said no. */
fun pairWith(identity: Identity, address: InetSocketAddress, myName: String, confirm: (Peer, String) -> Boolean): Peer? {
    val c = Conn(identity, address)
    try {
        val nonce = newNonce()
        c.out.writeByte(Op.PAIR); c.out.writeUTF(myName); c.out.write(commitment(nonce)); c.out.flush()
        c.inp.expectOk()
        val serverNonce = c.inp.readNonce()
        val peer = Peer(c.fingerprint, cleanDeviceName(c.inp.readUTF()))
        c.out.write(nonce); c.out.flush()
        c.socket.soTimeout = PAIR_TIMEOUT_MS
        val mine = confirm(peer, pairingCode(identity.fingerprint, c.fingerprint, nonce, serverNonce))
        c.out.writeBoolean(mine); c.out.flush()
        return if (c.inp.readBoolean() && mine) peer else null
    } finally { c.close() }
}

/** A paired device's storage. [address] is looked up per connection, because phones change IP. */
class PeerFileSystem(
    private val identity: Identity,
    private val peer: Peer,
    private val address: () -> InetSocketAddress,
) : FileSystem {
    override val id = "peer:${peer.fingerprint}"
    override val label = peer.name
    override val writable = true
    private val idle = ConcurrentLinkedDeque<Conn>()

    private fun take(): Conn {
        while (true) {
            val c = idle.pollLast() ?: break
            if (System.nanoTime() - c.idleSince < 20_000_000_000L) return c
            c.close()
        }
        val c = Conn(identity, address())
        if (c.fingerprint != peer.fingerprint) {
            c.close()
            throw IOException("${peer.name} didn't prove its identity. Pair again if it was reset.")
        }
        return c
    }

    private fun give(c: Conn) { c.idleSince = System.nanoTime(); idle.addLast(c) }

    private fun <T> call(op: Int, path: String, args: DataOutputStream.() -> Unit = {}, reply: DataInputStream.() -> T): T {
        val c = take()
        try {
            c.out.writeByte(op); c.out.writeUTF(path); c.out.args(); c.out.flush()
            c.inp.expectOk()
            return c.inp.reply().also { give(c) }
        } catch (e: PeerException) { give(c); throw e } catch (e: Throwable) { c.close(); throw e }
    }

    override fun list(path: String): List<Node> = call(Op.LIST, path) {
        val n = readInt()
        if (n !in 0..MAX_LIST) throw IOException("Bad reply")
        val out = ArrayList<Node>(minOf(n, 4096))
        repeat(n) {
            val name = readUTF()
            val node = Node(joinPath(path, name), readBoolean(), readLong(), readLong())
            if (isSafeName(name)) out += node
        }
        out
    }

    override fun stat(path: String): Node? = call(Op.STAT, path) {
        if (!readBoolean()) null else { readUTF(); Node(path, readBoolean(), readLong(), readLong()) }
    }

    override fun mkdir(path: String) = call(Op.MKDIR, path) {}
    override fun delete(path: String) = call(Op.DELETE, path) {}
    override fun rename(from: String, to: String) = call(Op.RENAME, from, { writeUTF(to) }) {}
    override fun setModified(path: String, time: Long) = call(Op.SET_MODIFIED, path, { writeLong(time) }) {}

    private fun open(op: Int, path: String, args: DataOutputStream.() -> Unit = {}): Conn {
        val c = take()
        try {
            c.out.writeByte(op); c.out.writeUTF(path); c.out.args(); c.out.flush()
            c.inp.expectOk()
            return c
        } catch (e: PeerException) { give(c); throw e } catch (e: Throwable) { c.close(); throw e }
    }

    override fun read(path: String, offset: Long): InputStream {
        val c = open(Op.READ, path) { writeLong(offset) }
        return object : InputStream() {
            private var left = 0
            private var done = false
            private var closed = false

            private fun more(): Boolean {
                if (done) return false
                if (left == 0) {
                    left = c.inp.readInt()
                    if (left !in 0..CHUNK) throw IOException("Bad reply")
                    if (left == 0) done = true
                }
                return !done
            }

            override fun read(): Int {
                if (!more()) return -1
                left--
                return c.inp.readUnsignedByte()
            }

            override fun read(b: ByteArray, off: Int, len: Int): Int {
                if (len == 0) return 0
                if (!more()) return -1
                val n = c.inp.read(b, off, minOf(len, left))
                if (n < 0) throw IOException("Connection lost")
                left -= n
                return n
            }

            /** Stopping early leaves data in the pipe, so that connection can't be reused. */
            override fun close() {
                if (closed) return
                closed = true
                if (done) give(c) else c.close()
            }
        }
    }

    override fun write(path: String): OutputStream {
        val c = open(Op.WRITE, path)
        return object : OutputStream() {
            private var failed = false
            private var closed = false

            override fun write(b: Int) = write(byteArrayOf(b.toByte()))

            override fun write(b: ByteArray, off: Int, len: Int) {
                try {
                    var o = off
                    while (o < off + len) {
                        val n = minOf(CHUNK, off + len - o)
                        c.out.writeInt(n); c.out.write(b, o, n)
                        o += n
                    }
                } catch (e: IOException) { failed = true; c.close(); throw e }
            }

            override fun close() {
                if (closed) return
                closed = true
                if (failed) return
                try {
                    c.out.writeInt(0); c.out.flush()
                    c.inp.expectOk()
                    give(c)
                } catch (e: PeerException) { give(c); throw e } catch (e: Throwable) { c.close(); throw e }
            }
        }
    }

    override fun close() { while (true) (idle.pollLast() ?: return).close() }
}
