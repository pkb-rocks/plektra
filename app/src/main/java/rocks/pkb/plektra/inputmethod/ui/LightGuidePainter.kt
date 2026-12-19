package rocks.pkb.plektra.inputmethod.ui

import android.graphics.BlurMaskFilter
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import kotlin.math.roundToInt

/**
 * Draws a recessed LED light guide: a dark groove with the inactive LED line and, as the LED
 * lights up, a soft halo, the coloured body and a warm-white core. [draw]'s colour animates
 * between the theme's LED colours; its distance from the inactive colour sets the intensity.
 */
internal class LightGuidePainter {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private var blur: Pair<Float, BlurMaskFilter>? = null

    fun draw(canvas: Canvas, path: Path, stroke: Float, color: Int, theme: KeyboardThemeColors) {
        val inactive = theme.ledInactive
        val reference = maxOf(distance(theme.ledActive, inactive), distance(theme.ledLocked, inactive), 1)
        val intensity = (distance(color, inactive).toFloat() / reference).coerceIn(0f, 1f)
        paint.maskFilter = null
        paint.strokeWidth = stroke * GROOVE_SCALE
        paint.color = blend(theme.background, Color.BLACK, 0.45f)
        canvas.drawPath(path, paint)
        paint.strokeWidth = stroke
        paint.color = inactive
        canvas.drawPath(path, paint)
        if (intensity <= 0.01f) return
        val haloWidth = stroke * HALO_SCALE
        val filter = blur?.takeIf { it.first == haloWidth }?.second
            ?: BlurMaskFilter(haloWidth / 2f, BlurMaskFilter.Blur.NORMAL).also { blur = haloWidth to it }
        paint.maskFilter = filter
        paint.strokeWidth = haloWidth
        paint.color = withAlpha(color, 0.42f * intensity)
        canvas.drawPath(path, paint)
        paint.maskFilter = null
        paint.strokeWidth = stroke * 1.15f
        paint.color = withAlpha(color, intensity)
        canvas.drawPath(path, paint)
        paint.strokeWidth = stroke * 0.45f
        paint.color = withAlpha(blend(color, Color.rgb(255, 244, 230), 0.6f), intensity)
        canvas.drawPath(path, paint)
    }

    companion object {
        /** Width of the recessed groove relative to the LED stroke. */
        const val GROOVE_SCALE = 2.4f
        /** Width of the lit halo relative to the LED stroke; it is blurred by half its width. */
        private const val HALO_SCALE = 5f

        /** How far a guide drawn with [stroke] reaches past its centreline: half the halo plus its blur. */
        fun reach(stroke: Float): Float = stroke * HALO_SCALE

        private fun distance(first: Int, second: Int): Int = maxOf(
            kotlin.math.abs(Color.red(first) - Color.red(second)),
            kotlin.math.abs(Color.green(first) - Color.green(second)),
            kotlin.math.abs(Color.blue(first) - Color.blue(second))
        )

        private fun withAlpha(color: Int, alpha: Float): Int = Color.argb(
            (Color.alpha(color) * alpha).roundToInt().coerceIn(0, 255), Color.red(color), Color.green(color), Color.blue(color))

        private fun blend(from: Int, to: Int, amount: Float): Int = Color.rgb(
            (Color.red(from) + (Color.red(to) - Color.red(from)) * amount).roundToInt(),
            (Color.green(from) + (Color.green(to) - Color.green(from)) * amount).roundToInt(),
            (Color.blue(from) + (Color.blue(to) - Color.blue(from)) * amount).roundToInt()
        )
    }
}
