package com.monroeworld.dirduo

import com.monroeworld.dirduo.jobs.*
import com.monroeworld.dirduo.net.*
import com.monroeworld.dirduo.vfs.*
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.util.Random

/** Against real servers, started by scripts/test-servers.sh. Skipped where those aren't running. */
class ServersTest {
    @Before fun onlyWithServers() = assumeTrue(System.getenv("DIRDUO_SERVERS") == "1")
    private fun refused(what: String, b: () -> Unit) { try { b() } catch (e: IOException) { return }; fail("$what should have been refused") }
    private fun server(k: Kind, port: Int, folder: String = "", pass: String = "dirduo-pass", pin: String? = null) =
        Server(kind = k, host = "127.0.0.1", port = port, user = "dduser", password = pass, folder = folder, tls = false, pin = pin)
    private object Quiet : JobHost {
        override fun checkpoint() {}
        override fun progress(p: Progress) {}
        override fun clash(incoming: Node, existing: Node) = ClashAnswer(Clash.REPLACE, true)
    }

    private fun drill(fs: FileSystem) = fs.use {
        val top = "/t${System.nanoTime()}"
        fs.mkdir(top)
        val data = ByteArray(1_500_003).also { Random(3).nextBytes(it) }
        for (n in listOf("plain.bin", "two words.bin", "café 日本.bin", "100% #1 [a].bin")) {
            val p = "$top/$n"
            fs.write(p).use { it.write(data) }
            assertEquals(n, data.size.toLong(), fs.stat(p)?.size)
            assertArrayEquals(n, data, fs.read(p).use { it.readBytes() })
            assertArrayEquals("$n from the middle", data.copyOfRange(1_000_000, data.size), fs.read(p, 1_000_000).use { it.readBytes() })
            fs.read(p).use { it.read() }
            assertTrue(n, fs.list(top).any { it.name == n && it.size == data.size.toLong() && !it.isDir })
            fs.delete(p); assertNull(n, fs.stat(p))
        }
        fs.write("$top/a").use { it.write(1) }; fs.write("$top/b").use { it.write(2) }
        refused("rename over a file") { fs.rename("$top/a", "$top/b") }
        fs.rename("$top/a", "$top/c"); assertEquals(1, fs.read("$top/c").use { it.read() })
        refused("missing file") { fs.read("$top/none").use { it.read() } }
        fs.mkdir("$top/full"); fs.write("$top/full/x").use { it.write(9) }
        refused("deleting a full folder") { fs.delete("$top/full") }
        assertEquals(9, fs.read("$top/full/x").use { it.read() })

        val here = Files.createTempDirectory("s").toFile(); val local = LocalFileSystem()
        File(here, "tree/deep").mkdirs(); File(here, "tree/deep/f.txt").writeText("over the wire")
        val up = Transfer(Quiet); up.copy(local, listOf(local.stat("$here/tree")!!), fs, top, false); assertEquals(emptyList<Failure>(), up.failures)
        File(here, "tree/deep/f.txt").writeText("second version")
        val again = Transfer(Quiet); again.copy(local, listOf(local.stat("$here/tree")!!), fs, top, false); assertEquals(emptyList<Failure>(), again.failures)
        val back = File(here, "back").apply { mkdir() }
        val down = Transfer(Quiet); down.copy(fs, listOf(fs.stat("$top/tree")!!), local, back.path, true); assertEquals(emptyList<Failure>(), down.failures)
        assertEquals("second version", File(back, "tree/deep/f.txt").readText()); assertNull(fs.stat("$top/tree"))
        val wipe = Transfer(Quiet); wipe.delete(fs, listOf(fs.stat(top)!!)); assertEquals(emptyList<Failure>(), wipe.failures)
        assertNull(fs.stat(top))
    }

    @Test fun smb() { drill(server(Kind.SMB, 4450, "share").open {}); refused("share list on another port") { server(Kind.SMB, 4450).open {}.use { it.list("/") } }
        assertTrue(server(Kind.SMB, 445).open {}.use { f -> f.list("/").any { it.name == "share" } }) }
    @Test fun smbWrongPassword() = try { server(Kind.SMB, 4450, "share", "nope").open {}.use { it.list("/") }; fail() } catch (e: jcifs.smb.SmbAuthException) { }
    @Test fun ftp() = drill(server(Kind.FTP, 2121).open {})
    @Test fun ftps() { var pin: String? = null; drill(server(Kind.FTPS, 2122).open { pin = it }); assertNotNull(pin); server(Kind.FTPS, 2122, pin = pin).open {}.use { it.list("/") }
        refused("changed certificate") { server(Kind.FTPS, 2122, pin = "0".repeat(64)).open {}.use { it.list("/") } } }
    @Test fun webdav() = drill(server(Kind.WEBDAV, 8088).open {})
    @Test fun sftp() { var pin: String? = null; drill(server(Kind.SFTP, 22, "home/dduser").open { pin = it }); assertNotNull(pin)
        refused("changed host key") { server(Kind.SFTP, 22, pin = "0".repeat(64)).open {}.use { it.list("/") } }
        refused("wrong password") { server(Kind.SFTP, 22, pass = "nope").open {}.use { it.list("/") } } }
    @Test fun shell() {
        val l = SshLink(server(Kind.SFTP, 22)) {}
        try {
            val s = com.monroeworld.dirduo.term.TermScreen(80, 24); val c = l.shell(80, 24); val i = c.inputStream; val o = c.outputStream
            c.connect(10_000); o.write("echo \$((40+2))-ok; tput cols\r".toByteArray()); o.flush()
            val b = ByteArray(4096); val end = System.nanoTime() + 10_000_000_000
            while (System.nanoTime() < end && !(s.text().contains("42-ok") && s.text().contains("\n80"))) if (i.available() > 0) s.feed(b, i.read(b)) else Thread.sleep(50)
            assertTrue(s.text(), s.text().contains("42-ok") && s.text().contains("\n80"))
        } finally { l.close() }
    }
}
