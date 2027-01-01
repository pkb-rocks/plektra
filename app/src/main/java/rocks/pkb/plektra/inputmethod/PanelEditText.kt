package rocks.pkb.plektra.inputmethod

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.view.MotionEvent
import android.view.ViewConfiguration
import androidx.appcompat.widget.AppCompatEditText
import kotlin.math.abs

/** The IME popup deliberately leaves window focus with the host. Android hides its native caret there. */
internal open class PanelEditText(context: Context) : AppCompatEditText(context) {
    private val marker = Paint()
    private val selection = Path()
    private val slop = ViewConfiguration.get(context).scaledTouchSlop
    private var downX = 0f
    private var downY = 0f
    private var tap = false
    private var localFocus = false
    var onActivate: (() -> Unit)? = null

    fun capture(focused: Boolean) {
        localFocus = focused && !showSoftInputOnFocus
        isCursorVisible = focused && !localFocus
        if (focused) {
            requestFocus()
            post {
                if (localFocus && selectionEnd >= 0) bringPointIntoView(selectionEnd)
            }
        } else {
            clearFocus()
        }
        invalidate()
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (showSoftInputOnFocus) return super.onTouchEvent(event)
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                // Android may consume the first tap to acquire focus without producing a click.
                onActivate?.invoke()
                downX = event.x
                downY = event.y
                tap = true
            }
            MotionEvent.ACTION_MOVE -> if (abs(event.x - downX) > slop || abs(event.y - downY) > slop) tap = false
            MotionEvent.ACTION_POINTER_DOWN, MotionEvent.ACTION_CANCEL -> tap = false
        }
        val handled = super.onTouchEvent(event)
        if (event.actionMasked == MotionEvent.ACTION_UP && tap && localFocus &&
            event.eventTime - event.downTime < ViewConfiguration.getLongPressTimeout()
        ) {
            val offset = getOffsetForPosition(event.x, event.y)
            if (offset >= 0) setSelection(offset)
        }
        return handled
    }

    override fun onSelectionChanged(selStart: Int, selEnd: Int) {
        super.onSelectionChanged(selStart, selEnd)
        if (localFocus) invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (!localFocus) return
        val lines = layout ?: return
        val start = selectionStart
        val end = selectionEnd
        if (start !in 0..lines.text.length || end !in 0..lines.text.length) return
        // View.draw already accounts for scroll. Clip in content coordinates and use the same
        // origin as TextView's layout, including compound padding.
        val left = scrollX + compoundPaddingLeft
        val right = scrollX + width - compoundPaddingRight
        val thickness = 2f * resources.displayMetrics.density
        if (right - left < thickness) return
        val save = canvas.save()
        canvas.clipRect(left, scrollY + compoundPaddingTop, right, scrollY + height - compoundPaddingBottom)
        marker.color = currentTextColor
        if (start == end) {
            // Keep the insertion point steady while captured, including on E-Ink.
            val line = lines.getLineForOffset(end)
            val x = (totalPaddingLeft + lines.getPrimaryHorizontal(end) - thickness / 2)
                .coerceIn(left.toFloat(), right - thickness)
            canvas.drawRect(x, (totalPaddingTop + lines.getLineTop(line)).toFloat(),
                x + thickness, (totalPaddingTop + lines.getLineBottom(line)).toFloat(), marker)
        } else if (!hasWindowFocus() || !hasFocus()) {
            canvas.translate(totalPaddingLeft.toFloat(), totalPaddingTop.toFloat())
            lines.getSelectionPath(minOf(start, end), maxOf(start, end), selection)
            marker.alpha = 64
            canvas.drawPath(selection, marker)
        }
        canvas.restoreToCount(save)
    }
}
