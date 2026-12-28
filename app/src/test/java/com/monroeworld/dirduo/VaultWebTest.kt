package com.monroeworld.dirduo

import com.monroeworld.dirduo.vault.*
import com.monroeworld.dirduo.web.WebServer
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.net.Socket
import java.nio.file.Files
import java.util.Random

class VaultWebTest {
    private val dir = Files.createTempDirectory("v").toFile()
    private fun refused(what: String, b: () -> Unit) { try { b() } catch (e: IOException) { return }; fail("$what should have been refused") }

    @Test fun vaultRoundTripAtEveryEdge() {
        val fs = VaultFileSystem(Vault.create(dir, "pass".toCharArray()))
        for (size in listOf(0, 1, 65535, 65536, 65537, 131072, 200_001)) {
            val data = ByteArray(size).also { Random(size.toLong()).nextBytes(it) }
            fs.write("/f$size").use { it.write(data) }
            assertEquals(size.toLong(), fs.stat("/f$size")!!.size)
            assertArrayEquals(data, fs.read("/f$size").use { it.readBytes() })
            for (o in listOf(1, 65536, size - 1).filter { it in 0..size }) assertArrayEquals(data.copyOfRange(o, size), fs.read("/f$size", o.toLong()).use { it.readBytes() })
        }
        fs.mkdir("/Private stuff"); fs.write("/Private stuff/letter é.txt").use { it.write("dear diary".toByteArray()) }
        fs.rename("/Private stuff", "/Moved"); assertEquals(listOf("letter é.txt"), fs.list("/Moved").map { it.name })
        assertTrue(dir.walk().none { it.name.contains("Moved") || it.name.contains("letter") || (it.isFile && it.readBytes().decodeToString().contains("dear")) })
    }

    @Test fun vaultPasswords() {
        VaultFileSystem(Vault.create(dir, "one".toCharArray())).write("/a").use { it.write(7) }
        refused("wrong password") { Vault.unlock(dir, "two".toCharArray()) }
        refused("second vault on top") { Vault.create(dir, "x".toCharArray()) }
        Vault.unlock(dir, "one".toCharArray()).changePassword("two".toCharArray())
        refused("old password") { Vault.unlock(dir, "one".toCharArray()) }
        assertEquals(7, VaultFileSystem(Vault.unlock(dir, "two".toCharArray())).read("/a").use { it.read() })
    }

    @Test fun vaultNoticesTampering() {
        val fs = VaultFileSystem(Vault.create(dir, "p".toCharArray()))
        fs.write("/a").use { it.write(ByteArray(150_000)) }
        val f = dir.listFiles()!!.single { it.name != "dirduo.vault" }; val good = f.readBytes(); val c = 65536 + 16
        fun read() = fs.read("/a").use { it.readBytes() }
        RandomAccessFile(f, "rw").use { it.seek(1000); it.write(good[1000] + 1) }; refused("flipped byte") { read() }
        f.writeBytes(good.copyOf(40 + c * 2)); refused("cut at a chunk edge") { read() }
        f.writeBytes(good.copyOf(40) + good.copyOfRange(40 + c, 40 + 2 * c) + good.copyOfRange(40, 40 + c) + good.copyOfRange(40 + 2 * c, good.size)); refused("swapped chunks") { read() }
    }

    private fun ask(s: WebServer, what: String, headers: String = "", body: ByteArray = ByteArray(0), host: String = "127.0.0.1:${s.port}"): String =
        Socket("127.0.0.1", s.port).use { k ->
            k.getOutputStream().apply { write("$what HTTP/1.1\r\nHost: $host\r\nContent-Length: ${body.size}\r\n$headers\r\n".toByteArray()); write(body); flush() }
            k.getInputStream().readBytes().decodeToString()
        }

    @Test fun webAccess() {
        File(dir, "a b.txt").writeText("hello"); File(dir, "\"><script>").writeText("x")
        val own = "X-DirDuo: 1\r\n"
        WebServer({ mapOf("SD" to dir) }, "<html>", "123456").use { s ->
            s.start()
            assertTrue(ask(s, "GET /list?path=").startsWith("HTTP/1.1 401"))
            assertTrue(ask(s, "GET /list?path=", "Cookie: dd=guess\r\n").startsWith("HTTP/1.1 401"))
            assertTrue(ask(s, "POST /login", own, "000000".toByteArray()).startsWith("HTTP/1.1 401"))
            val ok = ask(s, "POST /login", own, "123456".toByteArray())
            val c = "Cookie: " + Regex("dd=[0-9a-f]+").find(ok)!!.value + "\r\n"
            assertTrue(ask(s, "GET /list?path=%2FSD", c).contains("\"a b.txt\""))
            assertTrue(ask(s, "GET /file?path=%2FSD%2Fa+b.txt", c).endsWith("\r\n\r\nhello"))
            assertTrue(ask(s, "GET /file?path=%2FSD%2Fa%20b.txt", c + "Range: bytes=1-3\r\n").endsWith("\r\n\r\nell"))
            assertTrue(ask(s, "GET /file?path=%2FSD%2F..%2F..%2Fetc%2Fpasswd", c).startsWith("HTTP/1.1 400"))
            assertTrue(ask(s, "GET /list?path=", c, host = "evil.example:80").startsWith("HTTP/1.1 403"))
            assertTrue("no custom header, no change", ask(s, "POST /delete?path=%2FSD%2Fa+b.txt", c).startsWith("HTTP/1.1 403"))
            assertTrue(ask(s, "POST /upload?path=%2FSD%2Fnew.bin", c + own, "data".toByteArray()).contains("200 OK")); assertEquals("data", File(dir, "new.bin").readText())
            assertTrue(ask(s, "POST /upload?path=%2FSD%2Fnew.bin", c + own, "other".toByteArray()).startsWith("HTTP/1.1 409")); assertEquals("data", File(dir, "new.bin").readText())
            ask(s, "POST /delete?path=%2FSD%2Fnew.bin", c + own); assertFalse(File(dir, "new.bin").exists())
            assertTrue(ask(s, "POST /delete?path=%2FSD", c + own).startsWith("HTTP/1.1 400")); assertTrue(dir.exists())
            repeat(10) { ask(s, "POST /login", own, "999999".toByteArray()) }
            assertTrue("locked out even with the right PIN", ask(s, "POST /login", own, "123456".toByteArray()).startsWith("HTTP/1.1 429"))
        }
    }
}
