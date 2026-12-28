package com.monroeworld.dirduo.term

/** One character cell. Colors: -1 is the default, 0-255 the palette, or 0x1000000 plus RGB. */
data class Cell(val ch: String = " ", val fg: Int = -1, val bg: Int = -1, val bold: Boolean = false, val underline: Boolean = false)

/** The part of an xterm that shells, editors and htop rely on. Feed it bytes, read back [lines]. Not thread-safe. */
class TermScreen(cols: Int, rows: Int, private val reply: (String) -> Unit = {}) {
    var cols = cols; private set
    var rows = rows; private set
    private val blank = Cell()
    private var pen = Cell()
    private var grid = Array(rows) { Array(cols) { blank } }
    private var saved: Array<Array<Cell>>? = null
    val history = ArrayDeque<Array<Cell>>()
    var cx = 0; private set
    var cy = 0; private set
    var cursorShown = true; private set
    var appKeys = false; private set
    private var keepX = 0; private var keepY = 0
    private var altX = 0; private var altY = 0
    private var top = 0; private var bottom = rows - 1
    private var wrapNext = false
    private var lineDrawing = false

    val lines: List<Array<Cell>> get() = grid.map { it.copyOf() }
    fun text() = grid.joinToString("\n") { r -> r.joinToString("") { it.ch }.trimEnd() }.trimEnd()

    // --- bytes to characters, across chunk boundaries
    private var need = 0; private var code = 0
    fun feed(b: ByteArray, n: Int = b.size) {
        for (i in 0 until n) {
            val v = b[i].toInt() and 0xff
            if (need > 0) {
                if (v and 0xc0 == 0x80) { code = code shl 6 or (v and 0x3f); if (--need == 0) take(code); continue }
                need = 0; take(0xfffd)
            }
            when {
                v < 0x80 -> take(v)
                v in 0xc2..0xdf -> { need = 1; code = v and 0x1f }
                v in 0xe0..0xef -> { need = 2; code = v and 0x0f }
                v in 0xf0..0xf4 -> { need = 3; code = v and 0x07 }
                else -> take(0xfffd)
            }
        }
    }

    private enum class S { GROUND, ESC, CSI, OSC, OSC_ESC, CHARSET }
    private var state = S.GROUND
    private val args = StringBuilder()

    private fun take(c: Int) {
        when (state) {
            S.OSC -> { if (c == 7) state = S.GROUND else if (c == 27) state = S.OSC_ESC; return }
            S.OSC_ESC -> { state = if (c == '\\'.code) S.GROUND else S.OSC; return }
            else -> {}
        }
        if (c < 32) { control(c); return }
        when (state) {
            S.GROUND -> if (c != 127 && c !in 0x80..0x9f) put(c)
            S.ESC -> esc(c.toChar())
            S.CHARSET -> { lineDrawing = c == '0'.code; state = S.GROUND }
            S.CSI -> if (c in 0x40..0x7e) { state = S.GROUND; csi(c.toChar(), args.toString()) } else if (args.length < 256) args.append(c.toChar())
            else -> {}
        }
    }

    private fun control(c: Int) {
        when (c) {
            27 -> { state = S.ESC; args.clear() }
            13 -> { cx = 0; wrapNext = false }
            10, 11, 12 -> down()
            8 -> { if (cx > 0) cx--; wrapNext = false }
            9 -> cx = minOf(cols - 1, (cx / 8 + 1) * 8)
            24, 26 -> state = S.GROUND
        }
    }

    private fun put(c: Int) {
        val type = Character.getType(c)
        if (type == Character.NON_SPACING_MARK.toInt() || type == Character.ENCLOSING_MARK.toInt() || c == 0x200d || c in 0xfe00..0xfe0f) {
            val x = if (wrapNext) cx else cx - 1
            if (x >= 0) grid[cy][x] = grid[cy][x].let { if (it.ch.length < 16) it.copy(ch = it.ch + String(Character.toChars(c))) else it }
            return
        }
        val wide = isWide(c)
        if (wrapNext || (wide && cx == cols - 1)) { cx = 0; wrapNext = false; down() }
        val s = if (lineDrawing && c in 0x60..0x7e) "◆▒␉␌␍␊°±␤␋┘┐┌└┼⎺⎻─⎼⎽├┤┴┬│≤≥π≠£·"[c - 0x60].toString() else String(Character.toChars(c))
        grid[cy][cx] = pen.copy(ch = s)
        // The second half of a wide character holds nothing, so columns stay lined up.
        if (wide && cx + 1 < cols) { cx++; grid[cy][cx] = pen.copy(ch = "") }
        if (cx == cols - 1) wrapNext = true else cx++
    }

