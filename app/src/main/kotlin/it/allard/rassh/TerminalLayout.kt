package it.allard.rassh

import android.content.Context
import android.util.AttributeSet
import android.widget.LinearLayout

/*
 * The root of a screen with a terminal. onLow is told, before each
 * layout, whether the height the bars and the keyboard leave is too low
 * for more than the terminal and its keys, as in landscape with the
 * keyboard open.
 */
class TerminalLayout(context: Context, attrs: AttributeSet?) : LinearLayout(context, attrs) {
    var onLow: (Boolean) -> Unit = {}

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val height = MeasureSpec.getSize(heightMeasureSpec) - paddingTop - paddingBottom
        onLow(height < LOW * resources.displayMetrics.density)
        super.onMeasure(widthMeasureSpec, heightMeasureSpec)
    }

    companion object {
        /* In dp: a toolbar, two rows of keys and five lines. */
        private const val LOW = 224
    }
}
