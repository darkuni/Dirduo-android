package com.monroeworld.dirduo.net

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import com.monroeworld.dirduo.vfs.FileSystem
import kotlinx.coroutines.flow.MutableStateFlow
import org.json.JSONArray
import org.json.JSONObject
import java.security.KeyStore
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

enum class Kind(val title: String, val port: Int) {
    SMB("Windows share (SMB)", 445), SFTP("SFTP (SSH)", 22), FTP("FTP", 21), FTPS("FTP with TLS", 21), WEBDAV("WebDAV", 443)
}

data class Server(
    val id: String = UUID.randomUUID().toString(), val kind: Kind = Kind.SMB, val name: String = "", val host: String = "",
    val port: Int = kind.port, val user: String = "", val password: String = "", val folder: String = "", val tls: Boolean = true,
    /** Key or certificate seen on first connect. A different one later means stop, not carry on. */
    val pin: String? = null,
) { val title get() = name.ifBlank { host } }

fun Server.open(onPin: (String) -> Unit): FileSystem = when (kind) {
    Kind.SMB -> SmbFileSystem(this)
    Kind.SFTP -> SftpFileSystem(this, onPin)
    Kind.FTP, Kind.FTPS -> FtpFileSystem(this, onPin)
    Kind.WEBDAV -> WebDavFileSystem(this)
}

/** Saved servers. Passwords are encrypted with a key that never leaves the device's key store. */
class ServerStore(context: Context) {
    private val prefs = context.getSharedPreferences("servers", Context.MODE_PRIVATE)
    val servers = MutableStateFlow(load())

    @Synchronized fun save(s: Server) = store(servers.value.filterNot { it.id == s.id } + s)
    @Synchronized fun remove(id: String) = store(servers.value.filterNot { it.id == id })
    @Synchronized fun pin(id: String, pin: String) = store(servers.value.map { if (it.id == id) it.copy(pin = pin) else it })

    private fun store(l: List<Server>) {
        servers.value = l
        prefs.edit().putString("list", JSONArray(l.map {
            JSONObject().put("id", it.id).put("kind", it.kind.name).put("name", it.name).put("host", it.host).put("port", it.port)
                .put("user", it.user).put("secret", seal(it.password)).put("folder", it.folder).put("tls", it.tls).put("pin", it.pin ?: "")
        }).toString()).apply()
    }

    private fun load(): List<Server> {
        val a = JSONArray(prefs.getString("list", "[]"))
        return (0 until a.length()).map { a.getJSONObject(it) }.map {
            Server(it.getString("id"), Kind.valueOf(it.getString("kind")), it.getString("name"), it.getString("host"), it.getInt("port"),
                it.getString("user"), unseal(it.getString("secret")), it.getString("folder"), it.getBoolean("tls"), it.getString("pin").ifEmpty { null })
        }
    }

    private fun key(): SecretKey {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (ks.getKey("dirduo-servers", null) as? SecretKey)?.let { return it }
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").apply {
            init(KeyGenParameterSpec.Builder("dirduo-servers", KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM).setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).build())
        }.generateKey()
    }

    private fun seal(s: String): String {
        if (s.isEmpty()) return ""
        val c = Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.ENCRYPT_MODE, key()) }
        return Base64.encodeToString(c.iv + c.doFinal(s.toByteArray()), Base64.NO_WRAP)
    }

    private fun unseal(s: String): String = if (s.isEmpty()) "" else try {
        val b = Base64.decode(s, Base64.NO_WRAP)
        val c = Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, b, 0, 12)) }
        c.doFinal(b, 12, b.size - 12).decodeToString()
    } catch (e: Exception) { "" }
}
