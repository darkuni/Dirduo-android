package com.monroeworld.dirduo

import com.monroeworld.dirduo.jobs.*
import com.monroeworld.dirduo.vfs.*
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.nio.file.Files
import java.util.concurrent.CancellationException

class JobsTest {
    lateinit var a: File
    lateinit var b: File
    val fs = LocalFileSystem()

    class Host(val answer: ClashAnswer = ClashAnswer(Clash.SKIP, false), val stopAfter: Int = Int.MAX_VALUE) : JobHost {
        var asked = 0; var ticks = 0; var last = Progress()
        override fun checkpoint() { if (++ticks > stopAfter) throw CancellationException() }
        override fun progress(p: Progress) { last = p }
        override fun clash(incoming: Node, existing: Node) = answer.also { asked++ }
    }

    @Before fun up() {
        a = Files.createTempDirectory("a").toFile(); b = Files.createTempDirectory("b").toFile()
        File(a, "d/e").mkdirs(); File(a, "d/1.txt").writeText("one"); File(a, "d/e/2.txt").writeText("two!")
    }
    private fun n(f: File) = fs.stat(f.path)!!
    private fun names(f: File) = f.walk().filter { it != f }.map { it.relativeTo(f).path }.sorted().toList()

    @Test fun copiesATree() {
        val h = Host(); val t = Transfer(h)
        t.copy(fs, listOf(n(File(a, "d"))), fs, b.path, false)
        assertEquals(listOf("d", "d/1.txt", "d/e", "d/e/2.txt"), names(b))
        assertEquals(Progress("2.txt", 2, 2, 7, 7).copy(current = h.last.current), h.last)
        assertTrue(t.failures.isEmpty()); assertTrue(File(a, "d/1.txt").exists())
    }

    @Test fun mergeMoveKeepsWhatWasSkipped() {
        File(b, "d").mkdir(); File(b, "d/1.txt").writeText("old")
        Transfer(Host()).copy(fs, listOf(n(File(a, "d"))), fs, b.path, true)
        assertEquals("old", File(b, "d/1.txt").readText())
        assertEquals("the skipped original must survive a move", listOf("d", "d/1.txt"), names(a))
        assertEquals("two!", File(b, "d/e/2.txt").readText())
    }

    @Test fun clashChoices() {
        val src = File(a, "f.txt").apply { writeText("new"); setLastModified(1_000_000_000_000) }
        val dst = File(b, "f.txt").apply { writeText("old"); setLastModified(1_500_000_000_000) }
        Transfer(Host(ClashAnswer(Clash.REPLACE_IF_NEWER, false))).copy(fs, listOf(n(src)), fs, b.path, false)
        assertEquals("old", dst.readText())
        Transfer(Host(ClashAnswer(Clash.KEEP_BOTH, false))).copy(fs, listOf(n(src)), fs, b.path, false)
        assertEquals("new", File(b, "f (2).txt").readText())
        Transfer(Host(ClashAnswer(Clash.REPLACE, false))).copy(fs, listOf(n(src)), fs, b.path, false)
        assertEquals("new", dst.readText())
        assertEquals(listOf("f (2).txt", "f.txt"), names(b))
    }

    @Test fun answerForAllAsksOnce() {
        File(b, "d/e").mkdirs(); File(b, "d/1.txt").writeText("x"); File(b, "d/e/2.txt").writeText("x")
        val h = Host(ClashAnswer(Clash.REPLACE, true))
        Transfer(h).copy(fs, listOf(n(File(a, "d"))), fs, b.path, false)
        assertEquals(1, h.asked); assertEquals("two!", File(b, "d/e/2.txt").readText())
    }

    @Test fun copyingOntoItselfMakesASecondCopy() {
        val f = File(a, "f.txt").apply { writeText("precious") }
        Transfer(Host(ClashAnswer(Clash.REPLACE, true))).copy(fs, listOf(n(f)), fs, a.path, false)
        assertEquals("precious", f.readText()); assertEquals("precious", File(a, "f (2).txt").readText())
    }

