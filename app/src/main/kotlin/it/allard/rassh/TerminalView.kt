package it.allard.rassh

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.res.Configuration
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.os.SystemClock
import android.text.InputType
import android.util.AttributeSet
import android.util.TypedValue
import android.view.ActionMode
import android.view.GestureDetector
import android.view.HapticFeedbackConstants
import android.view.KeyCharacterMap
import android.view.KeyEvent
import android.view.Menu
import android.view.MenuItem
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import android.view.ViewConfiguration
import android.view.WindowInsets
import android.view.inputmethod.BaseInputConnection
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection
import android.view.inputmethod.InputMethodManager
import android.widget.OverScroller
import android.window.OnBackInvokedCallback
import android.window.OnBackInvokedDispatcher
import it.allard.rassh.terminal.KeyEncoder
import it.allard.rassh.terminal.KeyEncoder.Key
import it.allard.rassh.terminal.Terminal
import it.allard.rassh.terminal.TerminalRow
import it.allard.rassh.terminal.TextStyle
import kotlin.math.abs
import kotlin.math.hypot

/** Draws the terminal of a session and sends it keys and touches. */
class TerminalView(context: Context, attrs: AttributeSet?) : View(context, attrs),
    ExtraKeysView.Listener {
    var extraKeys: ExtraKeysView? = null
    var onCloseRequest: (() -> Unit)? = null
    /* When Enter closed an ended session, see send(). */
    private var closedAt = Long.MIN_VALUE

    /* The accent of a dead key waiting for the next key, see onKeyDown(). */
    private var deadAccent = 0

    /* The terminal screen sets the size of new sessions, a smaller view does not. */
    var savesSize = true

    var session: Session? = null
        set(value) {
            field = value
            stopFling()
            scrollOffset = 0
            /* A dead key or a latched CTRL or ALT was for the session before. */
            deadAccent = 0
            extraKeys?.consumeModifiers()
            clearSelection()
            lastHistoryAdded = value?.terminal?.let {
                synchronized(it) {
                    it.defaultColors = Pair(foreground, background)
                    it.historyAdded
                }
            } ?: 0
            resizeTerminal()
            invalidate()
        }

    private val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop
    private var fontSize = prefs.getFloat(PREF_FONT_SIZE, DEFAULT_FONT_SIZE)
    /* A bundled font, OEM themes may replace even Typeface.MONOSPACE. */
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = context.resources.getFont(R.font.dejavu_sans_mono)
    }
    private var cellWidth = 1f
    private var cellHeight = 1
    private var baseline = 0
    private val runChars = CharArray(256)
    private val oneChar = CharArray(2)
    /*
     * The rows shown, copied with the terminal locked and drawn after:
     * laying the text out would hold the reader thread for the frame.
     * Row r starts at r * columns, its first shownLength[r] cells only.
     */
    private var shownText = IntArray(0)
    private var shownStyle = LongArray(0)
    private var shownLength = IntArray(0)

    /* The default colors follow the phone theme, the palette does not. */
    private val foreground = context.themeColor(android.R.attr.textColorPrimary)
    private val background = context.themeColor(android.R.attr.colorBackground)
    private var defaultFg = foreground
    private var defaultBg = background
    /*
     * xterm's palette is made for a dark background: on a light one, the
     * colors too pale to read on it are darkened, for text on the screen's
     * own background only.
     */
    private val onLight = Color.luminance(background) > 0.5f
    private val readable = if (onLight) IntArray(256) { darkened(PALETTE[it], background) } else PALETTE
    private val selectionColor = context.selectedColor()
    /* The colors of a cell, set by cellColors. */
    private var cellFg = 0
    private var cellBg = 0

    /* Lines scrolled back into the history. */
    private var scrollOffset = 0
    private var lastHistoryAdded = 0L
    private var scrollRemainder = 0f

    /* Selection between two cells, rows are terminal rows, negative in the history. */
    private var hasSelection = false
    /* Back clears a selection first, as in a text field, registered while there is one. */
    private val clearOnBack = OnBackInvokedCallback { clearSelection() }
    private var backWatched = false
    private var dragging = false
    private var anchorX = 0
    private var anchorY = 0
    private var pointX = 0
    private var pointY = 0
    /* Made on the alternate screen, whose lines never go into the history. */
    private var selectionOnAlt = false
    private var actionMode: ActionMode? = null

    /* A fling through the history, stopped by the next touch. */
    private val flinger = OverScroller(context)
    private var flingY = 0
    /* Whether it goes back into the history. */
    private var flingBack = false
    private val fling = object : Runnable {
        override fun run() {
            val t = session?.terminal ?: return
            val (alt, history) = synchronized(t) { Pair(t.isAltScreen, t.historySize) }
            /* A program may have switched screens meanwhile, scrolling would send it keys. */
            if (alt || !flinger.computeScrollOffset()) {
                flinger.forceFinished(true)
                return
            }
            val y = flinger.currY
            scrollLines((flingY - y).toFloat(), false)
            flingY = y
            /* Nothing more to scroll at the end it goes to. */
            if (if (flingBack) scrollOffset >= history else scrollOffset == 0) flinger.forceFinished(true)
            else postOnAnimation(this)
        }
    }

    private fun stopFling() {
        flinger.forceFinished(true)
        removeCallbacks(fling)
    }

    /* A touch that stopped a fling is no tap: it neither shows the keyboard nor clears a selection. */
    private var stoppedFling = false
    /* Nor is a pinch, once a finger is lifted, a fling for the one left. */
    private var pinched = false
    /*
     * A tap right after the one stopping a fling makes a double tap of
     * them, still a tap if it lifts where it went down.
     */
    private var tapAfterFling = false
    private var tapX = 0f
    private var tapY = 0f

    private val gestures = GestureDetector(context, object : GestureDetector.SimpleOnGestureListener() {
        override fun onDown(e: MotionEvent): Boolean {
            stoppedFling = !flinger.isFinished
            pinched = false
            stopFling()
            return true
        }

        /* Not on the alternate screen, where scrolling sends cursor keys to the program. */
        override fun onFling(e1: MotionEvent?, e2: MotionEvent, vx: Float, vy: Float): Boolean {
            val t = session?.terminal ?: return false
            if (pinched || synchronized(t) { t.isAltScreen }) return false
            stopFling()
            flingY = 0
            flingBack = vy > 0
            flinger.fling(0, 0, 0, vy.toInt(), 0, 0, Int.MIN_VALUE, Int.MAX_VALUE)
            postOnAnimation(fling)
            return true
        }

        override fun onSingleTapUp(e: MotionEvent): Boolean {
            if (!stoppedFling) performClick()
            return true
        }

        /*
         * Called for the second touch of a double tap before onDown(), which
         * still tells about the first. A long press takes its lift, see
         * onTouchEvent(), and a quick scale its moves.
         */
        override fun onDoubleTapEvent(e: MotionEvent): Boolean {
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    tapAfterFling = stoppedFling
                    tapX = e.x
                    tapY = e.y
                }
                MotionEvent.ACTION_UP -> if (tapAfterFling && hypot(e.x - tapX, e.y - tapY) <= touchSlop) performClick()
            }
            return true
        }

        override fun onScroll(e1: MotionEvent?, e2: MotionEvent, dx: Float, dy: Float): Boolean {
            scrollLines(dy)
            return true
        }

        override fun onLongPress(e: MotionEvent) {
            if (session == null) return
            performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
            actionMode?.finish()
            val (x, y) = cellAt(e)
            val t = session?.terminal ?: return
            selectionOnAlt = synchronized(t) { t.isAltScreen }
            anchorX = x
            anchorY = y
            pointX = x
            pointY = y
            hasSelection = true
            dragging = true
            watchBack(true)
            invalidate()
        }
    })

    private val scaler = ScaleGestureDetector(context, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
        override fun onScaleBegin(d: ScaleGestureDetector): Boolean {
            pinched = true
            return true
        }

        override fun onScale(d: ScaleGestureDetector): Boolean {
            setFontSize(fontSize * d.scaleFactor)
            return true
        }

        override fun onScaleEnd(d: ScaleGestureDetector) {
            prefs.edit().putFloat(PREF_FONT_SIZE, fontSize).apply()
        }
    })

    init {
        updateMetrics()
        /* It darkens the whole screen once a physical keyboard moved the focus, the cursor shows where typing goes. */
        defaultFocusHighlightEnabled = false
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        resizeTerminal()
    }

    override fun onDraw(canvas: Canvas) {
        val s = session
        if (s == null) {
            canvas.drawColor(background)
            return
        }
        val t = s.terminal
        val columns: Int
        val rows: Int
        val cursorX: Int
        val cursorY: Int
        val lost: Boolean
        synchronized(t) {
            /* Reverse video swaps the colours of the screen and of cells without their own. */
            defaultFg = if (t.reverseVideo) background else foreground
            defaultBg = if (t.reverseVideo) foreground else background
            followHistory(t)
            scrollOffset = scrollOffset.coerceIn(0, t.historySize)
            columns = t.columns
            rows = t.rows
            fitShown(columns, rows)
            for (r in 0 until rows) {
                val row = t.row(r - scrollOffset)
                val n = minOf(row.columns, columns)
                row.text.copyInto(shownText, r * columns, 0, n)
                /* A history row may keep fewer styles than cells, the others are the default. */
                val styled = minOf(n, row.style.size)
                row.style.copyInto(shownStyle, r * columns, 0, styled)
                shownStyle.fill(TextStyle.NORMAL, r * columns + styled, r * columns + n)
                shownLength[r] = n
            }
            val cursor = scrollOffset == 0 && t.cursorVisible && s.isRunning
            cursorX = if (cursor) t.cursorX else -1
            cursorY = t.cursorY
            lost = selectionLost(t)
        }
        canvas.drawColor(defaultBg)
        for (r in 0 until rows)
            drawRow(canvas, r * columns, shownLength[r], (r * cellHeight).toFloat())
        if (cursorX >= 0) drawCursor(canvas, cursorY * columns, shownLength[cursorY], cursorX, cursorY)
        if (hasSelection && !lost) drawSelection(canvas, columns, rows)
        if (lost) post { clearSelection() }
    }

    /* Room for the rows shown, made again only when the terminal grows. */
    private fun fitShown(columns: Int, rows: Int) {
        if (shownText.size < rows * columns) {
            shownText = IntArray(rows * columns)
            shownStyle = LongArray(rows * columns)
        }
        if (shownLength.size < rows) shownLength = IntArray(rows)
    }

    /* The program switched screens, the text selected is no longer shown. Called with t locked. */
    private fun selectionLost(t: Terminal): Boolean = hasSelection && t.isAltScreen != selectionOnAlt

    /* The n cells of a shown row from base. */
    private fun drawRow(canvas: Canvas, base: Int, n: Int, top: Float) {
        var x = 0
        while (x < n) {
            val style = shownStyle[base + x]
            var end = x + 1
            while (end < n && shownStyle[base + end] == style) end++
            drawRun(canvas, base, x, end, style, top)
            x = end
        }
    }

    private fun drawRun(canvas: Canvas, base: Int, from: Int, to: Int, style: Long, top: Float) {
        val flags = TextStyle.flags(style)
        cellColors(style)
        val fg = cellFg
        val bg = cellBg
        if (bg != defaultBg) {
            setPaint(bg, 0)
            canvas.drawRect(from * cellWidth, top, to * cellWidth, top + cellHeight, paint)
        }
        if (flags and TextStyle.INVISIBLE != 0) return
        setPaint(fg, flags)
        val y = top + baseline
        var start = from
        var count = 0
        /* Blanks at the ends of a run are not laid out, they show nothing but a line through or under them. */
        val lined = flags and (TextStyle.UNDERLINE or TextStyle.STRIKETHROUGH) != 0
        var end = to
        if (!lined) while (end > from && isBlank(shownText[base + end - 1])) end--
        for (i in from until end) {
            val c = shownText[base + i]
            if (c == 0 || c in 0x20..0x7e) {
                if (count == 0 && !lined && isBlank(c)) continue
                if (count == runChars.size) {
                    canvas.drawText(runChars, 0, count, start * cellWidth, y, paint)
                    count = 0
                }
                if (count == 0) start = i
                runChars[count++] = if (c == 0) ' ' else c.toChar()
                continue
            }
            if (count > 0) {
                canvas.drawText(runChars, 0, count, start * cellWidth, y, paint)
                count = 0
            }
            if (c == TerminalRow.WIDE_TAIL) continue
            val len = Character.toChars(c, oneChar, 0)
            canvas.drawText(oneChar, 0, len, i * cellWidth, y, paint)
        }
        if (count > 0) canvas.drawText(runChars, 0, count, start * cellWidth, y, paint)
    }

    private fun isBlank(c: Int): Boolean = c == 0 || c == 0x20

    /* Sets cellFg and cellBg to the colors a cell of this style is drawn in. */
    private fun cellColors(style: Long) {
        val flags = TextStyle.flags(style)
        val plain = flags and TextStyle.INVERSE == 0 && TextStyle.bg(style) == TextStyle.COLOR_DEFAULT &&
            defaultBg == background
        val fg = color(TextStyle.fg(style), defaultFg, if (plain) readable else PALETTE)
        val bg = color(TextStyle.bg(style), defaultBg)
        val inverse = flags and TextStyle.INVERSE != 0
        cellFg = if (inverse) bg else fg
        cellBg = if (inverse) fg else bg
    }

    /* On the row of n cells from base. */
    private fun drawCursor(canvas: Canvas, base: Int, n: Int, cursorX: Int, y: Int) {
        if (cursorX >= n) return
        /* On a wide character, the cursor covers both its cells, as in xterm. */
        val x = if (isTail(base, n, cursorX)) cursorX - 1 else cursorX
        val cells = if (isTail(base, n, x + 1)) 2 else 1
        val left = x * cellWidth
        val top = (y * cellHeight).toFloat()
        /*
         * The cell in reverse video. A blank cell erased by a program keeps
         * its background but not its foreground, which may not stand out
         * of it: black or white then.
         */
        cellColors(shownStyle[base + x])
        var block = cellFg
        if (contrast(block, cellBg) < CURSOR_CONTRAST)
            block = if (contrast(Color.BLACK, cellBg) > contrast(Color.WHITE, cellBg)) Color.BLACK else Color.WHITE
        setPaint(block, 0)
        canvas.drawRect(left, top, left + cells * cellWidth, top + cellHeight, paint)
        val c = shownText[base + x]
        if (c > 0x20) {
            setPaint(cellBg, 0)
            val len = Character.toChars(c, oneChar, 0)
            canvas.drawText(oneChar, 0, len, left, top + baseline, paint)
        }
    }

    /* Whether cell x of the n of a shown row from base is the right half of a wide character. */
    private fun isTail(base: Int, n: Int, x: Int): Boolean =
        x in 1 until n && shownText[base + x] == TerminalRow.WIDE_TAIL

    private fun drawSelection(canvas: Canvas, columns: Int, rows: Int) {
        val (sx, sy, ex, ey) = selection()
        setPaint(selectionColor, 0)
        for (r in 0 until rows) {
            val y = r - scrollOffset
            if (y < sy || y > ey) continue
            var from = if (y == sy) sx else 0
            var to = if (y == ey) ex + 1 else columns
            /* All of a wide character at either end, as it is copied. */
            if (isTail(r * columns, shownLength[r], from)) from--
            if (isTail(r * columns, shownLength[r], to)) to++
            val top = (r * cellHeight).toFloat()
            canvas.drawRect(from * cellWidth, top, to * cellWidth, top + cellHeight, paint)
        }
    }

    private fun setPaint(color: Int, flags: Int) {
        paint.color = color
        if (flags and TextStyle.DIM != 0) paint.alpha = DIM_ALPHA
        paint.isFakeBoldText = flags and TextStyle.BOLD != 0
        paint.textSkewX = if (flags and TextStyle.ITALIC != 0) ITALIC_SKEW else 0f
        paint.isUnderlineText = flags and TextStyle.UNDERLINE != 0
        paint.isStrikeThruText = flags and TextStyle.STRIKETHROUGH != 0
    }

    private fun color(c: Int, default: Int, palette: IntArray = PALETTE): Int = when {
        c == TextStyle.COLOR_DEFAULT -> default
        c and TextStyle.COLOR_RGB != 0 -> Color.BLACK or (c and 0xffffff)
        else -> palette[c and 0xff]
    }

    /* The cell size is in pixels, a new display size changes it. */
    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        updateMetrics()
        resizeTerminal()
        invalidate()
    }

    private fun updateMetrics() {
        paint.textSize = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, fontSize, resources.displayMetrics)
        cellWidth = paint.measureText("M")
        val fm = paint.fontMetricsInt
        cellHeight = fm.descent - fm.ascent
        baseline = -fm.ascent
    }

    private fun setFontSize(size: Float) {
        val s = size.coerceIn(MIN_FONT_SIZE, MAX_FONT_SIZE)
        if (s == fontSize) return
        fontSize = s
        updateMetrics()
        resizeTerminal()
        invalidate()
    }

    /** Give the session the size of this view again, another may have resized it. */
    fun refit() {
        resizeTerminal()
    }

    private fun resizeTerminal() {
        if (width == 0 || height == 0) return
        val columns = maxOf(1, (width / cellWidth).toInt())
        val rows = maxOf(1, height / cellHeight)
        session?.resize(columns, rows)
        /* New sessions start at this size, see SessionService. */
        if (savesSize && (prefs.getInt(PREF_COLUMNS, 0) != columns || prefs.getInt(PREF_ROWS, 0) != rows))
            prefs.edit().putInt(PREF_COLUMNS, columns).putInt(PREF_ROWS, rows).apply()
    }

    /*
     * Lines going into the history move the text up: keep a scrolled back
     * view and the selection on the text they showed. Called with t locked.
     */
    private fun followHistory(t: Terminal) {
        val added = (t.historyAdded - lastHistoryAdded).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
        lastHistoryAdded = t.historyAdded
        if (added == 0) return
        if (scrollOffset > 0) scrollOffset += added
        /* Main screen lines, even pushed by a resize on the alternate screen, where a selection stays. */
        if (hasSelection && !selectionOnAlt) {
            /* Not wrapping around: rows that far up have left the history, see Terminal.text(). */
            anchorY = (anchorY.toLong() - added).coerceAtLeast(Int.MIN_VALUE.toLong()).toInt()
            pointY = (pointY.toLong() - added).coerceAtLeast(Int.MIN_VALUE.toLong()).toInt()
        }
    }

    private fun cellAt(e: MotionEvent): Pair<Int, Int> {
        val t = session?.terminal ?: return Pair(0, 0)
        val (columns, rows) = synchronized(t) {
            followHistory(t)
            Pair(t.columns, t.rows)
        }
        val x = (e.x / cellWidth).toInt().coerceIn(0, columns - 1)
        val y = (e.y / cellHeight).toInt().coerceIn(0, rows - 1) - scrollOffset
        return Pair(x, y)
    }

    /* Selection ordered as start x, start y, end x, end y. */
    private fun selection(): IntArray =
        if (anchorY < pointY || anchorY == pointY && anchorX <= pointX) intArrayOf(anchorX, anchorY, pointX, pointY)
        else intArrayOf(pointX, pointY, anchorX, anchorY)

    private fun clearSelection() {
        hasSelection = false
        watchBack(false)
        dragging = false
        val mode = actionMode
        actionMode = null
        mode?.finish()
        invalidate()
    }

    /* The latest callback of a priority comes first, before that of the screen. */
    private fun watchBack(on: Boolean) {
        if (on == backWatched) return
        val dispatcher = findOnBackInvokedDispatcher() ?: return
        if (on) dispatcher.registerOnBackInvokedCallback(OnBackInvokedDispatcher.PRIORITY_DEFAULT, clearOnBack)
        else dispatcher.unregisterOnBackInvokedCallback(clearOnBack)
        backWatched = on
    }

    override fun onDetachedFromWindow() {
        stopFling()
        watchBack(false)
        super.onDetachedFromWindow()
    }

    /*
     * Hidden itself, as the terminal of the file browser, its selection
     * would take a Back nobody sees. Not when the screen is left, which
     * hides the whole window.
     */
    override fun onVisibilityChanged(changedView: View, visibility: Int) {
        super.onVisibilityChanged(changedView, visibility)
        if (changedView === this && visibility != VISIBLE && hasSelection) clearSelection()
    }

    private fun showSelectionMenu() {
        actionMode = startActionMode(object : ActionMode.Callback2() {
            override fun onCreateActionMode(mode: ActionMode, menu: Menu): Boolean {
                menu.add(Menu.NONE, MENU_COPY, 0, R.string.copy)
                menu.add(Menu.NONE, MENU_PASTE, 1, R.string.paste)
                return true
            }

            override fun onPrepareActionMode(mode: ActionMode, menu: Menu): Boolean = false

            override fun onActionItemClicked(mode: ActionMode, item: MenuItem): Boolean {
                when (item.itemId) {
                    MENU_COPY -> copySelection()
                    MENU_PASTE -> paste()
                }
                mode.finish()
                switched()
                return true
            }

            override fun onDestroyActionMode(mode: ActionMode) {
                if (actionMode === mode) {
                    actionMode = null
                    clearSelection()
                }
            }

            override fun onGetContentRect(mode: ActionMode, view: View, outRect: Rect) {
                val (sx, sy, ex, ey) = selection()
                val top = (sy + scrollOffset) * cellHeight
                val bottom = (ey + scrollOffset + 1) * cellHeight
                val left = if (sy == ey) (sx * cellWidth).toInt() else 0
                val right = if (sy == ey) ((ex + 1) * cellWidth).toInt() else width
                outRect.set(left, top.coerceAtLeast(0), right, bottom.coerceAtMost(height))
            }
        }, ActionMode.TYPE_FLOATING)
    }

    private fun copySelection() {
        val t = session?.terminal ?: return
        val text = synchronized(t) {
            followHistory(t)
            if (selectionLost(t)) return
            val (sx, sy, ex, ey) = selection()
            t.text(sy, sx, ey, ex)
        }
        val clipboard = context.getSystemService(ClipboardManager::class.java)
        try {
            clipboard.setPrimaryClip(ClipData.newPlainText(context.getString(R.string.app_name), text))
        } catch (_: RuntimeException) {
            /* Over the binder limit, about 1 MB, the clipboard service refuses it. */
            context.toast(context.getString(R.string.copy_too_large))
        }
    }

    /** Send the clipboard, bracketed when the program asked for it. */
    fun paste() {
        val clipboard = context.getSystemService(ClipboardManager::class.java)
        val clip = clipboard.primaryClip ?: return
        if (clip.itemCount == 0) return
        /* Its text only: a clip naming a file would have it read whole, on the UI thread. */
        pasteText(clip.getItemAt(0).text?.toString() ?: return)
    }

    private fun pasteText(text: String) {
        /* Nothing goes to an ended session, a lone newline would close it. */
        if (session?.isRunning != true) return
        val t = session?.terminal ?: return
        /*
         * Control characters but tab and newline become spaces, more than
         * xterm replaces by default: ^C or ^Z would reach the remote
         * terminal as signals, ESC could end a bracketed paste early or
         * start a sequence.
         */
        var s = text.replace("\r\n", "\r").replace('\n', '\r').replace(PASTE_CONTROLS, " ")
        if (synchronized(t) { t.bracketedPaste })
            s = "\u001b[200~$s\u001b[201~"
        if (!send(s)) context.toast(context.getString(R.string.paste_too_large))
    }

    override fun performClick(): Boolean {
        super.performClick()
        if (hasSelection) clearSelection() else showKeyboard()
        return true
    }

    override fun onTouchEvent(e: MotionEvent): Boolean {
        scaler.onTouchEvent(e)
        if (dragging) {
            when (e.actionMasked) {
                MotionEvent.ACTION_MOVE -> {
                    val (x, y) = cellAt(e)
                    if (x != pointX || y != pointY) {
                        pointX = x
                        pointY = y
                        invalidate()
                    }
                }
                MotionEvent.ACTION_UP -> {
                    dragging = false
                    showSelectionMenu()
                }
                MotionEvent.ACTION_CANCEL -> clearSelection()
            }
            return true
        }
        if (!scaler.isInProgress) gestures.onTouchEvent(e)
        return true
    }

    /* Through the history, or with keys on the alternate screen, which a fling never sends. */
    private fun scrollLines(dy: Float, keys: Boolean = true) {
        val t = session?.terminal ?: return
        scrollRemainder += dy
        val lines = (scrollRemainder / cellHeight).toInt()
        if (lines == 0) return
        scrollRemainder -= lines * cellHeight
        val (alt, history) = synchronized(t) { Pair(t.isAltScreen, t.historySize) }
        if (alt) {
            if (!keys) return
            /* Full screen programs scroll with the cursor keys. */
            repeat(abs(lines)) { sendKey(if (lines > 0) Key.DOWN else Key.UP, 0) }
        } else {
            scrollOffset = (scrollOffset - lines).coerceIn(0, history)
            invalidate()
        }
    }

    fun showKeyboard() {
        requestFocus()
        context.getSystemService(InputMethodManager::class.java).showSoftInput(this, 0)
    }

    fun toggleKeyboard() {
        val controller = windowInsetsController ?: return
        if (rootWindowInsets?.isVisible(WindowInsets.Type.ime()) == true) {
            controller.hide(WindowInsets.Type.ime())
        } else {
            showKeyboard()
        }
    }

    override fun onExtraKey(action: ExtraKeysView.Action, mods: Int) {
        when (action) {
            is ExtraKeysView.Action.Special -> sendKey(action.key, mods)
            is ExtraKeysView.Action.Text -> typeText(action.text, mods)
            is ExtraKeysView.Action.Modifier -> {}
        }
    }

    /*
     * Android names the accent of a dead key with a modifier letter, ˆ for
     * the ^ key, which typed alone means the ASCII one, as for ~ and `.
     */
    private fun plainAccent(c: Int): Int = when (c) {
        0x02c6 -> '^'.code
        0x02dc -> '~'.code
        0x02cb -> '`'.code
        else -> c
    }

    private fun sendKey(key: Key, mods: Int) {
        val t = session?.terminal ?: return
        send(KeyEncoder.encode(key, mods, synchronized(t) { t.applicationCursorKeys }))
    }

    /* Latched CTRL and ALT apply to the first character, a keyboard may send a whole word. */
    private fun typeText(s: String, mods: Int) {
        val sb = StringBuilder()
        var i = 0
        while (i < s.length) {
            val c = s.codePointAt(i)
            sb.append(KeyEncoder.encode(if (c == '\n'.code) '\r'.code else c, if (i == 0) mods else 0))
            i += Character.charCount(c)
        }
        send(sb.toString())
    }

    /* False when the session could not take s, see Session.offer(). */
    private fun send(s: String): Boolean {
        /* Anything sent, a special key or text from the soft keyboard, ends a dead key. */
        deadAccent = 0
        /* Typing goes back to the screen, a fling would take it away again. */
        stopFling()
        val session = session ?: return true
        if (!session.isRunning) {
            /* Enter alone, a paste holding a newline must not close the session. */
            if (s == "\r") {
                closedAt = SystemClock.uptimeMillis()
                onCloseRequest?.invoke()
            }
            return true
        }
        /* The second Enter of a quick double one is not for the session shown after the close. */
        if (closedAt > SystemClock.uptimeMillis() - ViewConfiguration.getDoubleTapTimeout()) return true
        if (scrollOffset != 0) {
            scrollOffset = 0
            invalidate()
        }
        return session.offer(s.toByteArray())
    }

    override fun onCheckIsTextEditor(): Boolean = true

    override fun onCreateInputConnection(outAttrs: EditorInfo): InputConnection {
        outAttrs.inputType = InputType.TYPE_CLASS_TEXT or
            InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD or
            InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
        /* Passwords are typed here too, at ssh or sudo prompts: nothing for the keyboard to learn. */
        outAttrs.imeOptions = EditorInfo.IME_FLAG_NO_FULLSCREEN or EditorInfo.IME_FLAG_NO_EXTRACT_UI or
            EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING or EditorInfo.IME_ACTION_NONE
        return object : BaseInputConnection(this, true) {
            override fun commitText(text: CharSequence, newCursorPosition: Int): Boolean {
                super.commitText(text, newCursorPosition)
                flush()
                return true
            }

            override fun finishComposingText(): Boolean {
                super.finishComposingText()
                flush()
                return true
            }

            override fun deleteSurroundingText(beforeLength: Int, afterLength: Int): Boolean {
                if (editable?.isNotEmpty() == true)
                    return super.deleteSurroundingText(beforeLength, afterLength)
                /* Latched CTRL and ALT apply to the first one, as for the Backspace key. */
                val mods = extraKeys?.consumeModifiers() ?: 0
                repeat(beforeLength) { sendKey(Key.BACKSPACE, if (it == 0) mods else 0) }
                return true
            }

            private fun flush() {
                val e = editable ?: return
                val s = e.toString()
                e.clear()
                if (s.isEmpty()) return
                val mods = extraKeys?.consumeModifiers() ?: 0
                /*
                 * Lines committed at once come from the keyboard's clipboard,
                 * they go as a paste. Other text, a word typed by gesture for
                 * one, has no control character to send either.
                 */
                when {
                    s.length > 1 && (s.contains('\n') || s.contains('\r')) -> pasteText(s)
                    s.length > 1 -> typeText(s.replace(PASTE_CONTROLS, " "), mods)
                    else -> typeText(s, mods)
                }
            }
        }
    }

    /*
     * Ctrl-Space, which sets the mark in Emacs and is a prefix for tmux:
     * from Android 15 on a soft keyboard on the screen takes it to switch
     * languages. Taken before it gets there, but not its release, or that
     * one may see Ctrl-Shift alone, its shortcut to the next keyboard.
     */
    override fun onKeyPreIme(keyCode: Int, event: KeyEvent): Boolean {
        if (keyCode == KeyEvent.KEYCODE_SPACE && event.isCtrlPressed && event.action == KeyEvent.ACTION_DOWN)
            return onKeyDown(keyCode, event)
        return super.onKeyPreIme(keyCode, event)
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        if (session == null) return super.onKeyDown(keyCode, event)
        /*
         * The repeats of a key held since it closed a session, see send().
         * Not a first press: a keyboard may leave its down time at 0.
         */
        if (event.repeatCount > 0 && event.downTime <= closedAt && (KEYS[keyCode] != null || event.unicodeChar != 0))
            return true
        var mods = 0
        if (event.isShiftPressed) mods = mods or KeyEncoder.SHIFT
        if (event.isAltPressed) mods = mods or KeyEncoder.ALT
        if (event.isCtrlPressed) mods = mods or KeyEncoder.CTRL
        val key = KEYS[keyCode]
        if (key != null) {
            sendKey(key, mods or (extraKeys?.consumeModifiers() ?: 0))
            return true
        }
        /*
         * Right Alt is AltGr on many layouts: when it makes a character of
         * its own, type that and leave Alt to left Alt only.
         */
        val meta = event.metaState and KeyEvent.META_CTRL_MASK.inv()
        var c = event.getUnicodeChar(meta and KeyEvent.META_ALT_MASK.inv())
        if (meta and KeyEvent.META_ALT_RIGHT_ON != 0) {
            val altGr = event.getUnicodeChar(meta and KeyEvent.META_ALT_LEFT_ON.inv())
            if (altGr != 0 && altGr != c) {
                c = altGr
                if (meta and KeyEvent.META_ALT_LEFT_ON == 0) mods = mods and KeyEncoder.ALT.inv()
            }
        }
        if (c == 0) return super.onKeyDown(keyCode, event)
        val modified = (mods or (extraKeys?.latched ?: 0)) and (KeyEncoder.CTRL or KeyEncoder.ALT) != 0
        /*
         * A layout such as Russian or Greek gives letters Ctrl and Alt do
         * not apply to: the Latin letter of the key is taken then, Ctrl-C
         * stays an interrupt. A dead key, whose flag makes c negative, is
         * left to what follows.
         */
        if (modified && c > 0x7f && keyCode in KeyEvent.KEYCODE_A..KeyEvent.KEYCODE_Z)
            c = (if (event.isShiftPressed != event.isCapsLockOn) 'A' else 'a').code + keyCode - KeyEvent.KEYCODE_A
        /*
         * A dead key, ^ on many layouts, combines with the next one, a
         * space giving it alone. With Ctrl or Alt it is the accent itself,
         * and a key with them is not combined: Ctrl-C stays an interrupt.
         */
        if (c and KeyCharacterMap.COMBINING_ACCENT != 0) {
            if (modified) {
                c = plainAccent(c and KeyCharacterMap.COMBINING_ACCENT_MASK)
            } else {
                /* A second one combines with the first, ^^ gives ^, or sends it and waits itself. */
                val accent = c and KeyCharacterMap.COMBINING_ACCENT_MASK
                val pending = deadAccent
                if (pending != 0) {
                    val composed = KeyCharacterMap.getDeadChar(pending, accent)
                    send(KeyEncoder.encode(plainAccent(if (composed != 0) composed else pending), 0))
                    if (composed != 0) return true
                }
                deadAccent = accent
                return true
            }
        }
        if (deadAccent != 0 && !modified) {
            val composed = KeyCharacterMap.getDeadChar(deadAccent, c)
            if (composed != 0) c = plainAccent(composed) else send(KeyEncoder.encode(plainAccent(deadAccent), 0))
            deadAccent = 0
        }
        mods = (mods or (extraKeys?.consumeModifiers() ?: 0)) and KeyEncoder.SHIFT.inv()
        send(KeyEncoder.encode(c, mods))
        return true
    }

    companion object {
        private val PASTE_CONTROLS = Regex("[\\x00-\\x08\\x0b\\x0c\\x0e-\\x1f\\x7f]")
        const val PREFS = "terminal"
        const val PREF_COLUMNS = "columns"
        const val PREF_ROWS = "rows"
        const val PREF_FONT_SIZE = "font_size"
        private const val DEFAULT_FONT_SIZE = 12f
        const val MIN_FONT_SIZE = 6f
        const val MAX_FONT_SIZE = 40f
        private const val DIM_ALPHA = 0x99
        private const val ITALIC_SKEW = -0.25f
        private const val MENU_COPY = 1
        private const val MENU_PASTE = 2
        /* The contrast WCAG asks of text, 4.5:1. */
        private const val MIN_CONTRAST = 4.5f
        /* The contrast WCAG asks of graphics such as the cursor, 3:1. */
        private const val CURSOR_CONTRAST = 3f
        private const val DARKEN = 0.9f

        /* The WCAG contrast ratio of two colors, from 1 to 21. */
        private fun contrast(a: Int, b: Int): Float {
            val la = Color.luminance(a) + 0.05f
            val lb = Color.luminance(b) + 0.05f
            return if (la > lb) la / lb else lb / la
        }

        /* c, darkened until it reads on background. */
        private fun darkened(c: Int, background: Int): Int {
            var color = c
            while (contrast(color, background) < MIN_CONTRAST && color != Color.BLACK)
                color = Color.rgb((Color.red(color) * DARKEN).toInt(), (Color.green(color) * DARKEN).toInt(),
                    (Color.blue(color) * DARKEN).toInt())
            return color
        }

        private val KEYS = mapOf(
            KeyEvent.KEYCODE_DPAD_UP to Key.UP,
            KeyEvent.KEYCODE_DPAD_DOWN to Key.DOWN,
            KeyEvent.KEYCODE_DPAD_LEFT to Key.LEFT,
            KeyEvent.KEYCODE_DPAD_RIGHT to Key.RIGHT,
            KeyEvent.KEYCODE_MOVE_HOME to Key.HOME,
            KeyEvent.KEYCODE_MOVE_END to Key.END,
            KeyEvent.KEYCODE_PAGE_UP to Key.PAGE_UP,
            KeyEvent.KEYCODE_PAGE_DOWN to Key.PAGE_DOWN,
            KeyEvent.KEYCODE_INSERT to Key.INSERT,
            KeyEvent.KEYCODE_FORWARD_DEL to Key.DELETE,
            KeyEvent.KEYCODE_TAB to Key.TAB,
            KeyEvent.KEYCODE_ESCAPE to Key.ESCAPE,
            KeyEvent.KEYCODE_ENTER to Key.ENTER,
            KeyEvent.KEYCODE_NUMPAD_ENTER to Key.ENTER,
            KeyEvent.KEYCODE_DEL to Key.BACKSPACE,
            KeyEvent.KEYCODE_F1 to Key.F1,
            KeyEvent.KEYCODE_F2 to Key.F2,
            KeyEvent.KEYCODE_F3 to Key.F3,
            KeyEvent.KEYCODE_F4 to Key.F4,
            KeyEvent.KEYCODE_F5 to Key.F5,
            KeyEvent.KEYCODE_F6 to Key.F6,
            KeyEvent.KEYCODE_F7 to Key.F7,
            KeyEvent.KEYCODE_F8 to Key.F8,
            KeyEvent.KEYCODE_F9 to Key.F9,
            KeyEvent.KEYCODE_F10 to Key.F10,
            KeyEvent.KEYCODE_F11 to Key.F11,
            KeyEvent.KEYCODE_F12 to Key.F12,
        )

        /* xterm colors: 16 base colors, a 6x6x6 cube and 24 grays. */
        private val PALETTE = IntArray(256).also { p ->
            val base = intArrayOf(
                0x000000, 0xcd0000, 0x00cd00, 0xcdcd00, 0x0000ee, 0xcd00cd, 0x00cdcd, 0xe5e5e5,
                0x7f7f7f, 0xff0000, 0x00ff00, 0xffff00, 0x5c5cff, 0xff00ff, 0x00ffff, 0xffffff,
            )
            for (i in 0 until 16) p[i] = Color.BLACK or base[i]
            val steps = intArrayOf(0, 95, 135, 175, 215, 255)
            for (i in 0 until 216) p[16 + i] = Color.rgb(steps[i / 36], steps[i / 6 % 6], steps[i % 6])
            for (i in 0 until 24) {
                val v = 8 + 10 * i
                p[232 + i] = Color.rgb(v, v, v)
            }
        }
    }
}
