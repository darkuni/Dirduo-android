package com.monroeworld.dirduo

import com.monroeworld.dirduo.pair.*
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import java.io.File
import java.io.IOException
import java.net.InetSocketAddress
import java.nio.file.Files
import java.security.KeyStore
import java.util.Random
import java.util.concurrent.ConcurrentHashMap

class PairTest {
    companion object {
        /** keytool ships with every JDK, so tests need no extra crypto library. */
        fun identity(name: String): Identity {
            val f = File(Files.createTempDirectory("ks").toFile(), "k.p12")
            val p = ProcessBuilder(
                File(System.getProperty("java.home"), "bin/keytool").path, "-genkeypair", "-alias", "me", "-keyalg", "EC",
                "-groupname", "secp256r1", "-dname", "CN=$name", "-validity", "3650", "-storetype", "PKCS12",
                "-keystore", f.path, "-storepass", "secret",
            ).redirectErrorStream(true).start()
            val log = p.inputStream.readBytes().decodeToString()
            check(p.waitFor() == 0) { log }
            val ks = KeyStore.getInstance("PKCS12").apply { f.inputStream().use { load(it, "secret".toCharArray()) } }
            return Identity(ks, "me", "secret".toCharArray())
        }
        val tablet by lazy { identity("tablet") }
        val phone by lazy { identity("phone") }
        val stranger by lazy { identity("stranger") }
    }

    inner class Policy : PeerPolicy {
        override val deviceName = "Tablet"
        override fun roots() = mapOf("Storage" to root)
        val allowed = ConcurrentHashMap<String, Access>()
        override fun access(fingerprint: String) = allowed[fingerprint]
        @Volatile override var pairingOpen = true
        @Volatile var answer = true
        @Volatile var code = ""
        override fun confirm(peer: Peer, code: String): Boolean { this.code = code; return answer }
        override fun paired(peer: Peer) { allowed[peer.fingerprint] = Access.FULL }
    }

    lateinit var root: File
    lateinit var policy: Policy
    lateinit var server: PeerServer

    @Before fun up() {
        root = Files.createTempDirectory("shared").toFile()
        policy = Policy()
        server = PeerServer(tablet, policy).also { it.start() }
    }
    @After fun down() = server.close()

    private fun addr() = InetSocketAddress("127.0.0.1", server.port)
    private fun fs(id: Identity = phone, expect: Identity = tablet) =
        PeerFileSystem(id, Peer(expect.fingerprint, "Tablet"), ::addr)
    private fun refused(what: String, block: () -> Unit) {
        try { block() } catch (e: IOException) { return }
        fail("$what should have been refused")
    }
    private fun eventually(block: () -> Boolean) {
        repeat(100) { if (block()) return; Thread.sleep(20) }
        fail("timed out")
    }

    @Test fun bothSidesSeeTheSameCodeAndPair() {
        var code = ""
        val peer = pairWith(phone, addr(), "Phone") { _, c -> code = c; true }
        assertEquals(tablet.fingerprint, peer!!.fingerprint)
        assertTrue(code.matches(Regex("\\d{6}")))
        assertEquals(code, policy.code)
        eventually { policy.allowed[phone.fingerprint] == Access.FULL }
    }

    @Test fun eitherSideCanSayNo() {
        assertNull(pairWith(phone, addr(), "Phone") { _, _ -> false })
        policy.answer = false
        assertNull(pairWith(phone, addr(), "Phone") { _, _ -> true })
        Thread.sleep(100)
        assertTrue(policy.allowed.isEmpty())
    }

    @Test fun pairingNeedsTheScreenOpen() {
        policy.pairingOpen = false
        refused("pairing") { pairWith(phone, addr(), "Phone") { _, _ -> true } }
    }

    @Test fun relayInTheMiddleGetsDifferentCodes() {
        val relayPolicy = object : PeerPolicy by policy {
            var seen = ""
            override fun confirm(peer: Peer, code: String): Boolean { seen = code; return true }
            override fun paired(peer: Peer) {}
        }
        PeerServer(stranger, relayPolicy).use { relay ->
            relay.start()
            var victim = ""
            pairWith(phone, InetSocketAddress("127.0.0.1", relay.port), "Phone") { _, c -> victim = c; false }
            pairWith(stranger, addr(), "Phone") { _, _ -> true }
            assertNotEquals(victim, policy.code)
        }
    }

