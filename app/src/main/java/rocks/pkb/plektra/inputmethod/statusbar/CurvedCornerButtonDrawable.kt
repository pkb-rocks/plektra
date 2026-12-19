package rocks.pkb.plektra.inputmethod.statusbar

import android.graphics.Canvas
import android.graphics.ColorFilter
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.PointF
import android.graphics.RectF
import android.graphics.drawable.Drawable
import android.view.View
import rocks.pkb.plektra.inputmethod.KeyboardBarGeometry

/** Draws the prepared surface; color changes do not rebuild its geometry. */
internal class CurvedCornerButtonDrawable(
    private val view: View,
    private var normalColor: Int,
    private var pressedColor: Int,
    val cornerRadius: Float,
    private var borderColor: Int?,
    private val borderWidth: Int,
    val leftEdge: Boolean,
    val rightEdge: Boolean = !leftEdge
) : Drawable() {
    private var drawableAlpha = 255
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val standaloneGeometry = KeyboardBarGeometry(view.context)
    private var geometry = standaloneGeometry
    private var surface: KeyboardBarGeometry.PreparedSurface? = null
    private var surfaceRevision = -1L
    private var frameKey: List<Any>? = null
    private val buttonPath = Path()
    private var originX = 0f
    private var originY = 0f
    private var lastPlacementKey: List<Any>? = null
    private var lastPlacement = ContentPlacement(0f, 0f, 1f)
    data class ContentPlacement(val x: Float, val y: Float, val scale: Float, val fits: Boolean = true)

    fun matchesStyle(radius: Float, stroke: Int) = radius == cornerRadius && stroke == borderWidth
    fun updateColors(normal: Int, pressed: Int, border: Int?) {
        if (normal == normalColor && pressed == pressedColor && border == borderColor) return
        normalColor = normal; pressedColor = pressed; borderColor = border
        invalidateSelf()
    }

    override fun isStateful() = true
    override fun onStateChange(state: IntArray): Boolean { invalidateSelf(); return true }

    private fun prepareSurface() {
        val frame = KeyboardBarRowGeometry.canvasFrame(view, standaloneGeometry)
        geometry = frame.geometry
        val width = frame.width
        val height = frame.height
        val x = frame.x
        val y = frame.y
        geometry.prepare(width, height)
        val key = listOf<Any>(geometry, geometry.revision, x, y, view.width, view.height)
        if (key == frameKey) return
        frameKey = key; originX = x; originY = y
        val halfStroke = borderWidth / 2f
        val rect = RectF(0f, 0f, view.width.toFloat(), view.height.toFloat()).apply {
            inset(halfStroke, halfStroke); offset(x, y)
        }
        surface = geometry.preparedSurface(width, height, rect, cornerRadius, leftEdge, rightEdge, halfStroke)
        surfaceRevision = geometry.revision
        buttonPath.set(surface!!.path)
        buttonPath.offset(-x, -y)
        lastPlacementKey = null
    }

    fun placementRevision(): Pair<Long, Float> {
        prepareSurface()
        return surfaceRevision to geometry.minimumContentScale
    }

    fun minimumContentScale(): Float {
        prepareSurface()
        return geometry.minimumContentScale
    }

    /** Safe horizontal span [left, right] in view coordinates across the vertical band [top, bottom]. */
    fun horizontalSpan(top: Float, bottom: Float): Pair<Float, Float>? {
        prepareSurface()
        val prepared = surface ?: return null
        val gap = 2f * view.resources.displayMetrics.density + borderWidth / 2f
        val boundsTop = kotlin.math.ceil(prepared.bounds.top.toDouble()).toInt()
        val boundsBottom = kotlin.math.floor(prepared.bounds.bottom.toDouble()).toInt()
        if (boundsTop >= boundsBottom) return null
        val bandTop = kotlin.math.floor((top + originY - gap).toDouble()).toInt().coerceIn(boundsTop, boundsBottom - 1)
        val bandBottom = kotlin.math.ceil((bottom + originY + gap).toDouble()).toInt().coerceIn(bandTop + 1, boundsBottom)
        var left = prepared.bounds.left
        var right = prepared.bounds.right
        var covered = bandTop
        for (band in prepared.bands) {
            if (band.bottom <= bandTop || band.top >= bandBottom) continue
            if (band.top > covered) return null
            covered = maxOf(covered, band.bottom)
            left = maxOf(left, band.left.toFloat())
            right = minOf(right, band.right.toFloat())
        }
        if (covered < bandBottom) return null
        val localLeft = (left - originX + gap).coerceIn(0f, view.width.toFloat())
        val localRight = (right - originX - gap).coerceIn(0f, view.width.toFloat())
        return if (localLeft < localRight) localLeft to localRight else null
    }

    fun contentCenter(contentWidth: Float, contentHeight: Float, preferredX: Float,
                      preferredY: Float, leftEdge: Boolean): ContentPlacement {
        prepareSurface()
        val key = listOf<Any>(surfaceRevision, originX, originY, contentWidth, contentHeight,
            geometry.minimumContentScale, preferredX, preferredY)
        if (key == lastPlacementKey) return lastPlacement
        lastPlacement = fitContentAt(contentWidth, contentHeight, visibleCenter())
        lastPlacementKey = key
        return lastPlacement
    }

    fun fitContentAt(contentWidth: Float, contentHeight: Float, preferred: PointF,
                     obstacles: List<RectF> = emptyList()): ContentPlacement {
        prepareSurface()
        val globalObstacles = obstacles.map { RectF(it).apply { offset(originX, originY) } }
        val placement = geometry.placeInk(surface!!, contentWidth, contentHeight,
            PointF(preferred.x + originX, preferred.y + originY),
            2f * view.resources.displayMetrics.density + borderWidth / 2f,
            obstacles = globalObstacles)
        return ContentPlacement(placement.x - originX, placement.y - originY, placement.scale, placement.fits)
    }

    override fun draw(canvas: Canvas) {
        prepareSurface()
        val pressed = state.contains(android.R.attr.state_pressed)
        if (geometry.keyPainter?.paint(canvas, buttonPath, surface!!.bounds, normalColor, pressedColor, pressed,
                drawableAlpha) == true) return
        paint.style = Paint.Style.FILL
        paint.color = if (pressed) pressedColor else normalColor
        paint.alpha = android.graphics.Color.alpha(paint.color) * drawableAlpha / 255
        canvas.drawPath(buttonPath, paint)
        if (borderColor != null && borderWidth > 0) {
            paint.style = Paint.Style.STROKE
            paint.strokeWidth = borderWidth.toFloat()
            paint.color = borderColor!!
            paint.alpha = android.graphics.Color.alpha(paint.color) * drawableAlpha / 255
            canvas.drawPath(buttonPath, paint)
        }
    }

    fun visibleCenter(): PointF {
        prepareSurface()
        return PointF(surface!!.center.x - originX, surface!!.center.y - originY)
    }

    override fun setAlpha(alpha: Int) { drawableAlpha = alpha; invalidateSelf() }
    override fun setColorFilter(colorFilter: ColorFilter?) { paint.colorFilter = colorFilter; invalidateSelf() }
    @Suppress("DEPRECATION", "OVERRIDE_DEPRECATION")
    override fun getOpacity() = PixelFormat.TRANSLUCENT
}
