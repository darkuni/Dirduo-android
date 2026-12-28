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
