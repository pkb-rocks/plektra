package rocks.pkb.plektra.ui.theme

import android.content.Context
import android.graphics.Paint
import android.graphics.Typeface
import android.widget.TextView
import androidx.compose.material3.Typography
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextGeometricTransform
import androidx.core.content.res.ResourcesCompat
import rocks.pkb.plektra.R
import rocks.pkb.plektra.SettingsManager

/**
 * The one typography path for Compose screens and the keyboard's views. With the Urbanist
 * setting, text uses the bundled Urbanist instances drawn [URBANIST_SCALE_X] wide; the scale is
 * part of measurement (TextView/Paint `textScaleX`, Compose `TextGeometricTransform`), so layout,
 * autosize and touch targets follow it. Without it, every role keeps the system typeface it had.
 */
object PlektraFonts {
    /** Urbanist is drawn 3 % wider; height, baseline and the font files stay unchanged. */
    const val URBANIST_SCALE_X = 1.03f

    enum class Weight(val value: Int, internal val fontRes: Int) {
        REGULAR(400, R.font.urbanist_regular),
        MEDIUM(500, R.font.urbanist_medium),
        SEMIBOLD(600, R.font.urbanist_semibold),
        BOLD(700, R.font.urbanist_bold)
    }

    fun isUrbanist(context: Context): Boolean = SettingsManager.isUrbanistFontEnabled(context)

    fun scaleX(context: Context): Float = if (isUrbanist(context)) URBANIST_SCALE_X else 1f

    fun typeface(context: Context, weight: Weight = Weight.REGULAR): Typeface =
        if (isUrbanist(context)) urbanist(context, weight) else system(weight)

    /** The typefaces the keyboard used before Urbanist existed, one per role. */
    internal fun system(weight: Weight): Typeface = when (weight) {
        Weight.REGULAR -> Typeface.DEFAULT
        Weight.MEDIUM -> Typeface.create("sans-serif-medium", Typeface.NORMAL)
        Weight.SEMIBOLD, Weight.BOLD -> Typeface.DEFAULT_BOLD
    }

    private fun urbanist(context: Context, weight: Weight): Typeface =
        ResourcesCompat.getFont(context, weight.fontRes) ?: system(weight)

    /** The setting resolved once, for views that set typefaces repeatedly while drawing. */
    class Resolved internal constructor(private val context: Context, val urbanist: Boolean) {
        val scaleX: Float = if (urbanist) URBANIST_SCALE_X else 1f
        private val faces = Weight.entries.associateWith { if (urbanist) urbanist(context, it) else system(it) }
        fun typeface(weight: Weight): Typeface = faces.getValue(weight)
        fun apply(paint: Paint, weight: Weight = Weight.REGULAR) {
            paint.typeface = typeface(weight)
            paint.textScaleX = scaleX
        }
    }

    fun resolve(context: Context): Resolved = Resolved(context, isUrbanist(context))

    fun apply(view: TextView, weight: Weight = Weight.REGULAR) {
        val urbanist = isUrbanist(view.context)
        val targetTypeface = if (urbanist) urbanist(view.context, weight) else system(weight)
        val targetScaleX = if (urbanist) URBANIST_SCALE_X else 1f
        if (view.typeface != targetTypeface) {
            view.typeface = targetTypeface
        }
        if (view.textScaleX != targetScaleX) {
            view.textScaleX = targetScaleX
        }
    }

    fun apply(paint: Paint, context: Context, weight: Weight = Weight.REGULAR) {
        val urbanist = isUrbanist(context)
        paint.typeface = if (urbanist) urbanist(context, weight) else system(weight)
        paint.textScaleX = if (urbanist) URBANIST_SCALE_X else 1f
    }

    val UrbanistFamily: FontFamily = FontFamily(Weight.entries.map { Font(it.fontRes, FontWeight(it.value)) })

    /** Material's type scale, in Urbanist and drawn wider when [urbanist], otherwise [Typography]. */
    fun typography(urbanist: Boolean): Typography {
        if (!urbanist) return rocks.pkb.plektra.ui.theme.Typography
        val base = rocks.pkb.plektra.ui.theme.Typography
        fun TextStyle.urbanist() = copy(fontFamily = UrbanistFamily,
            textGeometricTransform = TextGeometricTransform(scaleX = URBANIST_SCALE_X))
        return base.copy(
            displayLarge = base.displayLarge.urbanist(), displayMedium = base.displayMedium.urbanist(),
            displaySmall = base.displaySmall.urbanist(), headlineLarge = base.headlineLarge.urbanist(),
            headlineMedium = base.headlineMedium.urbanist(), headlineSmall = base.headlineSmall.urbanist(),
            titleLarge = base.titleLarge.urbanist(), titleMedium = base.titleMedium.urbanist(),
            titleSmall = base.titleSmall.urbanist(), bodyLarge = base.bodyLarge.urbanist(),
            bodyMedium = base.bodyMedium.urbanist(), bodySmall = base.bodySmall.urbanist(),
            labelLarge = base.labelLarge.urbanist(), labelMedium = base.labelMedium.urbanist(),
            labelSmall = base.labelSmall.urbanist()
        )
    }
}
