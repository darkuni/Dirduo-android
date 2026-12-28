import com.monroeworld.dirduo.pair.*
import java.io.File
import java.security.KeyStore

/**
 * A stand-in phone for testing the PC side: DirDuo's real pairing server over an ordinary folder.
 * args: folder, keystore, port, control file. The control file holds FULL, READ or NONE and is read on every request.
 */
fun main(a: Array<String>) {
    val ks = KeyStore.getInstance("PKCS12").apply { File(a[1]).inputStream().use { load(it, "secret".toCharArray()) } }
    val control = File(a[3])
    val paired = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
    val s = PeerServer(Identity(ks, "me", "secret".toCharArray()), object : PeerPolicy {
        override val deviceName = System.getenv("DIRDUO_PEER_NAME") ?: "Test phone \uD83D\uDCF1"
        override fun roots() = mapOf("Internal storage" to File(a[0]))
        override fun access(fingerprint: String) = if (fingerprint !in paired) null else when (control.readText().trim()) { "FULL" -> Access.FULL; "READ" -> Access.READ; else -> null }
        override val pairingOpen = true
        override fun confirm(peer: Peer, code: String): Boolean { println("CODE $code ${peer.name}"); return true }
        override fun paired(peer: Peer) { paired += peer.fingerprint; println("PAIRED") }
    }, a[2].toInt())
    s.start()
    println("READY ${s.port}")
    Thread.currentThread().join()
}
