package com.monroeworld.dirduo.pair

import android.content.Context
import android.content.Intent
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Build
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import com.monroeworld.dirduo.jobs.WorkService
import com.monroeworld.dirduo.storageRoots
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.math.BigInteger
import java.net.InetSocketAddress
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.util.Date
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import javax.security.auth.x500.X500Principal

data class PairedDevice(val peer: Peer, val access: Access, val lastHost: String? = null, val lastPort: Int = 0)
data class Nearby(val fingerprint: String, val name: String, val address: InetSocketAddress)
data class CodePrompt(val peer: Peer, val code: String, val answer: CompletableFuture<Boolean>)

/** Pairing on Android: the key store identity, Wi-Fi discovery, and the list of trusted devices. */
class PeerManager(private val context: Context) {
    private val prefs = context.getSharedPreferences("peers", Context.MODE_PRIVATE)
    private val nsd = context.getSystemService(NsdManager::class.java)
    private var server: PeerServer? = null
    private var registration: NsdManager.RegistrationListener? = null
    private var discovery: NsdManager.DiscoveryListener? = null
    private val resolving = ArrayDeque<NsdServiceInfo>()
    private var resolveBusy = false

    val paired = MutableStateFlow(load())
    val nearby = MutableStateFlow<List<Nearby>>(emptyList())
    val sharing = MutableStateFlow(false)
    val prompt = MutableStateFlow<CodePrompt?>(null)
    @Volatile var pairingOpen = false

    val deviceName: String
        get() = prefs.getString("name", null)
            ?: android.provider.Settings.Global.getString(context.contentResolver, "device_name")
            ?: Build.MODEL

