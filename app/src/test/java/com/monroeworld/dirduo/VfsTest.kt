package com.monroeworld.dirduo

import com.monroeworld.dirduo.vfs.*
import org.junit.Assert.*
import org.junit.Test
import java.nio.file.Files

class VfsTest {
    @Test fun numbersSortAsNumbers() {
        val names = listOf("audio10", "audio2", "Audio1", "audio02b").sortedWith(::naturalCompare)
        assertEquals(listOf("Audio1", "audio2", "audio02b", "audio10"), names)
    }

    @Test fun hostileNamesAreRefused() {
        listOf("", ".", "..", "a/b", "..\\x", "a\u0000").forEach { assertFalse(it, isSafeName(it)) }
        listOf("a", "..a", ".hidden", "a b.txt").forEach { assertTrue(it, isSafeName(it)) }
    }

    @Test fun localRoundTrip() {
        val root = Files.createTempDirectory("dd").toString()
        val fs = LocalFileSystem()
        val f = joinPath(root, "a.txt")
        fs.write(f).use { it.write("hello world".toByteArray()) }
        assertEquals("world", fs.read(f, 6).use { it.readBytes().decodeToString() })
        fs.mkdir(joinPath(root, "sub"))
        assertEquals(listOf("sub", "a.txt"), fs.list(root).sortedWith(naturalOrder).map { it.name })
        fs.rename(f, joinPath(root, "b.txt"))
        assertNull(fs.stat(f))
        assertEquals(11L, fs.stat(joinPath(root, "b.txt"))!!.size)
    }
}

class RootTest {
    /** The same commands through plain sh, with names picked to break careless quoting. */
    @Test fun awkwardNamesThroughAShell() {
        val dir = Files.createTempDirectory("root").toString()
        val fs = RootFileSystem(listOf("sh", "-c"))
        for (n in listOf("a b", "it's", "\$(touch hacked)", "`x`;rm -rf y", "-rf", "*", ".dot", "a|b")) {
            val p = joinPath(dir, n)
            fs.write(p).use { it.write("data:$n".toByteArray()) }
            assertEquals("data:$n", fs.read(p).use { it.readBytes().decodeToString() })
            assertEquals("ta:$n", fs.read(p, 2).use { it.readBytes().decodeToString() })
            assertTrue(n, fs.list(dir).any { it.name == n && it.size == ("data:$n").length.toLong() })
            fs.rename(p, "$p 2"); fs.delete("$p 2"); assertNull(fs.stat(p))
        }
        fs.mkdir("$dir/sub"); assertTrue(fs.stat("$dir/sub")!!.isDir); fs.delete("$dir/sub")
        assertEquals(emptyList<Node>(), fs.list(dir))
        try { fs.list("$dir/none"); fail() } catch (e: java.io.IOException) { }
    }
}
