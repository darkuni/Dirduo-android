package com.monroeworld.dirduo

import com.monroeworld.dirduo.archive.ArchiveFileSystem
import com.monroeworld.dirduo.net.parseDav
import org.apache.commons.compress.archivers.sevenz.SevenZOutputFile
import org.apache.commons.compress.archivers.tar.TarArchiveEntry
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.util.zip.GZIPOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class ArchiveTest {
    private val dir = Files.createTempDirectory("ar").toFile()
    private val names = listOf("top.txt", "a/b/deep.txt", "../../evil.txt", "/abs.txt", "x\\win.txt")

    private fun check(f: File) = ArchiveFileSystem(f).use { fs ->
        assertEquals(setOf("top.txt", "a", "abs.txt", "x"), fs.list("/").map { it.name }.toSet())
        assertTrue(fs.stat("/a/b")!!.isDir)
        assertEquals("a/b/deep.txt", fs.read("/a/b/deep.txt").use { it.readBytes().decodeToString() })
        assertEquals("deep.txt", fs.read("/a/b/deep.txt", 4).use { it.readBytes().decodeToString() })
        assertNull(fs.stat("/evil.txt"))
        try { fs.delete("/top.txt"); fail() } catch (e: IOException) { }
    }

    @Test fun zip() = check(File(dir, "t.zip").also { f -> ZipOutputStream(f.outputStream()).use { z -> names.forEach { z.putNextEntry(ZipEntry(it)); z.write(it.toByteArray()) } } })
    @Test fun sevenZ() = check(File(dir, "t.7z").also { f -> SevenZOutputFile(f).use { z -> names.forEach { n ->
        z.putArchiveEntry(z.createArchiveEntry(f, n).apply { size = n.length.toLong() }); z.write(n.toByteArray()); z.closeArchiveEntry() } } })
    @Test fun tarGz() = check(File(dir, "t.tar.gz").also { f -> TarArchiveOutputStream(GZIPOutputStream(f.outputStream())).use { z -> names.forEach { n ->
        z.putArchiveEntry(TarArchiveEntry(n, true).apply { size = n.length.toLong() }); z.write(n.toByteArray()); z.closeArchiveEntry() } } })

    @Test fun davReply() {
        val xml = """<?xml version="1.0"?><D:multistatus xmlns:D="DAV:"><D:response><D:href>/dav/My%20Files/</D:href><D:propstat><D:prop><D:resourcetype><D:collection/></D:resourcetype></D:prop></D:propstat></D:response>
<D:response><D:href>/dav/My%20Files/caf%C3%A9.txt</D:href><D:propstat><D:prop><D:resourcetype/><D:getcontentlength>12</D:getcontentlength><D:getlastmodified>Tue, 01 Dec 2026 10:00:00 GMT</D:getlastmodified></D:prop></D:propstat></D:response></D:multistatus>"""
        val l = parseDav(xml.byteInputStream(), "/My Files")
        assertEquals("/My Files/café.txt", l[1].second.path); assertEquals(12L, l[1].second.size); assertTrue(l[1].second.modified > 0); assertTrue(l[0].second.isDir)
        try { parseDav("""<!DOCTYPE x [<!ENTITY e SYSTEM "file:///etc/passwd">]><x>&e;</x>""".byteInputStream(), "/"); fail() } catch (e: IOException) { }
    }
}