    private fun isWide(c: Int) = c in 0x1100..0x115f || c in 0x2e80..0x303e || c in 0x3041..0xa4cf || c in 0xac00..0xd7a3 || c in 0xf900..0xfaff ||
        c in 0xfe30..0xfe6f || c in 0xff00..0xff60 || c in 0xffe0..0xffe6 || c in 0x1f300..0x1f64f || c in 0x1f900..0x1f9ff || c in 0x20000..0x3fffd

    private fun down() { if (cy == bottom) scrollUp(1) else if (cy < rows - 1) cy++ }
    private fun row() = Array(cols) { pen.copy(ch = " ", bold = false, underline = false, fg = -1) }

    private fun scrollUp(n: Int) = repeat(minOf(n, bottom - top + 1)) {
        if (top == 0 && saved == null) { history.addLast(grid[0]); if (history.size > 3000) history.removeFirst() }
        for (y in top until bottom) grid[y] = grid[y + 1]
        grid[bottom] = row()
    }
    private fun scrollDown(n: Int) = repeat(minOf(n, bottom - top + 1)) { for (y in bottom downTo top + 1) grid[y] = grid[y - 1]; grid[top] = row() }

    private fun esc(c: Char) {
        state = S.GROUND
        when (c) {
            '[' -> state = S.CSI
            ']', 'P', '^', '_' -> state = S.OSC
            '(', ')' -> state = S.CHARSET
            '7' -> { keepX = cx; keepY = cy }
            '8' -> { cx = minOf(keepX, cols - 1); cy = minOf(keepY, rows - 1); wrapNext = false }
            'D' -> down()
            'E' -> { cx = 0; down() }
            'M' -> if (cy == top) scrollDown(1) else if (cy > 0) cy--
            'c' -> { pen = blank; clear(0, rows); cx = 0; cy = 0; top = 0; bottom = rows - 1; saved = null; appKeys = false; cursorShown = true }
        }
    }

    private fun clear(from: Int, to: Int) { for (y in from until to) grid[y] = row() }
    private fun wipe(y: Int, from: Int, to: Int) { val r = row(); for (x in maxOf(from, 0) until minOf(to, cols)) grid[y][x] = r[x] }

    private fun csi(c: Char, raw: String) {
        val p = raw.trimStart('?', '>', '=', '<').split(';').map { it.substringBefore(':').toIntOrNull() ?: 0 }
        val n = (p.getOrElse(0) { 0 }).coerceIn(1, 10_000)
        if (raw.startsWith("?")) { if (c == 'h' || c == 'l') p.forEach { mode(it, c == 'h') }; return }
        if (raw.startsWith(">") || raw.startsWith("=") || raw.startsWith("<")) return
        if (c != 'm') wrapNext = false
        when (c) {
            'A' -> cy = maxOf(if (cy >= top) top else 0, cy - n)
            'B', 'e' -> cy = minOf(if (cy <= bottom) bottom else rows - 1, cy + n)
            'C', 'a' -> cx = minOf(cols - 1, cx + n)
            'D' -> cx = maxOf(0, cx - n)
            'E' -> { cx = 0; cy = minOf(rows - 1, cy + n) }
            'F' -> { cx = 0; cy = maxOf(0, cy - n) }
            'G', '`' -> cx = minOf(cols, n) - 1
            'd' -> cy = minOf(rows, n) - 1
            'H', 'f' -> { cy = minOf(rows, n) - 1; cx = p.getOrElse(1) { 1 }.coerceIn(1, cols) - 1 }
            'J' -> when (p[0]) { 0 -> { wipe(cy, cx, cols); clear(cy + 1, rows) }; 1 -> { clear(0, cy); wipe(cy, 0, cx + 1) }; 2 -> clear(0, rows); 3 -> history.clear() }
            'K' -> when (p[0]) { 0 -> wipe(cy, cx, cols); 1 -> wipe(cy, 0, cx + 1); 2 -> wipe(cy, 0, cols) }
            'X' -> wipe(cy, cx, cx + n)
            'P' -> { val r = grid[cy]; for (x in cx until cols) r[x] = if (x + n < cols) r[x + n] else blank }
            '@' -> { val r = grid[cy]; for (x in cols - 1 downTo cx) r[x] = if (x - n >= cx) r[x - n] else blank }
            'L' -> if (cy in top..bottom) { val t = top; top = cy; scrollDown(n); top = t }
            'M' -> if (cy in top..bottom) { repeat(minOf(n, bottom - cy + 1)) { for (y in cy until bottom) grid[y] = grid[y + 1]; grid[bottom] = row() } }
            'S' -> scrollUp(n)
            'T' -> scrollDown(n)
            'r' -> { val a = n - 1; val b = p.getOrElse(1) { 0 }.let { if (it == 0) rows else it }.coerceAtMost(rows) - 1; if (a < b) { top = a; bottom = b; cx = 0; cy = 0 } }
            's' -> { keepX = cx; keepY = cy }
            'u' -> { cx = minOf(keepX, cols - 1); cy = minOf(keepY, rows - 1) }
            'm' -> style(p)
            'n' -> if (p[0] == 6) reply("\u001b[${cy + 1};${cx + 1}R") else if (p[0] == 5) reply("\u001b[0n")
            'c' -> reply("\u001b[?1;2c")
        }
    }