    val identity: Identity by lazy {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        if (!ks.containsAlias(ALIAS)) {
            KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_EC, "AndroidKeyStore").apply {
                initialize(
                    KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_SIGN or KeyProperties.PURPOSE_VERIFY)
                        .setAlgorithmParameterSpec(java.security.spec.ECGenParameterSpec("secp256r1"))
                        .setDigests(KeyProperties.DIGEST_NONE, KeyProperties.DIGEST_SHA256, KeyProperties.DIGEST_SHA384, KeyProperties.DIGEST_SHA512)
                        .setCertificateSubject(X500Principal("CN=DirDuo"))
                        .setCertificateSerialNumber(BigInteger.valueOf(System.currentTimeMillis()))
                        .setCertificateNotBefore(Date(0))
                        .setCertificateNotAfter(Date(4_102_444_800_000))
                        .build(),
                )
            }.generateKeyPair()
        }
        Identity(ks, ALIAS, null)
    }

    private val policy = object : PeerPolicy {
        override val deviceName get() = this@PeerManager.deviceName
        override fun roots(): Map<String, File> = storageRoots(context)
        override fun access(fingerprint: String) = paired.value.firstOrNull { it.peer.fingerprint == fingerprint }?.access
        override val pairingOpen get() = this@PeerManager.pairingOpen
        override fun confirm(peer: Peer, code: String) = ask(peer, code)
        override fun paired(peer: Peer) = remember(peer, null)
    }

    private fun ask(peer: Peer, code: String): Boolean {
        val p = CodePrompt(peer, code, CompletableFuture())
        prompt.value = p
        return try { p.answer.get(110, TimeUnit.SECONDS) } catch (e: Exception) { false } finally { prompt.update { if (it === p) null else it } }
    }

    /** Blocking. Starts answering paired devices and announcing this one on the network. */
    @Synchronized fun startSharing() {
        if (server != null) return
        // A fixed port lets a PC be given an address by hand when it can't find this device by itself.
        val s = (try { PeerServer(identity, policy, PORT) } catch (e: IOException) { PeerServer(identity, policy) }).also { it.start() }
        server = s
        val info = NsdServiceInfo().apply {
            serviceName = "DirDuo-" + identity.fingerprint.take(12)
            serviceType = TYPE
            port = s.port
            setAttribute("fp", identity.fingerprint)
            // Bonjour limits one attribute to 255 bytes.
            setAttribute("n", deviceName.take(40))
        }
        registration = object : NsdManager.RegistrationListener {
            override fun onServiceRegistered(i: NsdServiceInfo) {}
            override fun onRegistrationFailed(i: NsdServiceInfo, code: Int) {}
            override fun onServiceUnregistered(i: NsdServiceInfo) {}
            override fun onUnregistrationFailed(i: NsdServiceInfo, code: Int) {}
        }.also { nsd.registerService(info, NsdManager.PROTOCOL_DNS_SD, it) }
        prefs.edit().putBoolean("sharing", true).apply()
        sharing.value = true
        runCatching { context.startForegroundService(Intent(context, WorkService::class.java)) }
    }

    @Synchronized fun stopSharing() {
        registration?.let { runCatching { nsd.unregisterService(it) } }
        registration = null
        server?.close()
        server = null
        prefs.edit().putBoolean("sharing", false).apply()
        sharing.value = false
    }

    /** What to type on a PC that can't find this device. */
    val typedAddress: String? get() {
        val port = server?.port ?: return null
        val host = java.net.NetworkInterface.getNetworkInterfaces()?.toList().orEmpty()
            .filter { it.isUp && !it.isLoopback && !it.name.startsWith("rmnet") && !it.name.startsWith("tun") }.sortedByDescending { it.name.startsWith("wlan") }
            .flatMap { it.inetAddresses.toList() }.firstOrNull { it is java.net.Inet4Address && it.isSiteLocalAddress }?.hostAddress ?: return null
        return if (port == PORT) host else "$host:$port"
    }

    val sharingWanted get() = prefs.getBoolean("sharing", false)

    @Synchronized fun startLooking() {
        if (discovery != null) return
        discovery = object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(t: String) {}
            override fun onDiscoveryStopped(t: String) {}
            override fun onStartDiscoveryFailed(t: String, code: Int) { discovery = null }
            override fun onStopDiscoveryFailed(t: String, code: Int) {}
            override fun onServiceFound(i: NsdServiceInfo) = synchronized(resolving) { resolving.addLast(i); pump() }
            override fun onServiceLost(i: NsdServiceInfo) =
                nearby.update { l -> l.filterNot { i.serviceName.startsWith("DirDuo-" + it.fingerprint.take(12)) } }
        }.also { nsd.discoverServices(TYPE, NsdManager.PROTOCOL_DNS_SD, it) }
    }

    @Synchronized fun stopLooking() {
        discovery?.let { runCatching { nsd.stopServiceDiscovery(it) } }
        discovery = null
    }

    /** Older Android resolves one service at a time and fails the rest, so they queue. */
    private fun pump() {
        if (resolveBusy) return
        val next = resolving.removeFirstOrNull() ?: return
        resolveBusy = true
        @Suppress("DEPRECATION")
        nsd.resolveService(next, object : NsdManager.ResolveListener {
            override fun onResolveFailed(i: NsdServiceInfo, code: Int) = done()
            override fun onServiceResolved(i: NsdServiceInfo) {
                val fp = i.attributes["fp"]?.decodeToString()
                val host = i.host
                if (fp != null && host != null && fp.matches(Regex("[0-9a-f]{64}")) && fp != identity.fingerprint) {
                    val name = cleanDeviceName(i.attributes["n"]?.decodeToString() ?: "")
                    val n = Nearby(fp, name, InetSocketAddress(host, i.port))
                    nearby.update { l -> l.filterNot { it.fingerprint == fp } + n }
                    if (paired.value.any { it.peer.fingerprint == fp }) seen(n)
                }
                done()
            }
            private fun done() = synchronized(resolving) { resolveBusy = false; pump() }
        })
    }

    /** Blocking. Null when either person said the codes don't match. */
    fun pair(address: InetSocketAddress): Peer? =
        pairWith(identity, address, deviceName, ::ask)?.also { remember(it, address) }

    /** What [name] claims on the network is only a hint. The handshake checks the key before anything is sent. */
    fun fileSystem(d: PairedDevice): PeerFileSystem = PeerFileSystem(identity, d.peer) {
        val fp = d.peer.fingerprint
        nearby.value.firstOrNull { it.fingerprint == fp }?.address
            ?: paired.value.firstOrNull { it.peer.fingerprint == fp }?.let { p -> p.lastHost?.let { InetSocketAddress(it, p.lastPort) } }
            ?: throw IOException("${d.peer.name} isn't on this network. Open DirDuo on it and turn sharing on.")
    }

    private fun remember(peer: Peer, address: InetSocketAddress?) = change { l ->
        val old = l.firstOrNull { it.peer.fingerprint == peer.fingerprint }
        l.filterNot { it.peer.fingerprint == peer.fingerprint } + PairedDevice(
            peer, old?.access ?: Access.FULL,
            address?.address?.hostAddress ?: old?.lastHost, address?.port ?: old?.lastPort ?: 0,
        )
    }

    private fun seen(n: Nearby) = change { l ->
        l.map { if (it.peer.fingerprint == n.fingerprint) it.copy(lastHost = n.address.address?.hostAddress, lastPort = n.address.port) else it }
    }

    fun setAccess(fp: String, access: Access) = change { l -> l.map { if (it.peer.fingerprint == fp) it.copy(access = access) else it } }
    fun forget(fp: String) = change { l -> l.filterNot { it.peer.fingerprint == fp } }

    @Synchronized private fun change(f: (List<PairedDevice>) -> List<PairedDevice>) {
        val l = f(paired.value)
        paired.value = l
        prefs.edit().putString("list", JSONArray(l.map {
            JSONObject().put("fp", it.peer.fingerprint).put("name", it.peer.name).put("access", it.access.name)
                .put("host", it.lastHost ?: "").put("port", it.lastPort)
        }).toString()).apply()
    }

    private fun load(): List<PairedDevice> {
        val a = JSONArray(prefs.getString("list", "[]"))
        return (0 until a.length()).map { a.getJSONObject(it) }.map {
            PairedDevice(Peer(it.getString("fp"), it.getString("name")), Access.valueOf(it.getString("access")),
                it.optString("host").ifEmpty { null }, it.optInt("port"))
        }
    }

    private companion object {
        const val ALIAS = "dirduo-identity"
        const val PORT = 8687
        const val TYPE = "_dirduo._tcp."
    }
}
