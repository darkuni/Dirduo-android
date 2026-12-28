package com.monroeworld.dirduo

import com.monroeworld.dirduo.vfs.*
import com.monroeworld.dirduo.view.*
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.nio.file.Files

class ContentTest {
    private val dir = Files.createTempDirectory("c").toFile()
    private val fs = LocalFileSystem()
    @Test fun binaryIsNotText() { assertNull(decodeText(byteArrayOf(1, 0, 2))); assertNull(decodeText(byteArrayOf(-1, -2))); assertEquals("é", decodeText("é".toByteArray())) }
    @Test fun savingReplacesAndLeavesNothingBehind() {
        val f = File(dir, "a.txt").apply { writeText("old") }
        saveText(fs, fs.stat(f.path)!!, "new words"); assertEquals("new words", f.readText()); assertEquals(listOf("a.txt"), dir.list()!!.toList())
    }
    @Test fun searchAndSizes() {
        File(dir, "x/y").mkdirs(); File(dir, "x/y/IMG_1.JPG").writeBytes(ByteArray(900)); File(dir, "b.txt").writeText("hi")
        val hits = mutableListOf<String>(); searchTree(fs, dir.path, nameMatcher("*.jpg"), { false }) { hits += it.name }
        assertEquals(listOf("IMG_1.JPG"), hits); assertTrue(nameMatcher("a.c")("xa.cy")); assertFalse(nameMatcher("a.?")("abc"))
        val m = measureFolder(fs, dir.path) { false }; assertEquals("x", m[0].node.name); assertEquals(900L, m[0].bytes)
    }
    @Test fun hex() = assertEquals("00000010  41 00 7F                 A..", hexLine(16, byteArrayOf(65, 0, 127), 0, 3))
}
