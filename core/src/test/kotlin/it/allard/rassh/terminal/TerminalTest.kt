package it.allard.rassh.terminal

import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class TerminalTest {
    private val replies = StringBuilder()
    private var title = ""

    private val client = object : TerminalClient {
        override fun write(data: ByteArray) {
            replies.append(String(data))
        }

        override fun titleChanged(title: String) {
            this@TerminalTest.title = title
        }
    }

    private fun term(columns: Int = 10, rows: Int = 4, history: Int = 100) =
        Terminal(columns, rows, client, history)

    private fun Terminal.put(s: String) = feed(s.toByteArray())

    private fun Terminal.line(y: Int) = row(y).text(0, columns)

    @Test
    fun printsAndWraps() {
        val t = term()
        t.put("0123456789ab")
        assertEquals("0123456789", t.line(0))
        assertTrue(t.row(0).wrapped)
        assertEquals("ab", t.line(1))
        assertEquals(2, t.cursorX)
        assertEquals(1, t.cursorY)
    }

    @Test
    fun pendingWrapStaysOnLastColumn() {
        val t = term()
        t.put("0123456789")
        assertEquals(9, t.cursorX)
        assertEquals(0, t.cursorY)
        t.put("\r\n")
        assertEquals(1, t.cursorY)
        assertFalse(t.row(0).wrapped)
    }

    @Test
    fun scrollsIntoHistory() {
        val t = term(rows = 2)
        t.put("a\r\nb\r\nc\r\nd")
        assertEquals("c", t.line(0))
        assertEquals("d", t.line(1))
        assertEquals(2, t.historySize)
        assertEquals("a", t.line(-2))
        assertEquals("b", t.line(-1))
        assertEquals("a\nb\nc\nd", t.text(-2, 0, 1, 9))
        /* Rows gone from the history are skipped at once, not walked. */
        assertEquals("a\nb\nc\nd", t.text(Int.MIN_VALUE, 5, 1, 9))
        assertEquals("", t.text(Int.MIN_VALUE, 0, -3, 9))
    }

    @Test
    fun historyIsBounded() {
        val t = term(rows = 2, history = 3)
        repeat(10) { t.put("$it\r\n") }
        assertEquals(3, t.historySize)
        assertEquals(9L, t.historyAdded)
    }

    @Test
    fun cursorPositionAndErase() {
        val t = term()
        t.put("aaaaaaaaaa\r\nbbbbbbbbbb\r\ncccccccccc")
        t.put("\u001b[2;5H")
        assertEquals(4, t.cursorX)
        assertEquals(1, t.cursorY)
        t.put("\u001b[K")
        assertEquals("bbbb", t.line(1))
        t.put("\u001b[1K")
        assertEquals("", t.line(1))
        t.put("\u001b[J")
        assertEquals("", t.line(2))
        assertEquals("aaaaaaaaaa", t.line(0))
        t.put("\u001b[2J")
        assertEquals("", t.line(0))
    }

    @Test
    fun insertAndDeleteCharacters() {
        val t = term()
        t.put("abcdef\r\u001b[2@")
        assertEquals("  abcdef", t.line(0))
        t.put("\u001b[3P")
        assertEquals("bcdef", t.line(0))
        t.put("\u001b[2X")
        assertEquals("  def", t.line(0))
    }

    @Test
    fun insertAndDeleteLinesInRegion() {
        val t = term(rows = 4)
        t.put("1\r\n2\r\n3\r\n4")
        t.put("\u001b[2;3r\u001b[2;1H\u001b[L")
        assertEquals(listOf("1", "", "2", "4"), (0..3).map { t.line(it) })
        t.put("\u001b[M")
        assertEquals(listOf("1", "2", "", "4"), (0..3).map { t.line(it) })
        assertEquals(0, t.historySize)
    }

    @Test
    fun scrollRegionIndex() {
        val t = term(rows = 4)
        t.put("1\r\n2\r\n3\r\n4")
        t.put("\u001b[2;3r\u001b[3;1H\n")
        assertEquals(listOf("1", "3", "", "4"), (0..3).map { t.line(it) })
        t.put("\u001b[2;1H\u001bM")
        assertEquals(listOf("1", "", "3", "4"), (0..3).map { t.line(it) })
    }

    @Test
    fun graphicRendition() {
        val t = term()
        t.put("\u001b[1;31;42ma\u001b[38;5;200;48;2;1;2;3mb\u001b[38:2::4:5:6mc\u001b[0md")
        val s = t.row(0).style
        assertEquals(1, TextStyle.fg(s[0]))
        assertEquals(2, TextStyle.bg(s[0]))
        assertEquals(TextStyle.BOLD, TextStyle.flags(s[0]))
        assertEquals(200, TextStyle.fg(s[1]))
        assertEquals(TextStyle.rgb(1, 2, 3), TextStyle.bg(s[1]))
        assertEquals(TextStyle.rgb(4, 5, 6), TextStyle.fg(s[2]))
        assertEquals(TextStyle.NORMAL, s[3])
    }

    @Test
    fun underlineColorIsSkipped() {
        val t = term()
        t.put("\u001b[31;1mA\u001b[58:2::255:0:0mB\u001b[0m\u001b[58;5;196mC\u001b[73:1:2mD")
        val s = t.row(0).style
        assertEquals(s[0], s[1])
        assertEquals(TextStyle.NORMAL, s[2])
        assertEquals(TextStyle.NORMAL, s[3])
    }

    @Test
    fun wideCharacters() {
        val t = term(columns = 5)
        t.put("中文x")
        assertEquals("中文x", t.line(0))
        assertEquals(TerminalRow.WIDE_TAIL, t.row(0).text[1])
        assertEquals(4, t.cursorX)
        /* Overwriting half of a wide character blanks the other half. */
        t.put("\r\u001b[Cy")
        assertEquals(" y文x", t.line(0))
        /* A wide character does not fit in the last column and wraps. */
        t.put("\r\u001b[4C中")
        assertEquals(" y文", t.line(0))
        assertEquals("中", t.line(1))
    }

    @Test
    fun deleteSplitsWideCharacter() {
        val t = term(columns = 6)
        t.put("a中b\r\u001b[2C\u001b[P")
        assertEquals("a b", t.line(0))
    }

    @Test
    fun utf8AcrossChunks() {
        val t = term()
        val bytes = "é€😀".toByteArray()
        for (b in bytes) t.feed(byteArrayOf(b))
        assertEquals("é€😀", t.line(0))
    }

    @Test
    fun invalidUtf8() {
        val t = term()
        t.feed(byteArrayOf(0xc3.toByte(), 'a'.code.toByte(), 0xff.toByte(), 0xe0.toByte(), 0x80.toByte(), 0x80.toByte()))
        assertEquals("�a��", t.line(0))
    }

    @Test
    fun restoreWithNothingSaved() {
        val t = term(columns = 10, rows = 4)
        /* SGR, line drawing and origin mode set, then a restore with nothing saved. */
        t.put("\u001b[7m\u001b[31m\u001b(0\u001b[?6h\u001b[2;3r\u001b8q\u001b[1;2HZ")
        assertEquals("qZ", t.line(0))
        assertEquals(TextStyle.NORMAL, t.row(0).style[0])
    }

    @Test
    fun alternateScreen() {
        val t = term()
        t.put("main\u001b[?1049h")
        assertTrue(t.isAltScreen)
        assertEquals("", t.line(0))
        t.put("alt")
        t.put("\u001b[?1049l")
        assertFalse(t.isAltScreen)
        assertEquals("main", t.line(0))
        assertEquals(4, t.cursorX)
    }

    @Test
    fun replies() {
        val t = term()
        t.put("\u001b[3;4H\u001b[6n\u001b[5n\u001b[c")
        assertEquals("\u001b[3;4R\u001b[0n\u001b[?62;22c", replies.toString())
    }

    /* emacs asks for the background from version 242 on only. */
    @Test
    fun tellsItsVersion() {
        val t = term()
        t.put("\u001b[>c\u001b[>0c")
        assertEquals("\u001b[>0;276;0c".repeat(2), replies.toString())
    }

    @Test
    fun titles() {
        val t = term()
        t.put("\u001b]0;one\u0007")
        assertEquals("one", title)
        t.put("\u001b]2;two\u001b\\x")
        assertEquals("two", title)
        assertEquals("x", t.line(0))
    }

    @Test
    fun ignoredStrings() {
        val t = term()
        t.put("\u001bPqignored\u001b\\a\u001b_apc\u0007b\u001b\\c")
        assertEquals("ac", t.line(0))
    }

    @Test
    fun decGraphics() {
        val t = term(columns = 40)
        t.put("\u001b(0" + (0x5f..0x7e).map { it.toChar() }.joinToString("") + "\u001b(Bq")
        val line = t.line(0)
        assertEquals(33, line.length)
        assertEquals('─', line[18])
        assertEquals('│', line[25])
        assertEquals('q', line[32])
    }

    @Test
    fun tabs() {
        val t = term(columns = 20)
        t.put("\tx")
        assertEquals(9, t.cursorX)
        t.put("\u001b[3g\r\u001b[4C\u001bH\r\t")
        assertEquals(4, t.cursorX)
        t.put("\u001b[Z")
        assertEquals(0, t.cursorX)
    }

    @Test
    fun originMode() {
        val t = term(rows = 6)
        t.put("\u001b[2;4r\u001b[?6h\u001b[1;1Hx\u001b[10;1Hy\u001b[6n")
        assertEquals("x", t.line(1))
        assertEquals("y", t.line(3))
        assertEquals("\u001b[3;2R", replies.toString())
    }

    @Test
    fun repeatCharacter() {
        val t = term()
        t.put("a\u001b[3b")
        assertEquals("aaaa", t.line(0))
    }

    /* What xterm -fg '#112233' -bg '#445566' answers. */
    @Test
    fun tellsItsColors() {
        val t = term()
        fun answer(query: String): String {
            replies.setLength(0)
            t.put(query)
            return replies.toString()
        }
        val text = "rgb:1111/2222/3333"
        val back = "rgb:4444/5555/6666"
        assertEquals("", answer("\u001b]11;?\u0007"))
        t.defaultColors = Pair(0xff112233.toInt(), 0xff445566.toInt())
        assertEquals("\u001b]10;$text\u0007", answer("\u001b]10;?\u0007"))
        assertEquals("\u001b]11;$back\u0007", answer("\u001b]11;?\u0007"))
        assertEquals("\u001b]11;$back\u001b\\", answer("\u001b]11;?\u001b\\"))
        assertEquals("\u001b]10;$text\u001b\\\u001b]11;$back\u001b\\", answer("\u001b]10;?;?\u001b\\"))
        assertEquals("\u001b]10;$text\u0007", answer("\u001b]10;?;\u0007"))
        assertEquals("\u001b]11;$back\u0007", answer("\u001b]10;;?\u0007"))
        for (query in listOf("10;? ", "10", "10;", "11;#010203", "12;?", "110;?", "4;1;?"))
            assertEquals("", answer("\u001b]$query\u0007"), query)
        assertEquals("", answer("\u001b]11;?\u0018"))
        assertEquals("\u001b[?62;22c", answer("\u001b]11;?\u001b[c"))
        assertEquals("\u001b]10;$back\u0007", answer("\u001b[?5h\u001b]10;?\u0007"))
        assertEquals("\u001b]11;$text\u0007", answer("\u001b]11;?\u0007"))
        assertEquals("\u001b]11;$back\u0007", answer("\u001b[?5l\u001b]11;?\u0007"))
        assertEquals("", t.line(0))
    }

    @Test
    fun repeatOnlyFollowsAPrintedCharacter() {
        val t = term()
        t.put("a\r\n\u001b[3b")
        assertEquals("", t.line(1))
        t.put("b\u001b[1m\u001b[3b")
        assertEquals("b", t.line(1))
        t.put("\rc\u001b[2b\u001b[2b")
        assertEquals("ccc", t.line(1))
        /* Past combining ones, left out here, as in xterm. */
        t.put("\rde\u0301\u0302\u001b[2b")
        assertEquals("deee", t.line(1))
        t.put("\r\nx\u001b[1m\u0301\u001b[2b")
        assertEquals("x", t.line(2))
    }

    @Test
    fun resetParserDropsPartialInput() {
        val t = term()
        t.put("\u001b]0;title without end")
        t.resetParser()
        t.put("x")
        assertEquals("x", t.line(0))
        t.feed(byteArrayOf(0xe2.toByte()))
        t.resetParser()
        t.put("y")
        assertEquals("xy", t.line(0))
    }

    @Test
    fun repeatIsBoundedByTheScreen() {
        val t = term(columns = 4, rows = 2)
        t.put("x\r\n\u001b[1;1Ha\u001b[65535b")
        /* At most 4 x 2 more cells were printed, the rest scrolled away. */
        assertEquals(1, t.historySize)
        assertEquals("aaaa", t.line(0))
    }

    @Test
    fun repeatWritesAsPrinting() {
        val r = Random(1)
        val chars = listOf("a", "中", "q")
        repeat(2000) {
            val columns = 1 + r.nextInt(9)
            val rows = 1 + r.nextInt(4)
            /* Too wide for one column, it is neither printed nor repeated. */
            val c = chars[r.nextInt(chars.size)]
            val n = 1 + r.nextInt(columns * rows)
            val start = buildString {
                append("\u001b[${1 + r.nextInt(rows)};${1 + r.nextInt(columns)}H")
                if (r.nextBoolean()) append("\u001b[4h")
                if (r.nextInt(4) == 0) append("\u001b[?7l")
                if (r.nextInt(4) == 0) append("\u001b(0")
                append("\u001b[3${r.nextInt(8)}m")
                append("0123中567".take(r.nextInt(8)))
                append("\u001b[${1 + r.nextInt(rows)};${1 + r.nextInt(columns)}H")
            }
            val repeated = term(columns, rows)
            val printed = term(columns, rows)
            repeated.put("x\r\n" + start + c + "\u001b[${n}b!")
            printed.put("x\r\n" + start + c.repeat(n + 1) + "!")
            val what = "$columns x $rows, $start$c ESC[${n}b"
            assertEquals(printed.historySize, repeated.historySize, what)
            for (y in -printed.historySize until rows) {
                assertEquals(printed.row(y).text.toList(), repeated.row(y).text.toList(), what)
                assertEquals(printed.row(y).style.toList(), repeated.row(y).style.toList(), what)
                assertEquals(printed.row(y).wrapped, repeated.row(y).wrapped, what)
            }
            assertEquals(printed.cursorX, repeated.cursorX, what)
            assertEquals(printed.cursorY, repeated.cursorY, what)
        }
    }

    @Test
    fun tabStopsSurviveANarrowerScreen() {
        val t = term(columns = 80)
        t.put("\u001b[3g\u001b[61G\u001bH\r")
        t.resize(50, 4)
        t.resize(80, 4)
        t.put("\tX")
        assertEquals(60, t.cursorX - 1)
        val cleared = term(columns = 20)
        cleared.put("\u001b[3g")
        cleared.resize(40, 4)
        cleared.put("\r\t")
        assertEquals(39, cleared.cursorX)
    }

    @Test
    fun eraseHistoryFromEitherScreen() {
        val t = term(rows = 3)
        t.put("1\r\n2\r\n3\r\n4\r\n5")
        assertEquals(2, t.historySize)
        t.put("\u001b[?1049h\u001b[3J\u001b[?1049l")
        assertEquals(0, t.historySize)
    }

    @Test
    fun deleteLineAtTheTopKeepsHistory() {
        val t = term(rows = 3)
        t.put("one\r\ntwo\r\nthree\u001b[H\u001b[M")
        assertEquals(1, t.historySize)
        assertEquals("one", t.line(-1))
        assertEquals("two", t.line(0))
        t.put("\u001b[2H\u001b[M")
        assertEquals(1, t.historySize)
        /* The alternate screen has no history, the main one is left as it was. */
        t.put("\u001b[?1049h\u001b[H\u001b[M")
        assertEquals(0, t.historySize)
        t.put("\u001b[?1049l")
        assertEquals(1, t.historySize)
    }

    @Test
    fun eraseAndDeleteEndAWrappedRow() {
        for (sequence in listOf("\u001b[X", "\u001b[P")) {
            val t = term()
            t.put("abcdefghijKLM\u001b[1;3H")
            assertTrue(t.row(0).wrapped)
            t.put(sequence)
            assertFalse(t.row(0).wrapped, sequence)
        }
    }

    @Test
    fun reverseVideo() {
        val t = term()
        t.put("\u001b[?5h")
        assertTrue(t.reverseVideo)
        t.put("\u001b[!p")
        assertTrue(t.reverseVideo)
        t.put("\u001bc")
        assertFalse(t.reverseVideo)
        t.put("\u001b[?5h\u001b[?5l")
        assertFalse(t.reverseVideo)
    }

    @Test
    fun insertMode() {
        val t = term()
        t.put("abc\r\u001b[4hX")
        assertEquals("Xabc", t.line(0))
        t.put("\u001b[4lY")
        assertEquals("XYbc", t.line(0))
    }

    @Test
    fun newLineMode() {
        val t = term()
        t.put("ab\nc")
        assertEquals("  c", t.line(1))
        t.put("\u001b[20hd\ne")
        assertEquals("e", t.line(2))
    }

    @Test
    fun softResetRestoresModes() {
        val t = term()
        t.put("\u001b[?25l\u001b[4h\u001b[?6h\u001b[?7l\u001b[?1h\u001b[2;3r\u001b(0\u001b[1;31m\u001b7")
        t.put("\u001b[!p")
        assertTrue(t.cursorVisible)
        assertFalse(t.applicationCursorKeys)
        /* No origin mode nor margins, autowrap, no insert mode, ASCII, plain text. */
        t.put("\u001b[H0123456789qr\u001b[Hx")
        assertEquals("x123456789", t.line(0))
        assertEquals("qr", t.line(1))
        assertEquals(TextStyle.NORMAL, t.row(0).style[0])
        /* At the old bottom margin, a line feed moves down instead of scrolling. */
        t.put("\u001b[3H\n")
        assertEquals(3, t.cursorY)
        /* The saved cursor went too, DECRC goes home. */
        t.put("\u001b[3;4H\u001b8")
        assertEquals(0, t.cursorX)
        assertEquals(0, t.cursorY)
    }

    @Test
    fun resizeKeepsCursorLine() {
        val t = term(columns = 10, rows = 4)
        t.put("1\r\n2\r\n3\r\n4")
        t.resize(5, 2)
        assertEquals("3", t.line(0))
        assertEquals("4", t.line(1))
        assertEquals(1, t.cursorY)
        assertEquals("2", t.line(-1))
        t.resize(8, 3)
        assertEquals("", t.line(2))
        assertEquals(8, t.row(0).columns)
    }

    @Test
    fun resizeOnAltScreenKeepsMain() {
        val t = term(columns = 10, rows = 4)
        t.put("1\r\n2\r\n3\r\n4\u001b[?1047h")
        t.resize(10, 2)
        t.put("\u001b[?1047l")
        assertEquals("3", t.line(0))
        assertEquals("4", t.line(1))
        assertEquals("2", t.line(-1))
    }

    @Test
    fun resizeTruncatesWideCharacter() {
        val t = term(columns = 4, rows = 1)
        t.put("ab中")
        t.resize(3, 1)
        assertEquals("ab", t.line(0))
    }

    @Test
    fun saveRestoreCursor() {
        val t = term()
        t.put("\u001b[2;3H\u001b[31m\u001b7\u001b[H\u001b[0m\u001b8x")
        assertEquals(2, t.row(1).text.indexOfFirst { it != 0 })
        assertEquals(1, TextStyle.fg(t.row(1).style[2]))
    }

    @Test
    fun modes() {
        val t = term()
        t.put("\u001b[?1h\u001b[?2004h\u001b[?25l")
        assertTrue(t.applicationCursorKeys)
        assertTrue(t.bracketedPaste)
        assertFalse(t.cursorVisible)
        t.put("\u001bc")
        assertFalse(t.applicationCursorKeys)
        assertFalse(t.bracketedPaste)
        assertTrue(t.cursorVisible)
    }

    @Test
    fun controlsInsideCsi() {
        val t = term()
        t.put("ab\u001b[\r1Cc")
        assertEquals("ac", t.line(0))
        assertEquals(2, t.cursorX)
    }

    @Test
    fun hugeParametersAreClamped() {
        val t = term()
        t.put("\u001b[99999999999999999999;99999999999999999999H")
        assertEquals(9, t.cursorX)
        assertEquals(3, t.cursorY)
    }

    @Test
    fun hugeTabCounts() {
        val t = term(columns = 20)
        t.put("\u001b[65535I")
        assertEquals(19, t.cursorX)
        t.put("\u001b[65535Z")
        assertEquals(0, t.cursorX)
        t.put("\u001b[2I")
        assertEquals(16, t.cursorX)
    }

    @Test
    fun restoresCursorAfterResize() {
        val t = term(columns = 20, rows = 24)
        t.put("\u001b[21;1HS\u001b[1D\u001b7\u001b[24;1H")
        t.resize(20, 12)
        t.put("\u001b8R")
        val lines = (0 until t.rows).map { t.line(it) }
        assertTrue(lines.none { 'S' in it })
        assertTrue(lines.any { it.startsWith("R") })
    }

    @Test
    fun copyKeepsSpacesAtWraps() {
        val t = term(columns = 4, rows = 4)
        t.put("foo bar")
        assertEquals("foo bar", t.text(0, 0, 1, 3))
    }

    @Test
    fun copyAddsNoSpaceBeforeAWrappedWideCharacter() {
        val t = term(columns = 4, rows = 4)
        t.put("abc\u4e2d")
        assertEquals("abc\u4e2d", t.text(0, 0, 1, 3))
    }

    @Test
    fun copyJoinsAWrappedLineOnceWider() {
        val t = term(columns = 4, rows = 4)
        t.put("foo bar\r\nabc\u4e2d")
        t.resize(9, 4)
        assertEquals("foo bar\nabc\u4e2d", t.text(0, 0, 3, 8))
        /* A row cut, by its space here, no longer goes on in the next. */
        t.resize(3, 4)
        t.resize(9, 4)
        assertEquals("foo\nbar\nabc\u4e2d", t.text(0, 0, 3, 8))
    }

    @Test
    fun copyDoesNotJoinARowFilledAnewOnceWider() {
        val t = term(columns = 4, rows = 4)
        t.put("abcdefgh")
        t.resize(8, 4)
        /* As tmux writes rows it fills, without erasing them first. */
        t.put("\u001b[H11111111\u001b[2;1H22222222")
        assertEquals("11111111\n22222222", t.text(0, 0, 1, 7))
        /* Wrapped again there, it goes on again. */
        t.put("\u001b[H\u4e2d\u4e2d\u4e2d\u4e2d2")
        assertEquals("\u4e2d\u4e2d\u4e2d\u4e2d22222222", t.text(0, 0, 1, 7))
        t.resize(12, 4)
        assertEquals("\u4e2d\u4e2d\u4e2d\u4e2d22222222", t.text(0, 0, 1, 7))
        t.put("\u001b[1;9H3")
        assertEquals("\u4e2d\u4e2d\u4e2d\u4e2d3\n22222222", t.text(0, 0, 1, 7))
    }

    @Test
    fun copyFromTheRightHalfOfAWideCharacter() {
        val t = term(columns = 10, rows = 2)
        t.put("\u4e2dz")
        assertEquals("\u4e2dz", t.text(0, 1, 0, 2))
    }

    @Test
    fun eraseEndsAPendingWrap() {
        for (erase in listOf("\u001b[K", "\u001b[X", "\u001b[J", "\u001b[2J")) {
            val t = term(columns = 10, rows = 2)
            t.put("0123456789" + erase + "X")
            assertEquals(9, t.cursorX, erase)
            assertEquals(0, t.cursorY, erase)
        }
    }

    @Test
    fun restoredCursorKeepsItsPendingWrap() {
        val t = term(columns = 10, rows = 3)
        t.put("0123456789\u001b7\u001b[3;1Hstatus\u001b8X")
        assertEquals("0123456789", t.line(0))
        assertEquals("X", t.line(1))
    }

    @Test
    fun leavesTheAltScreenWhereItWasEntered() {
        val t = term(columns = 10, rows = 4)
        t.put("main\r\n\u001b[?1049hvim\u001b[3;5H")
        t.leaveAltScreen()
        assertFalse(t.isAltScreen)
        assertEquals("main", t.line(0))
        assertEquals(1, t.cursorY)
        assertEquals(0, t.cursorX)
        t.leaveAltScreen()
        assertFalse(t.isAltScreen)
        assertEquals("vim", t.line(1))
        /* An old DECSC is not where 1047 left the main screen. */
        val old = term(columns = 10, rows = 6)
        old.put("\u001b7l1\r\nl2\r\nl3\r\n\u001b[?1047hALT")
        old.leaveAltScreen()
        assertEquals("l3", old.line(2))
        assertEquals("ALT", old.line(4))
        assertEquals(4, old.cursorY)
    }

    @Test
    fun resizeOn1047KeepsTheLastLinesOfTheMainScreen() {
        val t = term(columns = 20, rows = 6)
        /* An old DECSC at the top, then 1047 without one of its own. */
        t.put("\u001b7l1\r\nl2\r\nl3\r\nl4\r\nl5\r\n$ less\u001b[?1047h")
        t.resize(20, 3)
        t.put("\u001b[?1047l")
        assertEquals(listOf("l4", "l5", "$ less"), (0 until 3).map { t.line(it) })
        assertEquals("l3", t.line(-1))
    }

    @Test
    fun resizeOn47KeepsTheRowItWasEnteredOn() {
        /* As rxvt's smcup and rmcup do: DECSC, 47, then 47 off and DECRC. */
        val t = term(columns = 20, rows = 10)
        t.put("a\r\nb\r\nc\r\n$ less\u001b7\u001b[?47hpage")
        t.resize(20, 6)
        t.put("\u001b[?47l\u001b8X")
        assertEquals("$ lessX", t.line(3))
        assertEquals(0, t.historySize)
        t.resize(20, 10)
        assertEquals("$ lessX", t.line(3))
    }

    @Test
    fun keepsWhatTheAltScreenShowedLast() {
        val t = term(columns = 30, rows = 6)
        t.put("one\r\ntwo\r\n\u001b[?1049h\u001b[2J\u001b[H\u001b[31mtmux\u001b[m\u001b[4;1Hbar")
        /* What ssh writes once the connection is lost, at the cursor. */
        t.put("\r\nConnection closed.\r\n")
        t.leaveAltScreen()
        assertFalse(t.isAltScreen)
        val all = (-t.historySize until 6).map { t.line(it) }
        assertEquals(listOf("one", "two", "tmux", "", "", "bar", "Connection closed."), all)
        /* With its colors, the history scrolled. */
        assertEquals(1, TextStyle.fg(t.row(1).style[0]))
        assertEquals(5, t.cursorY)
    }

    @Test
    fun tabKeepsAPendingWrap() {
        val t = term(columns = 10, rows = 2)
        t.put("0123456789\tX")
        assertEquals("0123456789", t.line(0))
        assertEquals("X", t.line(1))
    }

    @Test
    fun scrollUpKeepsTheHistory() {
        val t = term(columns = 10, rows = 3)
        t.put("a\r\nb\r\nc\u001b[2S")
        assertEquals(2, t.historySize)
        assertEquals("a", t.line(-2))
        assertEquals("c", t.line(0))
        t.put("\u001b[2;3r\u001b[S")
        assertEquals(2, t.historySize)
    }

    @Test
    fun longTitleNotCutInACharacter() {
        val t = term()
        t.put("\u001b]0;" + "a".repeat(255) + "\ud83d\ude00\u0007")
        assertEquals("a".repeat(255), t.title)
    }

    @Test
    fun markerAfterParametersVoidsTheSequence() {
        val t = term()
        t.put("ab\u001b[1?Kc")
        assertEquals("abc", t.line(0))
        val two = term(columns = 10, rows = 4)
        two.put("\u001b[2;3r\u001b[=?6h\u001b[1;1H")
        assertEquals(0, two.cursorY)
    }

    @Test
    fun alignmentTestLeavesOriginMode() {
        val t = term(columns = 10, rows = 4)
        t.put("\u001b[?6h\u001b[1m\u001b#8\u001b[2;4r\u001b[1;1HX")
        assertEquals(0, t.cursorY)
        assertEquals("XEEEEEEEEE", t.line(0))
        assertEquals(0, TextStyle.flags(t.row(0).style[0]))
    }

    @Test
    fun restoredCursorStaysAboveTheBottomMargin() {
        val t = term(columns = 10, rows = 6)
        t.put("\u001b[2;5r\u001b[?6h\u001b[4;1H\u001b7\u001b[1;2r\u001b8X")
        assertEquals(1, t.cursorY)
    }

    @Test
    fun parameterAfterAnIntermediateVoidsTheSequence() {
        val t = term(columns = 10, rows = 2)
        t.put("\u001b[?7l\u001b[!1p0123456789X")
        assertEquals("012345678X", t.line(0))
        assertEquals("", t.line(1))
        val two = term(columns = 10, rows = 2)
        two.put("\u001b[?7l\u001b[!!p0123456789X")
        assertEquals("012345678X", two.line(0))
    }

    @Test
    fun backTabKeepsAPendingWrap() {
        val t = term(columns = 10, rows = 2)
        t.put("0123456789\u001b[ZX")
        assertEquals("0123456789", t.line(0))
        assertEquals("X", t.line(1))
    }

    @Test
    fun historyRowsKeepOnlyWhatTheyShow() {
        val t = term(columns = 10, rows = 2)
        t.put("ab\r\n\u001b[44m  \u001b[m\r\n0123456789x\r\n")
        assertEquals(3, t.historySize)
        assertEquals(2, t.row(-3).columns)
        /* Spaces in a colour stay, the blank cells after them go. */
        assertEquals(2, t.row(-2).columns)
        assertEquals(10, t.row(-1).columns)
        assertEquals("ab\n\n0123456789x", t.text(-3, 0, 0, 9))
    }
}
