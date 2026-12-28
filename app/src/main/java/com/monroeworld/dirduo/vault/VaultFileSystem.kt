package com.monroeworld.dirduo.vault

import com.monroeworld.dirduo.vfs.FileSystem
import com.monroeworld.dirduo.vfs.Node
import com.monroeworld.dirduo.vfs.isSafeName
import com.monroeworld.dirduo.vfs.joinPath
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.EOFException
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.security.GeneralSecurityException
import java.security.SecureRandom
import java.util.Base64
import javax.crypto.AEADBadTagException
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

private const val CHUNK = 64 * 1024
private const val TAG = 16
private const val SALT = 32
private const val HEADER = 8 + SALT
private val MAGIC = "DDVAULT1".toByteArray()
private const val KEY_FILE = "dirduo.vault"

private fun hmac(key: ByteArray, vararg parts: ByteArray) = Mac.getInstance("HmacSHA256").run { init(SecretKeySpec(key, "HmacSHA256")); parts.forEach(::update); doFinal() }
private fun gcm(mode: Int, key: ByteArray, nonce: ByteArray) = Cipher.getInstance("AES/GCM/NoPadding").apply { init(mode, SecretKeySpec(key, "AES"), GCMParameterSpec(TAG * 8, nonce)) }
private fun random(n: Int) = ByteArray(n).also { SecureRandom().nextBytes(it) }

/**
 * A folder where names and contents are AES-256-GCM encrypted.
 * A random master key does the encrypting. The password only wraps that key, so it can change without rewriting files.
 */
class Vault private constructor(val dir: File, internal val master: ByteArray) {
    companion object {
        private const val ROUNDS = 600_000

        fun exists(dir: File) = File(dir, KEY_FILE).isFile

        fun create(dir: File, password: CharArray): Vault {
            if (exists(dir)) throw IOException("There's already a vault here")
            if (!dir.isDirectory && !dir.mkdirs()) throw IOException("Can't create the vault folder")
            return Vault(dir, random(32)).also { it.wrap(password) }
        }

        fun unlock(dir: File, password: CharArray): Vault = DataInputStream(File(dir, KEY_FILE).inputStream()).use { i ->
            val magic = ByteArray(8).also(i::readFully)
            if (!magic.contentEquals(MAGIC)) throw IOException("Not a DirDuo vault")
            val rounds = i.readInt()
            if (rounds !in 100_000..10_000_000) throw IOException("The vault's key file is damaged")
            val salt = ByteArray(SALT).also(i::readFully)
            val nonce = ByteArray(12).also(i::readFully)
            val sealed = ByteArray(32 + TAG).also(i::readFully)
            try { Vault(dir, gcm(Cipher.DECRYPT_MODE, stretch(password, salt, rounds), nonce).doFinal(sealed)) }
            catch (e: AEADBadTagException) { throw IOException("Wrong password") }
        }

        /** For fingerprint unlock, where the key store holds a second wrapped copy of the master key. */
        fun fromMaster(dir: File, master: ByteArray) = Vault(dir, master)

        private fun stretch(p: CharArray, salt: ByteArray, rounds: Int) =
            SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(PBEKeySpec(p, salt, rounds, 256)).encoded
    }

    fun masterCopy() = master.copyOf()
    fun changePassword(p: CharArray) = wrap(p)

    private fun wrap(p: CharArray) {
        val salt = random(SALT); val nonce = random(12)
        val sealed = gcm(Cipher.ENCRYPT_MODE, stretch(p, salt, ROUNDS), nonce).doFinal(master)
        // Losing this file loses everything in the vault, so the old one stays until the new one is on disk.
        val fresh = File(dir, "$KEY_FILE.new")
        java.io.FileOutputStream(fresh).use { f ->
            DataOutputStream(f).apply { write(MAGIC); writeInt(ROUNDS); write(salt); write(nonce); write(sealed); flush() }
            f.fd.sync()
        }
        if (!fresh.renameTo(File(dir, KEY_FILE))) throw IOException("Can't save the vault key")
    }
}

/** Files are 64 KB sealed chunks. Position and "this is the last one" are sealed in, so chunks can't be moved or cut off unnoticed. */
class VaultFileSystem(vault: Vault, override val label: String = "Vault") : FileSystem {
    override val id = "vault:${vault.dir.path}"
    override val writable = true
    private val root = vault.dir
    private val nameKey = hmac(vault.master, "names".toByteArray())
    private val nameMac = hmac(vault.master, "name-iv".toByteArray())
    private val fileKey = hmac(vault.master, "files".toByteArray())

    private fun seal(name: String): String {
        val b = name.toByteArray()
        val iv = hmac(nameMac, b).copyOf(12)
        val out = Base64.getUrlEncoder().withoutPadding().encodeToString(iv + gcm(Cipher.ENCRYPT_MODE, nameKey, iv).doFinal(b))
        if (out.length > 250) throw IOException("That name is too long for the vault")
        return out
    }

