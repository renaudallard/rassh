package it.allard.rassh

import android.content.Context
import android.content.res.Configuration
import android.graphics.Typeface
import android.os.Handler
import android.os.Looper
import android.util.AttributeSet
import android.util.TypedValue
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.TextView
import it.allard.rassh.terminal.KeyEncoder
import it.allard.rassh.terminal.KeyEncoder.Key

/** Keys missing from soft keyboards. Ctrl and Alt apply to the next key. */
class ExtraKeysView(context: Context, attrs: AttributeSet?) : LinearLayout(context, attrs) {
    sealed class Action {
        class Special(val key: Key) : Action()

        class Text(val text: String) : Action()

        class Modifier(val mask: Int) : Action()
    }

    fun interface Listener {
        /** action was pressed with mods, the KeyEncoder modifier bits. */
        fun onExtraKey(action: Action, mods: Int)
    }

    var listener: Listener? = null

    private var modifiers = 0
    private val modifierViews = mutableMapOf<Int, TextView>()
    private val handler = Handler(Looper.getMainLooper())
    private var repeater: Runnable? = null
    /* The key whose repeat runs, only lifting it stops the repeat. */
    private var repeatView: View? = null

    init {
        orientation = VERTICAL
        build()
    }

    /* Sizes are in pixels once made, the rows are made again for a new display or window size. */
    private fun build() {
        modifierViews.clear()
        /* With the bars, which the configuration leaves out before Android 15. */
        val window = context.getSystemService(WindowManager::class.java).currentWindowMetrics.bounds
        /* One row where they all fit and the terminal needs the height, as with a phone on its side. */
        val single = window.width() >= dp(WIDE) && window.height() < dp(HIGH)
        for (row in if (single) listOf(KEYS.keys) else ROWS) {
            val line = LinearLayout(context)
            line.orientation = HORIZONTAL
            for (label in row) line.addView(key(label, KEYS.getValue(label)), LayoutParams(0, dp(44), 1f))
            addView(line, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        }
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        stopRepeat()
        removeAllViews()
        build()
        refresh()
    }

    /** The pending modifiers, kept. */
    val latched: Int
        get() = modifiers

    /** Return the pending modifiers and release them. */
    fun consumeModifiers(): Int {
        val m = modifiers
        if (m != 0) {
            modifiers = 0
            refresh()
        }
        return m
    }

    override fun onDetachedFromWindow() {
        stopRepeat()
        super.onDetachedFromWindow()
    }

    private fun key(label: String, action: Action): TextView {
        val v = TextView(context)
        v.text = label
        v.gravity = Gravity.CENTER
        v.typeface = Typeface.MONOSPACE
        /* Smaller where a large text size would cut it. */
        v.maxLines = 1
        v.setAutoSizeTextTypeUniformWithConfiguration(6, 14, 1, TypedValue.COMPLEX_UNIT_SP)
        v.setTextColor(context.themeColor(android.R.attr.textColorPrimary))
        v.setBackgroundResource(R.drawable.key_background)
        v.isClickable = true
        v.contentDescription = label
        if (action is Action.Modifier) modifierViews[action.mask] = v
        v.setOnTouchListener { view, e ->
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    /* Pressed at once, Screen only knows a tap once it ends. */
                    if (view.isSecondTap(e.eventTime)) return@setOnTouchListener true
                    view.isPressed = true
                    view.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                    press(action, view)
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    view.isPressed = false
                    if (repeatView === view) stopRepeat()
                }
            }
            true
        }
        /* Touches never reach this, accessibility services click instead. */
        v.setOnClickListener {
            press(action, v)
            stopRepeat()
        }
        return v
    }

    private fun press(action: Action, view: View) {
        if (action is Action.Modifier) {
            modifiers = modifiers xor action.mask
            refresh()
            return
        }
        /* Keys pressed together each cancel the previous repeat, so none is orphaned. */
        stopRepeat()
        /* Repeats keep the modifiers of the first press. */
        val mods = consumeModifiers()
        listener?.onExtraKey(action, mods)
        if (action is Action.Special) {
            val r = object : Runnable {
                override fun run() {
                    listener?.onExtraKey(action, mods)
                    handler.postDelayed(this, REPEAT_INTERVAL)
                }
            }
            repeater = r
            repeatView = view
            handler.postDelayed(r, REPEAT_DELAY)
        }
    }

    private fun stopRepeat() {
        repeater?.let { handler.removeCallbacks(it) }
        repeater = null
        repeatView = null
    }

    private fun refresh() {
        for ((mask, v) in modifierViews) {
            if (modifiers and mask != 0) v.setBackgroundColor(context.selectedColor())
            else v.setBackgroundResource(R.drawable.key_background)
        }
    }

    private fun dp(n: Int): Int =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, n.toFloat(), resources.displayMetrics).toInt()

    companion object {
        /* In dp, about 40 for each key in one row. */
        private const val WIDE = 640
        /*
         * In dp. With the display sizes Android comes with, phones on their
         * side have up to 527, at the smallest, and tablets of 800 by default
         * 533, at the largest.
         */
        private const val HIGH = 530
        private const val REPEAT_DELAY = 400L
        private const val REPEAT_INTERVAL = 50L

        /* By label, in the order they have in one row. */
        private val KEYS = mapOf(
            "ESC" to Action.Special(Key.ESCAPE),
            "TAB" to Action.Special(Key.TAB),
            "CTRL" to Action.Modifier(KeyEncoder.CTRL),
            "ALT" to Action.Modifier(KeyEncoder.ALT),
            "/" to Action.Text("/"),
            "|" to Action.Text("|"),
            "-" to Action.Text("-"),
            "~" to Action.Text("~"),
            "HOME" to Action.Special(Key.HOME),
            "END" to Action.Special(Key.END),
            "PGUP" to Action.Special(Key.PAGE_UP),
            "PGDN" to Action.Special(Key.PAGE_DOWN),
            "←" to Action.Special(Key.LEFT),
            "↓" to Action.Special(Key.DOWN),
            "↑" to Action.Special(Key.UP),
            "→" to Action.Special(Key.RIGHT),
        )

        private val ROWS = listOf(
            listOf("ESC", "/", "|", "-", "HOME", "↑", "END", "PGUP"),
            listOf("TAB", "CTRL", "ALT", "~", "←", "↓", "→", "PGDN"),
        )
    }
}
