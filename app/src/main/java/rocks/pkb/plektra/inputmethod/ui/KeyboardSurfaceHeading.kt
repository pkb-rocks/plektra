package rocks.pkb.plektra.inputmethod.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect
import android.text.TextUtils
import android.util.TypedValue
import android.view.TouchDelegate
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.core.view.ViewCompat

/**
 * Compact left-aligned section heading for IME-contained keyboard surfaces
 * (such as clipboard history): title on the start, subtle divider line across
 * the middle, optional trailing [action] with a 48 dp touch target. All colors
 * come from [KeyboardThemeColors].
 */
class KeyboardSurfaceHeading(context: Context, title: CharSequence) : ViewGroup(context) {
    val titleView: TextView = TextView(context).apply {
        text = title
        maxLines = 2
        ellipsize = TextUtils.TruncateAt.END
        textSize = 13f
        rocks.pkb.plektra.ui.theme.PlektraFonts.apply(this, rocks.pkb.plektra.ui.theme.PlektraFonts.Weight.MEDIUM)
        ViewCompat.setAccessibilityHeading(this, true)
    }
    var action: View? = null
        set(value) {
            field?.let { removeView(it) }
            field = value
            value?.let { addView(it) }
            requestLayout()
        }

    private val linePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { strokeWidth = dp(1f).toFloat() }
    private val gap = dp(10f)
    private val minLine = dp(12f)

    init {
        setWillNotDraw(false)
        addView(titleView)
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
    }

    fun applyTheme(theme: KeyboardThemeColors?) {
        val text = theme?.textAndIcons ?: 0xFFFFFFFF.toInt()
        titleView.setTextColor(text)
        linePaint.color = theme?.divider ?: 0x66FFFFFF
        invalidate()
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val width = MeasureSpec.getSize(widthMeasureSpec)
        val unspecified = MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED)
        action?.measure(unspecified, unspecified)
        val actionWidth = action?.measuredWidth ?: 0
        val maxTitle = (width - paddingLeft - paddingRight - actionWidth - minLine - gap * 2).coerceAtLeast(0)
        titleView.measure(MeasureSpec.makeMeasureSpec(maxTitle, MeasureSpec.AT_MOST), unspecified)
        val height = maxOf(titleView.measuredHeight, action?.measuredHeight ?: 0) + paddingTop + paddingBottom
        setMeasuredDimension(width, resolveSize(height, heightMeasureSpec))
    }

    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
        val width = r - l
        val innerTop = paddingTop
        val innerHeight = (b - t) - paddingTop - paddingBottom
        val titleLeft = paddingLeft
        val titleTop = innerTop + (innerHeight - titleView.measuredHeight) / 2
        titleView.layout(titleLeft, titleTop, titleLeft + titleView.measuredWidth, titleTop + titleView.measuredHeight)
        action?.let { a ->
            val right = width - paddingRight
            val top = innerTop + (innerHeight - a.measuredHeight) / 2
            a.layout(right - a.measuredWidth, top, right, top + a.measuredHeight)
            post { expandTouchTarget(a) }
        }
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val y = (titleView.top + titleView.bottom) / 2f
        val lineStart = (titleView.right + gap).toFloat()
        val lineEnd = (action?.left?.minus(gap) ?: (width - paddingRight)).toFloat()
        if (lineEnd > lineStart) {
            canvas.drawLine(lineStart, y, lineEnd, y, linePaint)
        }
    }

    /** Grows the touch area of [view] to 48 dp without changing the surface geometry. */
    private fun expandTouchTarget(view: View) {
        val bounds = Rect()
        view.getHitRect(bounds)
        val min = dp(48f)
        val dx = ((min - bounds.width()) / 2).coerceAtLeast(0)
        val dy = ((min - bounds.height()) / 2).coerceAtLeast(0)
        bounds.inset(-dx, -dy)
        touchDelegate = TouchDelegate(bounds, view)
    }

    private fun dp(value: Float): Int =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, value, resources.displayMetrics).toInt()
}
