package com.monroeworld.dirduo.pair

import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.security.MessageDigest
import java.security.SecureRandom

enum class Access { READ, FULL }

data class Peer(val fingerprint: String, val name: String)

internal object Op {
    const val PAIR = 1
    const val LIST = 2
    const val STAT = 3
    const val READ = 4
    const val WRITE = 5
    const val MKDIR = 6
    const val DELETE = 7
    const val RENAME = 8
    const val SET_MODIFIED = 9
    /** One piece of a file, so a PC can jump around in it without a new connection each time. */
    const val BLOCK = 10
    const val SPACE = 11
}

internal const val CHUNK = 128 * 1024
internal const val MAX_BLOCK = 1024 * 1024
internal const val MAX_LIST = 2_000_000
internal const val PAIR_TIMEOUT_MS = 120_000
private const val NONCE = 32

internal fun newNonce() = ByteArray(NONCE).also { SecureRandom().nextBytes(it) }
internal fun DataInputStream.readNonce() = ByteArray(NONCE).also { readFully(it) }
internal fun commitment(nonce: ByteArray): ByteArray = sha256("dirduo-commit".toByteArray(), nonce)

/**
 * The six digits both people compare. It covers both certificates, so somebody relaying between the
 * two devices (with certificates of their own) makes the codes differ. The connecting side commits to
 * its nonce before seeing the other one, so a relay can't keep trying keys until the digits match.
 */
internal fun pairingCode(clientFp: String, serverFp: String, clientNonce: ByteArray, serverNonce: ByteArray): String {
    val h = sha256("dirduo-pair-v1".toByteArray(), clientFp.toByteArray(), serverFp.toByteArray(), clientNonce, serverNonce)
    var n = 0L
    for (i in 0 until 7) n = (n shl 8) or (h[i].toLong() and 0xff)
    return "%06d".format(n % 1_000_000)
}

private fun sha256(vararg parts: ByteArray): ByteArray =
    MessageDigest.getInstance("SHA-256").run { parts.forEach(::update); digest() }

/** A name another device gave us: shown on screen, so no control or direction-override characters. */
internal fun cleanDeviceName(s: String): String =
    s.filter { !it.isISOControl() && Character.getType(it) != Character.FORMAT.toInt() }.trim().take(48).ifEmpty { "Unnamed device" }

internal fun DataOutputStream.ok() = writeByte(0)

internal fun DataOutputStream.fail(message: String?) {
    writeByte(1)
    writeUTF((message ?: "Failed").take(500))
    flush()
}

/** The other device answered, and the answer was no. The connection itself is still good. */
class PeerException(message: String) : IOException(message)

internal fun DataInputStream.expectOk() {
    if (readUnsignedByte() != 0) throw PeerException(readUTF())
}