    @Test fun folderIntoItselfIsRefused() {
        val t = Transfer(Host()); t.copy(fs, listOf(n(File(a, "d"))), fs, File(a, "d/e").path, true)
        assertEquals(1, t.failures.size); assertEquals(listOf("d", "d/1.txt", "d/e", "d/e/2.txt"), names(a))
    }

    @Test fun brokenReplacePutsTheOldFileBack() {
        val dying = object : FileSystem by fs {
            override val id = "dying"
            override fun read(path: String, offset: Long) = object : InputStream() {
                var left = 10
                override fun read() = if (left-- > 0) 1 else throw IOException("cable pulled")
                override fun read(b: ByteArray, o: Int, l: Int): Int { b[o] = read().toByte(); return 1 }
            }
        }
        val src = File(a, "f.txt").apply { writeText("new content") }
        File(b, "f.txt").writeText("old")
        val t = Transfer(Host(ClashAnswer(Clash.REPLACE, true)))
        t.copy(dying, listOf(n(src)), fs, b.path, true)
        assertEquals("cable pulled", t.failures.single().reason)
        assertEquals("old", File(b, "f.txt").readText()); assertEquals(listOf("f.txt"), names(b)); assertTrue(src.exists())
    }

    @Test fun cancelLeavesNoHalfFile() {
        val src = File(a, "big").apply { writeBytes(ByteArray(3_000_000)) }
        try {
            Transfer(Host(stopAfter = 5)).copy(fs, listOf(n(src)), fs, b.path, false); fail()
        } catch (e: CancellationException) { }
        assertTrue(names(b).isEmpty())
    }

    @Test fun deleteDoesNotFollowLinks() {
        val keep = File(b, "keep.txt").apply { writeText("k") }
        Files.createSymbolicLink(File(a, "d/link").toPath(), b.toPath())
        Transfer(Host()).delete(fs, listOf(n(File(a, "d"))))
        assertTrue(names(a).isEmpty()); assertTrue(keep.exists())
    }

    @Test fun zipsATreeAndCleansUpWhenItFails() {
        Transfer(Host()).zip(fs, listOf(n(File(a, "d"))), fs, File(b, "o.zip").path)
        java.util.zip.ZipFile(File(b, "o.zip")).use { z -> assertEquals(listOf("d/", "d/1.txt", "d/e/", "d/e/2.txt"), z.entries().asSequence().map { it.name }.sorted().toList()); assertEquals("two!", z.getInputStream(z.getEntry("d/e/2.txt")).readBytes().decodeToString()) }
        try { Transfer(Host(stopAfter = 5)).zip(fs, listOf(n(File(a, "d"))), fs, File(b, "x.zip").path); fail() } catch (e: CancellationException) { }
        assertFalse(File(b, "x.zip").exists())
    }

    @Test fun batchRename() {
        File(a, "x.jpg").writeText("x"); File(a, "y.jpg").writeText("y"); File(a, "z.txt").writeText("z")
        val items = listOf(n(File(a, "x.jpg")), n(File(a, "y.jpg")))
        val taken = a.list()!!.toSet()
        assertEquals(listOf("trip-007.jpg", "trip-008.jpg"), planRename(items, taken, RenameRule("trip-{n:3}", start = 7)).map { it.to })
        assertTrue(planRename(items, taken, RenameRule("same")).all { it.problem != null })
        assertEquals("Already in this folder", planRename(items.take(1), taken, RenameRule(find = "x", replace = "Y"))[0].problem)
        assertNotNull(planRename(items, taken, RenameRule("a/{name}"))[0].problem)
        applyRename(fs, listOf(RenamePlan(items[0], "y.jpg", null), RenamePlan(items[1], "x.jpg", null)))
        assertEquals("y", File(a, "x.jpg").readText()); assertEquals("x", File(a, "y.jpg").readText())
    }
}