    private fun mode(m: Int, on: Boolean) {
        when (m) {
            1 -> appKeys = on
            25 -> cursorShown = on
            47, 1047, 1049 -> {
                val old = saved
                if (on && old == null) {
                    saved = grid; altX = cx; altY = cy
                    grid = Array(rows) { row() }
                } else if (!on && old != null) {
                    grid = old; saved = null
                    cx = minOf(altX, cols - 1); cy = minOf(altY, rows - 1); top = 0; bottom = rows - 1
                }
            }
        }
    }

    private fun style(p: List<Int>) {
        var i = 0
        while (i < p.size) {
            when (val v = p[i]) {
                0 -> pen = blank
                1 -> pen = pen.copy(bold = true)
                4 -> pen = pen.copy(underline = true)
                7 -> pen = pen.copy(fg = if (pen.bg == -1) 0 else pen.bg, bg = if (pen.fg == -1) 7 else pen.fg)
                22 -> pen = pen.copy(bold = false)
                24 -> pen = pen.copy(underline = false)
                27 -> pen = pen.copy(fg = -1, bg = -1)
                in 30..37 -> pen = pen.copy(fg = v - 30)
                39 -> pen = pen.copy(fg = -1)
                in 40..47 -> pen = pen.copy(bg = v - 40)
                49 -> pen = pen.copy(bg = -1)
                in 90..97 -> pen = pen.copy(fg = v - 82)
                in 100..107 -> pen = pen.copy(bg = v - 92)
                38, 48 -> {
                    val c = if (p.getOrNull(i + 1) == 5 && i + 2 < p.size) { i += 2; p[i] and 0xff }
                    else if (p.getOrNull(i + 1) == 2 && i + 4 < p.size) { i += 4; 0x1000000 or ((p[i - 2] and 0xff) shl 16) or ((p[i - 1] and 0xff) shl 8) or (p[i] and 0xff) } else return
                    pen = if (v == 38) pen.copy(fg = c) else pen.copy(bg = c)
                }
            }
            i++
        }
    }

    fun resize(c: Int, r: Int) {
        if (c == cols && r == rows || c < 2 || r < 2) return
        fun fit(g: Array<Array<Cell>>, drop: Int) = Array(r) { y -> Array(c) { x -> g.getOrNull(y + drop)?.getOrNull(x) ?: blank } }
        val drop = maxOf(0, cy - r + 1)
        if (saved == null) for (y in 0 until drop) history.addLast(grid[y])
        grid = fit(grid, drop); saved = saved?.let { fit(it, maxOf(0, altY - r + 1)) }
        cols = c; rows = r; cx = minOf(cx, c - 1); cy = minOf(cy - drop, r - 1); top = 0; bottom = r - 1; wrapNext = false
    }
}

private val base16 = intArrayOf(0x2b3646, 0xff7b72, 0x5fd39a, 0xf0b45c, 0x6ea8ff, 0xd28cf5, 0x4fd0dc, 0xd5dbe4, 0x6b788b, 0xffa198, 0x8ae9b8, 0xffd088, 0x9cc4ff, 0xe5b3ff, 0x86e6ee, 0xffffff)

private fun cube(k: Int) = if (k == 0) 0 else 55 + 40 * k

fun termColor(c: Int): Int = when {
    c >= 0x1000000 -> c and 0xffffff
    c < 16 -> base16[c.coerceAtLeast(0)]
    c < 232 -> (cube((c - 16) / 36) shl 16) or (cube((c - 16) / 6 % 6) shl 8) or cube((c - 16) % 6)
    else -> { val g = 8 + 10 * (c - 232); (g shl 16) or (g shl 8) or g }
}