    private fun unseal(s: String): String? = try {
        val b = Base64.getUrlDecoder().decode(s)
        gcm(Cipher.DECRYPT_MODE, nameKey, b.copyOf(12)).doFinal(b, 12, b.size - 12).decodeToString().takeIf(::isSafeName)
    } catch (e: GeneralSecurityException) { null } catch (e: RuntimeException) { null }

    private fun real(path: String) = path.split('/').filter { it.isNotEmpty() }.fold(root) { d, n -> if (!isSafeName(n)) throw IOException("Unusable name") else File(d, seal(n)) }

    private fun plainSize(f: File): Long {
        val body = f.length() - HEADER
        return if (body < TAG) 0 else body - ((body + CHUNK + TAG - 1) / (CHUNK + TAG)) * TAG
    }
    private fun node(path: String, f: File) = Node(path, f.isDirectory, if (f.isDirectory) 0 else plainSize(f), f.lastModified())

    override fun list(path: String) = (real(path).listFiles() ?: throw IOException("Can't open this folder")).mapNotNull { f -> unseal(f.name)?.let { node(joinPath(path, it), f) } }
    override fun stat(path: String) = real(path).takeIf { it.exists() }?.let { node(path, it) }
    override fun mkdir(path: String) { val f = real(path); if (!f.mkdir() && !f.isDirectory) throw IOException("Can't create that folder") }
    override fun delete(path: String) { if (real(path) == root || !real(path).delete()) throw IOException("Can't delete that") }
    override fun rename(from: String, to: String) { val t = real(to); if (t.exists()) throw IOException("$to already exists"); if (!real(from).renameTo(t)) throw IOException("Can't rename that") }
    override fun setModified(path: String, time: Long) { if (time > 0) real(path).setLastModified(time) }

    private fun nonce(i: Long, last: Boolean) = ByteBuffer.allocate(12).putInt(if (last) 1 else 0).putLong(i).array()

    override fun write(path: String): OutputStream {
        val f = java.io.FileOutputStream(real(path))
        val salt = random(SALT)
        try { f.write(MAGIC); f.write(salt) } catch (e: IOException) { f.close(); throw e }
        val key = hmac(fileKey, salt)
        return object : OutputStream() {
            private val buf = ByteArray(CHUNK)
            private var n = 0
            private var i = 0L
            private var shut = false
            private fun put(last: Boolean) { f.write(gcm(Cipher.ENCRYPT_MODE, key, nonce(i++, last)).doFinal(buf, 0, n)); n = 0 }
            override fun write(b: Int) { if (n == CHUNK) put(false); buf[n++] = b.toByte() }
            override fun write(b: ByteArray, off: Int, len: Int) {
                var o = off; val end = off + len
                while (o < end) { if (n == CHUNK) put(false); val k = minOf(CHUNK - n, end - o); System.arraycopy(b, o, buf, n, k); n += k; o += k }
            }
            override fun close() { if (shut) return; shut = true; f.use { put(true) } }
        }
    }

    override fun read(path: String, offset: Long): InputStream {
        val f = RandomAccessFile(real(path), "r")
        try {
            val head = ByteArray(HEADER)
            try { f.readFully(head) } catch (e: EOFException) { throw IOException("This file is damaged") }
            if (!head.copyOf(8).contentEquals(MAGIC)) throw IOException("This file is damaged")
            val key = hmac(fileKey, head.copyOfRange(8, HEADER))
            val body = f.length() - HEADER
            val chunks = (body + CHUNK + TAG - 1) / (CHUNK + TAG)
            if (chunks < 1) throw IOException("This file is damaged")
            return object : InputStream() {
                private var i = offset / CHUNK
                private var buf = ByteArray(0)
                private var at = 0
                init { if (i < chunks) { next(); at = minOf((offset % CHUNK).toInt(), buf.size) } }
                private fun next(): Boolean {
                    if (i >= chunks) return false
                    val pos = i * (CHUNK + TAG)
                    val b = ByteArray(minOf((CHUNK + TAG).toLong(), body - pos).toInt())
                    f.seek(HEADER + pos); f.readFully(b)
                    buf = try { gcm(Cipher.DECRYPT_MODE, key, nonce(i, i == chunks - 1)).doFinal(b) } catch (e: GeneralSecurityException) { throw IOException("This file is damaged or was changed") }
                    at = 0; i++
                    return true
                }
                override fun read(): Int { while (at == buf.size) if (!next()) return -1; return buf[at++].toInt() and 0xff }
                override fun read(b: ByteArray, o: Int, l: Int): Int {
                    if (l == 0) return 0
                    while (at == buf.size) if (!next()) return -1
                    val k = minOf(l, buf.size - at); System.arraycopy(buf, at, b, o, k); at += k; return k
                }
                override fun close() = f.close()
            }
        } catch (e: Throwable) { f.close(); throw e }
    }
}
