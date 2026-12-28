package com.monroeworld.dirduo

import com.monroeworld.dirduo.term.*
import org.junit.Assert.*
import org.junit.Test

class TermTest {
    private val said = StringBuilder()
    private fun t(c: Int = 10, r: Int = 4) = TermScreen(c, r) { said.append(it) }
    private fun TermScreen.say(s: String) = apply { feed(s.toByteArray()) }

    @Test fun wrapsAndScrolls() { val s = t().say("0123456789ab\r\nc\r\nd\r\ne"); assertEquals("ab\nc\nd\ne", s.text()); assertEquals("0123456789", s.history.single().joinToString("") { it.ch }) }
    @Test fun lastColumnWaitsBeforeWrapping() { val s = t().say("0123456789\r\nx"); assertEquals("0123456789\nx", s.text()) }
    @Test fun movesAndErases() { assertEquals("ab\n  X", t().say("abcdef\u001b[3D\u001b[4D\u001b[2C\u001b[1;3H\u001b[K\u001b[2;3HX").text()) }
    @Test fun splitUtf8AndEscapes() { val s = t(); "é\u001b[31mz日".toByteArray().forEach { s.feed(byteArrayOf(it)) }; assertEquals("éz日", s.text()); assertEquals(1, s.lines[0][1].fg); assertEquals(4, s.cx) }
    @Test fun colors() { val s = t().say("\u001b[1;38;5;196;48;2;1;2;3mA\u001b[0mB"); s.lines[0].let { assertEquals(196, it[0].fg); assertEquals(0x1010203, it[0].bg); assertTrue(it[0].bold); assertEquals(Cell("B"), it[1]) }; assertEquals(0xff0000, termColor(196)) }
    @Test fun editorScreenGivesTheShellBack() { val s = t().say("shell\u001b[?1049h\u001b[2J\u001b[Hvim"); assertEquals("vim", s.text()); s.say("\u001b[?1049l!"); assertEquals("shell!", s.text()) }
    @Test fun scrollRegion() { assertEquals("top\nb\nc\nend", t().say("top\u001b[4;1Hend\u001b[2;3r\u001b[2;1Ha\r\nb\r\nc").text()) }
    @Test fun answersAndIgnoresTitles() { val s = t().say("\u001b]0;evil title\u0007ok\u001b[6n"); assertEquals("ok", s.text()); assertEquals("\u001b[1;3R", said.toString()) }
    @Test fun resizeKeepsTheCursorLine() { val s = t().say("1\r\n2\r\n3\r\n4"); s.resize(6, 2); assertEquals("3\n4", s.text()); s.say("!"); assertEquals("3\n4!", s.text()) }
    @Test fun nonsenseDoesNotCrash() { val r = java.util.Random(1); repeat(300) { val s = t(2 + r.nextInt(8), 2 + r.nextInt(5)); repeat(20) { s.feed(ByteArray(50) { val k = r.nextInt(5); (if (k == 0) 27 else if (k == 1) '['.code else 32 + r.nextInt(200)).toByte() }); s.resize(2 + r.nextInt(9), 2 + r.nextInt(6)) } } }
}
