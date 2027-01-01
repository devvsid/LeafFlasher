package com.sid_imp.leaf.terminal

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.nio.ByteBuffer
import java.nio.CharBuffer
import java.nio.charset.CodingErrorAction

/**
 * Pure-Kotlin VT100 / xterm-256color terminal emulator supporting:
 * - Primary + alternate screen buffers (nano, vi, top, htop, less)
 * - Scrollback buffer (2000 lines)
 * - Full CSI cursor movement, erase, insert/delete, scroll regions (DECSTBM)
 * - SGR attributes: bold, dim, italic, underline, reverse, strikethrough
 * - 16-color, 256-color (38;5;n / 48;5;n), and 24-bit truecolor (38;2;r;g;b / 48;2;r;g;b)
 * - UTF-8 streaming decode across arbitrary USB chunk boundaries
 * - Device replies (DSR cursor position 6n, DA device attributes)
 */
class Vt100Terminal(
    initialCols: Int = 80,
    initialRows: Int = 24,
    private val maxScrollback: Int = 2000,
    private val onSendReply: ((ByteArray) -> Unit)? = null
) {
    data class Cell(
        val ch: Char = ' ',
        val fg: Int = DEFAULT_FG,
        val bg: Int = DEFAULT_BG,
        val attrs: Int = 0
    )

    companion object {
        const val DEFAULT_FG = 0xFFE6EDF3.toInt()
        const val DEFAULT_BG = 0x00000000 // transparent over terminal surface
        const val ATTR_BOLD = 1 shl 0
        const val ATTR_DIM = 1 shl 1
        const val ATTR_ITALIC = 1 shl 2
        const val ATTR_UNDERLINE = 1 shl 3
        const val ATTR_REVERSE = 1 shl 4
        const val ATTR_STRIKE = 1 shl 5

        private val ANSI_16 = intArrayOf(
            0xFF1E242B.toInt(), 0xFFFF6B6B.toInt(), 0xFF3DDC84.toInt(), 0xFFFFD166.toInt(),
            0xFF5FA8FF.toInt(), 0xFFC792EA.toInt(), 0xFF4FD1E8.toInt(), 0xFFE6EDF3.toInt(),
            0xFF6B7785.toInt(), 0xFFFF8A8A.toInt(), 0xFF69F0AE.toInt(), 0xFFFFE57F.toInt(),
            0xFF82B1FF.toInt(), 0xFFE0B3FF.toInt(), 0xFF80DEEA.toInt(), 0xFFFFFFFF.toInt()
        )

        fun xterm256(index: Int): Int {
            val idx = index.coerceIn(0, 255)
            if (idx < 16) return ANSI_16[idx]
            if (idx < 232) {
                val n = idx - 16
                val r = n / 36
                val g = (n % 36) / 6
                val b = n % 6
                val levels = intArrayOf(0, 95, 135, 175, 215, 255)
                return (0xFF shl 24) or (levels[r] shl 16) or (levels[g] shl 8) or levels[b]
            }
            val gray = 8 + (idx - 232) * 10
            return (0xFF shl 24) or (gray shl 16) or (gray shl 8) or gray
        }
    }

    private enum class ParseState {
        GROUND, ESCAPE, CSI, OSC, OSC_ESC, CHARSET
    }

    private val lock = Any()
    private val _revision = MutableStateFlow(0L)
    val revision: StateFlow<Long> = _revision.asStateFlow()

    var cols: Int = initialCols.coerceIn(10, 400)
        private set
    var rows: Int = initialRows.coerceIn(4, 200)
        private set

    var cursorRow: Int = 0
        private set
    var cursorCol: Int = 0
        private set
    var cursorVisible: Boolean = true
        private set
    var applicationCursorKeys: Boolean = false
        private set
    var inAltScreen: Boolean = false
        private set

    private var savedRow = 0
    private var savedCol = 0
    private var altSavedRow = 0
    private var altSavedCol = 0
    private var scrollTop = 0
    private var scrollBottom = rows - 1
    private var autoWrap = true
    private var wrapPending = false

    private var curFg = DEFAULT_FG
    private var curBg = DEFAULT_BG
    private var curAttrs = 0

    private var screen: Array<Array<Cell>> = newGrid(rows, cols)
    private var altScreenBackup: Array<Array<Cell>>? = null
    private val scrollback = ArrayDeque<Array<Cell>>()

    private var parseState = ParseState.GROUND
    private val csiBuf = StringBuilder()
    private var csiPrivate = false

    private val utf8Decoder = Charsets.UTF_8.newDecoder()
        .onMalformedInput(CodingErrorAction.REPLACE)
        .onUnmappableCharacter(CodingErrorAction.REPLACE)
    private var utf8Carry = ByteArray(0)

    private fun newRow(width: Int): Array<Cell> = Array(width) { Cell() }
    private fun newGrid(h: Int, w: Int): Array<Array<Cell>> = Array(h) { newRow(w) }

    fun feed(bytes: ByteArray) {
        if (bytes.isEmpty()) return
        val combined = if (utf8Carry.isEmpty()) bytes else utf8Carry + bytes
        val inBuf = ByteBuffer.wrap(combined)
        val outBuf = CharBuffer.allocate(combined.size + 4)
        utf8Decoder.decode(inBuf, outBuf, false)
        utf8Carry = if (inBuf.hasRemaining()) {
            val rem = ByteArray(inBuf.remaining())
            inBuf.get(rem)
            rem
        } else {
            ByteArray(0)
        }
        outBuf.flip()
        if (outBuf.hasRemaining()) {
            synchronized(lock) {
                while (outBuf.hasRemaining()) {
                    processChar(outBuf.get())
                }
            }
            _revision.value = _revision.value + 1L
        }
    }

    fun feedText(text: String) {
        if (text.isEmpty()) return
        synchronized(lock) {
            for (ch in text) processChar(ch)
        }
        _revision.value = _revision.value + 1L
    }

    fun clear(clearScrollback: Boolean = true) {
        synchronized(lock) {
            screen = newGrid(rows, cols)
            if (clearScrollback) scrollback.clear()
            cursorRow = 0
            cursorCol = 0
            wrapPending = false
            scrollTop = 0
            scrollBottom = rows - 1
        }
        _revision.value = _revision.value + 1L
    }

    fun resize(newCols: Int, newRows: Int) {
        val w = newCols.coerceIn(10, 400)
        val h = newRows.coerceIn(4, 200)
        synchronized(lock) {
            if (w == cols && h == rows) return
            val newScreen = newGrid(h, w)
            val rowOffset = if (h < rows) (cursorRow - h + 1).coerceAtLeast(0) else 0
            if (rowOffset > 0 && !inAltScreen) {
                for (r in 0 until rowOffset.coerceAtMost(rows)) {
                    scrollback.addLast(screen[r].copyOf())
                    while (scrollback.size > maxScrollback) scrollback.removeFirst()
                }
            }

            var pulled = 0
            if (h > rows && !inAltScreen && scrollback.isNotEmpty()) {
                val want = (h - rows).coerceAtMost(scrollback.size)
                val restored = ArrayList<Array<Cell>>(want)
                repeat(want) { restored.add(scrollback.removeLast()) }
                restored.reverse()
                for (i in restored.indices) {
                    val src = restored[i]
                    val copyCols = minOf(src.size, w)
                    for (c in 0 until copyCols) {
                        newScreen[i][c] = src[c]
                    }
                }
                pulled = want
            }

            val copyRows = minOf(rows - rowOffset, h - pulled).coerceAtLeast(0)
            for (r in 0 until copyRows) {
                val src = screen[r + rowOffset]
                val copyCols = minOf(src.size, w)
                for (c in 0 until copyCols) {
                    newScreen[r + pulled][c] = src[c]
                }
            }
            screen = newScreen
            cols = w
            rows = h
            scrollTop = 0
            scrollBottom = rows - 1
            cursorRow = (cursorRow - rowOffset + pulled).coerceIn(0, rows - 1)
            cursorCol = cursorCol.coerceIn(0, cols - 1)
            wrapPending = false
        }
        _revision.value = _revision.value + 1L
    }

    data class Snapshot(
        val cols: Int,
        val rows: Int,
        val cursorRow: Int,
        val cursorCol: Int,
        val cursorVisible: Boolean,
        val inAltScreen: Boolean,
        val lines: List<Array<Cell>>,
        val scrollbackCount: Int
    )

    fun snapshot(): Snapshot = synchronized(lock) {
        val all = ArrayList<Array<Cell>>(scrollback.size + rows)
        for (line in scrollback) all.add(line)
        for (r in 0 until rows) all.add(screen[r].copyOf())
        Snapshot(
            cols = cols,
            rows = rows,
            cursorRow = cursorRow,
            cursorCol = cursorCol,
            cursorVisible = cursorVisible,
            inAltScreen = inAltScreen,
            lines = all,
            scrollbackCount = scrollback.size
        )
    }

    fun getPlainText(includeScrollback: Boolean = true): String = synchronized(lock) {
        val sb = StringBuilder()
        if (includeScrollback) {
            for (line in scrollback) {
                sb.append(line.toTrimmedString()).append('\n')
            }
        }
        for (r in 0 until rows) {
            sb.append(screen[r].toTrimmedString()).append('\n')
        }
        sb.toString().trimEnd()
    }

    private fun Array<Cell>.toTrimmedString(): String {
        var end = size
        while (end > 0 && this[end - 1].ch == ' ') end--
        val chars = CharArray(end) { this[it].ch }
        return String(chars)
    }

    private fun processChar(ch: Char) {
        when (parseState) {
            ParseState.GROUND -> processGround(ch)
            ParseState.ESCAPE -> processEscape(ch)
            ParseState.CSI -> processCsi(ch)
            ParseState.OSC -> {
                if (ch == '\u0007') parseState = ParseState.GROUND
                else if (ch == '\u001b') parseState = ParseState.OSC_ESC
            }
            ParseState.OSC_ESC -> {
                parseState = if (ch == '\\') ParseState.GROUND else ParseState.OSC
            }
            ParseState.CHARSET -> parseState = ParseState.GROUND
        }
    }

    private fun processGround(ch: Char) {
        when (ch) {
            '\u001b' -> {
                parseState = ParseState.ESCAPE
            }
            '\r' -> {
                cursorCol = 0
                wrapPending = false
            }
            '\n', '\u000b', '\u000c' -> {
                wrapPending = false
                lineFeed()
            }
            '\b' -> {
                wrapPending = false
                if (cursorCol > 0) cursorCol--
            }
            '\t' -> {
                wrapPending = false
                val nextTab = ((cursorCol / 8) + 1) * 8
                cursorCol = nextTab.coerceAtMost(cols - 1)
            }
            '\u0007' -> { /* BEL */ }
            else -> {
                if (ch.code < 0x20 || ch.code == 0x7F) return
                putChar(ch)
            }
        }
    }

    private fun processEscape(ch: Char) {
        when (ch) {
            '[' -> {
                csiBuf.setLength(0)
                csiPrivate = false
                parseState = ParseState.CSI
            }
            ']' -> parseState = ParseState.OSC
            '(', ')', '*', '+' -> parseState = ParseState.CHARSET
            '7' -> {
                savedRow = cursorRow
                savedCol = cursorCol
                parseState = ParseState.GROUND
            }
            '8' -> {
                cursorRow = savedRow.coerceIn(0, rows - 1)
                cursorCol = savedCol.coerceIn(0, cols - 1)
                wrapPending = false
                parseState = ParseState.GROUND
            }
            'M' -> { // Reverse index
                wrapPending = false
                if (cursorRow == scrollTop) scrollDown(scrollTop, scrollBottom, 1)
                else if (cursorRow > 0) cursorRow--
                parseState = ParseState.GROUND
            }
            'D' -> {
                wrapPending = false
                lineFeed()
                parseState = ParseState.GROUND
            }
            'E' -> {
                wrapPending = false
                cursorCol = 0
                lineFeed()
                parseState = ParseState.GROUND
            }
            'c' -> { // RIS reset
                resetAll()
                parseState = ParseState.GROUND
            }
            else -> parseState = ParseState.GROUND
        }
    }

    private fun processCsi(ch: Char) {
        if (ch == '?' || ch == '>' || ch == '!') {
            if (csiBuf.isEmpty()) csiPrivate = (ch == '?')
            return
        }
        if (ch in '0'..'9' || ch == ';' || ch == ':') {
            csiBuf.append(ch)
            return
        }
        if (ch in ' '..'/') return // intermediate byte
        parseState = ParseState.GROUND
        executeCsi(ch, csiBuf.toString(), csiPrivate)
    }

    private fun parseParams(raw: String): IntArray {
        if (raw.isEmpty()) return IntArray(0)
        return raw.split(';').map { it.substringBefore(':').toIntOrNull() ?: 0 }.toIntArray()
    }

    private fun param(params: IntArray, idx: Int, default: Int): Int {
        val v = params.getOrNull(idx) ?: 0
        return if (v == 0) default else v
    }

    private fun executeCsi(cmd: Char, raw: String, isPrivate: Boolean) {
        val params = parseParams(raw)
        when (cmd) {
            'A' -> { // CUU
                wrapPending = false
                cursorRow = (cursorRow - param(params, 0, 1)).coerceAtLeast(0)
            }
            'B', 'e' -> { // CUD
                wrapPending = false
                cursorRow = (cursorRow + param(params, 0, 1)).coerceAtMost(rows - 1)
            }
            'C', 'a' -> { // CUF
                wrapPending = false
                cursorCol = (cursorCol + param(params, 0, 1)).coerceAtMost(cols - 1)
            }
            'D' -> { // CUB
                wrapPending = false
                cursorCol = (cursorCol - param(params, 0, 1)).coerceAtLeast(0)
            }
            'E' -> {
                wrapPending = false
                cursorRow = (cursorRow + param(params, 0, 1)).coerceAtMost(rows - 1)
                cursorCol = 0
            }
            'F' -> {
                wrapPending = false
                cursorRow = (cursorRow - param(params, 0, 1)).coerceAtLeast(0)
                cursorCol = 0
            }
            'G', '`' -> {
                wrapPending = false
                cursorCol = (param(params, 0, 1) - 1).coerceIn(0, cols - 1)
            }
            'd' -> {
                wrapPending = false
                cursorRow = (param(params, 0, 1) - 1).coerceIn(0, rows - 1)
            }
            'H', 'f' -> {
                wrapPending = false
                cursorRow = (param(params, 0, 1) - 1).coerceIn(0, rows - 1)
                cursorCol = (param(params, 1, 1) - 1).coerceIn(0, cols - 1)
            }
            'J' -> {
                val mode = params.getOrNull(0) ?: 0
                eraseDisplay(mode)
            }
            'K' -> {
                val mode = params.getOrNull(0) ?: 0
                eraseLine(mode)
            }
            'L' -> insertLines(param(params, 0, 1))
            'M' -> deleteLines(param(params, 0, 1))
            'P' -> deleteChars(param(params, 0, 1))
            '@' -> insertChars(param(params, 0, 1))
            'X' -> eraseChars(param(params, 0, 1))
            'S' -> scrollUp(scrollTop, scrollBottom, param(params, 0, 1))
            'T' -> scrollDown(scrollTop, scrollBottom, param(params, 0, 1))
            'r' -> {
                val top = (param(params, 0, 1) - 1).coerceIn(0, rows - 1)
                val bot = (param(params, 1, rows) - 1).coerceIn(0, rows - 1)
                if (top < bot) {
                    scrollTop = top
                    scrollBottom = bot
                }
                cursorRow = 0
                cursorCol = 0
                wrapPending = false
            }
            's' -> {
                savedRow = cursorRow
                savedCol = cursorCol
            }
            'u' -> {
                cursorRow = savedRow.coerceIn(0, rows - 1)
                cursorCol = savedCol.coerceIn(0, cols - 1)
                wrapPending = false
            }
            'm' -> applySgr(params)
            'h' -> if (isPrivate) setDecMode(params, true)
            'l' -> if (isPrivate) setDecMode(params, false)
            'n' -> {
                if (!isPrivate && params.getOrNull(0) == 6) {
                    val reply = "\u001b[${cursorRow + 1};${cursorCol + 1}R"
                    onSendReply?.invoke(reply.toByteArray(Charsets.UTF_8))
                }
            }
            'c' -> {
                if (!isPrivate) {
                    onSendReply?.invoke("\u001b[?62;c".toByteArray(Charsets.UTF_8))
                }
            }
        }
    }

    private fun setDecMode(params: IntArray, enabled: Boolean) {
        for (p in params) {
            when (p) {
                1 -> applicationCursorKeys = enabled
                7 -> autoWrap = enabled
                25 -> cursorVisible = enabled
                47, 1047, 1049 -> {
                    if (enabled && !inAltScreen) {
                        altSavedRow = cursorRow
                        altSavedCol = cursorCol
                        altScreenBackup = screen
                        screen = newGrid(rows, cols)
                        inAltScreen = true
                        cursorRow = 0
                        cursorCol = 0
                        scrollTop = 0
                        scrollBottom = rows - 1
                        wrapPending = false
                    } else if (!enabled && inAltScreen) {
                        screen = altScreenBackup ?: newGrid(rows, cols)
                        altScreenBackup = null
                        inAltScreen = false
                        cursorRow = altSavedRow.coerceIn(0, rows - 1)
                        cursorCol = altSavedCol.coerceIn(0, cols - 1)
                        scrollTop = 0
                        scrollBottom = rows - 1
                        wrapPending = false
                    }
                }
            }
        }
    }

    private fun applySgr(params: IntArray) {
        if (params.isEmpty()) {
            curFg = DEFAULT_FG
            curBg = DEFAULT_BG
            curAttrs = 0
            return
        }
        var i = 0
        while (i < params.size) {
            when (val code = params[i]) {
                0 -> {
                    curFg = DEFAULT_FG
                    curBg = DEFAULT_BG
                    curAttrs = 0
                }
                1 -> curAttrs = curAttrs or ATTR_BOLD
                2 -> curAttrs = curAttrs or ATTR_DIM
                3 -> curAttrs = curAttrs or ATTR_ITALIC
                4 -> curAttrs = curAttrs or ATTR_UNDERLINE
                7 -> curAttrs = curAttrs or ATTR_REVERSE
                9 -> curAttrs = curAttrs or ATTR_STRIKE
                22 -> curAttrs = curAttrs and (ATTR_BOLD or ATTR_DIM).inv()
                23 -> curAttrs = curAttrs and ATTR_ITALIC.inv()
                24 -> curAttrs = curAttrs and ATTR_UNDERLINE.inv()
                27 -> curAttrs = curAttrs and ATTR_REVERSE.inv()
                29 -> curAttrs = curAttrs and ATTR_STRIKE.inv()
                in 30..37 -> curFg = ANSI_16[code - 30]
                38 -> {
                    val mode = params.getOrNull(i + 1)
                    if (mode == 5 && i + 2 < params.size) {
                        curFg = xterm256(params[i + 2])
                        i += 2
                    } else if (mode == 2 && i + 4 < params.size) {
                        val r = params[i + 2].coerceIn(0, 255)
                        val g = params[i + 3].coerceIn(0, 255)
                        val b = params[i + 4].coerceIn(0, 255)
                        curFg = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
                        i += 4
                    }
                }
                39 -> curFg = DEFAULT_FG
                in 40..47 -> curBg = ANSI_16[code - 40]
                48 -> {
                    val mode = params.getOrNull(i + 1)
                    if (mode == 5 && i + 2 < params.size) {
                        curBg = xterm256(params[i + 2])
                        i += 2
                    } else if (mode == 2 && i + 4 < params.size) {
                        val r = params[i + 2].coerceIn(0, 255)
                        val g = params[i + 3].coerceIn(0, 255)
                        val b = params[i + 4].coerceIn(0, 255)
                        curBg = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
                        i += 4
                    }
                }
                49 -> curBg = DEFAULT_BG
                in 90..97 -> curFg = ANSI_16[8 + (code - 90)]
                in 100..107 -> curBg = ANSI_16[8 + (code - 100)]
            }
            i++
        }
    }

    private fun putChar(ch: Char) {
        if (wrapPending && autoWrap) {
            cursorCol = 0
            lineFeed()
            wrapPending = false
        }
        screen[cursorRow][cursorCol] = Cell(ch, curFg, curBg, curAttrs)
        if (cursorCol < cols - 1) {
            cursorCol++
        } else if (autoWrap) {
            wrapPending = true
        }
    }

    private fun lineFeed() {
        if (cursorRow == scrollBottom) {
            scrollUp(scrollTop, scrollBottom, 1, saveToScrollback = !inAltScreen && scrollTop == 0)
        } else if (cursorRow < rows - 1) {
            cursorRow++
        }
    }

    private fun scrollUp(top: Int, bottom: Int, count: Int, saveToScrollback: Boolean = false) {
        val n = count.coerceIn(1, bottom - top + 1)
        for (i in 0 until n) {
            if (saveToScrollback) {
                scrollback.addLast(screen[top])
                while (scrollback.size > maxScrollback) scrollback.removeFirst()
            }
            for (r in top until bottom) {
                screen[r] = screen[r + 1]
            }
            screen[bottom] = newRow(cols)
        }
    }

    private fun scrollDown(top: Int, bottom: Int, count: Int) {
        val n = count.coerceIn(1, bottom - top + 1)
        for (i in 0 until n) {
            for (r in bottom downTo top + 1) {
                screen[r] = screen[r - 1]
            }
            screen[top] = newRow(cols)
        }
    }

    private fun eraseDisplay(mode: Int) {
        when (mode) {
            0 -> {
                eraseLine(0)
                for (r in cursorRow + 1 until rows) screen[r] = newRow(cols)
            }
            1 -> {
                eraseLine(1)
                for (r in 0 until cursorRow) screen[r] = newRow(cols)
            }
            2 -> {
                for (r in 0 until rows) screen[r] = newRow(cols)
            }
            3 -> {
                scrollback.clear()
                for (r in 0 until rows) screen[r] = newRow(cols)
            }
        }
    }

    private fun eraseLine(mode: Int) {
        val row = screen[cursorRow]
        val blank = Cell(' ', curFg, curBg, 0)
        when (mode) {
            0 -> for (c in cursorCol until cols) row[c] = blank
            1 -> for (c in 0..cursorCol.coerceAtMost(cols - 1)) row[c] = blank
            2 -> for (c in 0 until cols) row[c] = blank
        }
    }

    private fun insertLines(count: Int) {
        if (cursorRow in scrollTop..scrollBottom) {
            scrollDown(cursorRow, scrollBottom, count)
        }
    }

    private fun deleteLines(count: Int) {
        if (cursorRow in scrollTop..scrollBottom) {
            scrollUp(cursorRow, scrollBottom, count)
        }
    }

    private fun deleteChars(count: Int) {
        val row = screen[cursorRow]
        val n = count.coerceIn(1, cols - cursorCol)
        for (c in cursorCol until cols - n) row[c] = row[c + n]
        for (c in cols - n until cols) row[c] = Cell()
    }

    private fun insertChars(count: Int) {
        val row = screen[cursorRow]
        val n = count.coerceIn(1, cols - cursorCol)
        for (c in cols - 1 downTo cursorCol + n) row[c] = row[c - n]
        for (c in cursorCol until cursorCol + n) row[c] = Cell()
    }

    private fun eraseChars(count: Int) {
        val row = screen[cursorRow]
        val end = (cursorCol + count).coerceAtMost(cols)
        for (c in cursorCol until end) row[c] = Cell(' ', curFg, curBg, 0)
    }

    private fun resetAll() {
        screen = newGrid(rows, cols)
        altScreenBackup = null
        inAltScreen = false
        cursorRow = 0
        cursorCol = 0
        cursorVisible = true
        applicationCursorKeys = false
        autoWrap = true
        wrapPending = false
        scrollTop = 0
        scrollBottom = rows - 1
        curFg = DEFAULT_FG
        curBg = DEFAULT_BG
        curAttrs = 0
    }
}