    @Test fun strangersAndImpostorsAreRefused() {
        refused("unpaired device") { fs(stranger).list("/") }
        policy.allowed[phone.fingerprint] = Access.FULL
        refused("wrong server key") { fs(phone, expect = stranger).list("/") }
    }

    @Test fun fullRoundTrip() {
        policy.allowed[phone.fingerprint] = Access.FULL
        fs().use { fs ->
            assertEquals(listOf("Storage"), fs.list("/").map { it.name })
            val data = ByteArray(3_000_001).also { Random(7).nextBytes(it) }
            fs.mkdir("/Storage/Ünï 日本")
            fs.write("/Storage/Ünï 日本/big.bin").use { it.write(data) }
            assertArrayEquals(data, fs.read("/Storage/Ünï 日本/big.bin").use { it.readBytes() })
            assertArrayEquals(data.copyOfRange(2_500_000, data.size), fs.read("/Storage/Ünï 日本/big.bin", 2_500_000).use { it.readBytes() })
            fs.read("/Storage/Ünï 日本/big.bin").use { it.read() }
            fs.setModified("/Storage/Ünï 日本/big.bin", 1_600_000_000_000)
            assertEquals(1_600_000_000_000, fs.stat("/Storage/Ünï 日本/big.bin")!!.modified)
            fs.rename("/Storage/Ünï 日本/big.bin", "/Storage/small.bin")
            fs.write("/Storage/empty").close()
            assertEquals(0L, fs.stat("/Storage/empty")!!.size)
            fs.delete("/Storage/Ünï 日本")
            assertNull(fs.stat("/Storage/Ünï 日本"))
            refused("missing file") { fs.read("/Storage/nope") }
            assertEquals(setOf("small.bin", "empty"), fs.list("/Storage").map { it.name }.toSet())
        }
    }

    @Test fun readOnlyMeansReadOnly() {
        policy.allowed[phone.fingerprint] = Access.READ
        File(root, "a").writeText("hi")
        val fs = fs()
        assertEquals("hi", fs.read("/Storage/a").use { it.readBytes().decodeToString() })
        refused("write") { fs.write("/Storage/b").close() }
        refused("overwrite") { fs.write("/Storage/a").close() }
        refused("mkdir") { fs.mkdir("/Storage/d") }
        refused("delete") { fs.delete("/Storage/a") }
        refused("rename") { fs.rename("/Storage/a", "/Storage/b") }
        refused("touch") { fs.setModified("/Storage/a", 1) }
        assertEquals("hi", File(root, "a").readText())
        assertEquals(1, root.list()!!.size)
    }

    @Test fun nothingOutsideSharedStorage() {
        policy.allowed[phone.fingerprint] = Access.FULL
        val outside = Files.createTempDirectory("private").toFile().also { File(it, "s").writeText("secret") }
        Files.createSymbolicLink(File(root, "link").toPath(), outside.toPath())
        val fs = fs()
        refused("dotdot") { fs.list("/Storage/../../etc") }
        refused("unknown root") { fs.list("/etc") }
        refused("symlink") { fs.read("/Storage/link/s") }
        refused("rename out") { fs.rename("/Storage/link/s", "/Storage/s") }
        refused("deleting a root") { fs.delete("/Storage") }
        assertTrue(File(outside, "s").exists())
    }

    @Test fun revokeStopsATransferAndLeavesNoHalfFile() {
        policy.allowed[phone.fingerprint] = Access.FULL
        val fs = fs()
        refused("write after revoke") {
            fs.write("/Storage/x").use { o ->
                o.write(ByteArray(500_000))
                policy.allowed.clear()
                repeat(200) { o.write(ByteArray(500_000)) }
            }
        }
        refused("list after revoke") { fs.list("/") }
        eventually { root.list()!!.isEmpty() }
    }
}
