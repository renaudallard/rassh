package it.allard.rassh.terminal

/** A line of cells. A cell holds a code point, 0 when blank, or WIDE_TAIL. */
class TerminalRow private constructor(text: IntArray, style: LongArray) {
    constructor(columns: Int, style: Long) : this(IntArray(columns), LongArray(columns).also { it.fill(style) })

    var text = text
        private set
    var style = style
        private set

    /**
     * The line continues on the next row because of autowrap, unless
     * something was written since past the column it wrapped at, in a
     * terminal now wider.
     */
    var wrapped = false
        get() = field && used() <= wrapWidth
        set(value) {
            field = value
            wrapWidth = text.size
        }
    private var wrapWidth = 0

    val columns: Int
        get() = text.size

    fun clear(from: Int, to: Int, style: Long) {
        text.fill(0, from, to)
        this.style.fill(style, from, to)
    }

    fun resize(columns: Int, style: Long) {
        if (columns == text.size) return
        /* A line cut no longer goes on in the next row, in a wider one it still does. */
        if (columns < used()) wrapped = false
        if (columns < text.size && text[columns] == WIDE_TAIL)
            text[columns - 1] = 0
        val old = text.size
        text = text.copyOf(columns)
        this.style = this.style.copyOf(columns)
        if (columns > old)
            this.style.fill(style, old, columns)
    }

    /* The cells up to the last one not blank in the default style. */
    fun used(): Int {
        var end = text.size
        while (end > 0 && text[end - 1] == 0 && style[end - 1] == TextStyle.NORMAL) end--
        return end
    }

    /*
     * A copy of the first end cells, those of used(): a row going into the
     * history keeps memory for what it shows only. Readers take columns as
     * the width of the row, not of the screen, and the cells past the end
     * of style as in the default one: a row all in it shares an empty one.
     */
    fun trimmed(end: Int): TerminalRow {
        var plain = true
        for (x in 0 until end) {
            if (style[x] != TextStyle.NORMAL) {
                plain = false
                break
            }
        }
        return TerminalRow(text.copyOf(end), if (plain) NO_STYLE else style.copyOf(end)).also { it.wrapped = wrapped }
    }

    /**
     * Text of the cells in [from, to). With trim, trailing blanks are
     * dropped. A row going on in the next, trim false, keeps the spaces
     * written, only the cells left empty go: the end of a row a wide
     * character did not fit in, or emptied by a deletion.
     */
    fun text(from: Int, to: Int, trim: Boolean = true): String {
        val sb = StringBuilder()
        var last = minOf(to, text.size)
        if (!trim) while (last > from && text[last - 1] == 0) last--
        for (x in from until last) {
            when (val c = text[x]) {
                WIDE_TAIL -> {}
                0 -> sb.append(' ')
                else -> sb.appendCodePoint(c)
            }
        }
        if (trim) {
            var end = sb.length
            while (end > 0 && sb[end - 1] == ' ') end--
            sb.setLength(end)
        }
        return sb.toString()
    }

    companion object {
        const val WIDE_TAIL = -1
        private val NO_STYLE = LongArray(0)
    }
}
