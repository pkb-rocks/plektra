package rocks.pkb.plektra.ui.theme

import android.graphics.Paint
import android.graphics.Typeface
import android.util.TypedValue
import android.view.View
import android.widget.TextView
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import rocks.pkb.plektra.KeyboardBarTypography
import rocks.pkb.plektra.SettingLinkIds
import rocks.pkb.plektra.SettingLinkRegistry
import rocks.pkb.plektra.SettingsDestination
import rocks.pkb.plektra.SettingsManager

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], qualifiers = "w360dp-h640dp-360dpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class PlektraFontsTest {
    private val context get() = RuntimeEnvironment.getApplication()

    @Before fun reset() {
        SettingsManager.getPreferences(context).edit().clear().commit()
    }

    private fun profile(id: String) = SettingsManager.setPhysicalKeyboardProfileOverride(context, id)

    @Test fun systemFontIsTheDefaultAndUrbanistIsOptionalOnBothProfiles() {
        profile("auto")
        assertFalse(SettingsManager.isUrbanistFontEnabled(context))
        assertFalse(SettingsManager.getAppAppearancePreferences(context).urbanistFont)
        SettingsManager.setUrbanistFontEnabled(context, true)
        assertTrue(PlektraFonts.isUrbanist(context))
        SettingsManager.setUrbanistFontEnabled(context, false)
        assertFalse("An explicit system font stays", PlektraFonts.isUrbanist(context))

        SettingsManager.getPreferences(context).edit().clear().commit()
        profile("titan2")
        assertFalse(PlektraFonts.isUrbanist(context))
        SettingsManager.setUrbanistFontEnabled(context, true)
        assertTrue(PlektraFonts.isUrbanist(context))
    }

    @Test fun theSystemFontKeepsEveryRoleAndNoScale() {
        profile("titan2")
        assertSame(Typeface.DEFAULT, PlektraFonts.typeface(context, PlektraFonts.Weight.REGULAR))
        assertSame(Typeface.DEFAULT_BOLD, PlektraFonts.typeface(context, PlektraFonts.Weight.BOLD))
        val view = TextView(context).apply { textScaleX = 1.5f }
        PlektraFonts.apply(view, PlektraFonts.Weight.BOLD)
        assertSame(Typeface.DEFAULT_BOLD, view.typeface)
        assertEquals(1f, view.textScaleX)
        assertSame(PlektraFonts.typography(false), Typography)
    }

    @Test fun urbanistKeepsTheWeightRolesAndMeasuresThreePercentWider() {
        SettingsManager.setUrbanistFontEnabled(context, true)
        val fonts = PlektraFonts.resolve(context)
        for (weight in PlektraFonts.Weight.entries) {
            val face = fonts.typeface(weight)
            assertNotEquals(weight.name, PlektraFonts.system(weight), face)
            assertEquals(weight.name, weight.value, face.weight)
        }
        val paint = Paint(Paint.SUBPIXEL_TEXT_FLAG).apply {
            // Large enough that rounded glyph advances do not mask the 3 % scale.
            textSize = 400f; typeface = fonts.typeface(PlektraFonts.Weight.REGULAR) }
        val plain = paint.measureText("Wir treffen uns morgen")
        fonts.apply(paint)
        assertEquals(PlektraFonts.URBANIST_SCALE_X, paint.textScaleX)
        assertEquals(plain * PlektraFonts.URBANIST_SCALE_X, paint.measureText("Wir treffen uns morgen"), plain * 0.004f)
    }

    /** A combined-row word slot: 68 dp wide, 4 dp side padding, the product autosize. */
    @Test fun scaledWordsFitTheirSlotWithoutClipping() {
        SettingsManager.setUrbanistFontEnabled(context, true)
        val density = context.resources.displayMetrics.density
        val width = (68 * density).toInt()
        for (word in listOf("l'économie", "morgendlich", "Plektrawil", "fenêtres")) {
            val view = TextView(context).apply {
                text = word
                maxLines = 1
                ellipsize = android.text.TextUtils.TruncateAt.END
                setPadding((4 * density).toInt(), 0, (4 * density).toInt(), 0)
                KeyboardBarTypography.applyAutoSize(this, 7, 14)
                PlektraFonts.apply(this, PlektraFonts.Weight.REGULAR)
            }
            view.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec((44 * density).toInt(), View.MeasureSpec.EXACTLY))
            view.layout(0, 0, width, (44 * density).toInt())
            val layout = view.layout!!
            assertEquals(word, 0, layout.getEllipsisCount(0))
            assertTrue(word, layout.getLineWidth(0) <= width - view.totalPaddingLeft - view.totalPaddingRight + 0.5f)
            assertTrue(word, view.textSize >= TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, 7f, context.resources.displayMetrics) - 0.5f)
        }
    }

    @Test fun composeTypographyUsesUrbanistDrawnWider() {
        val typography = PlektraFonts.typography(true)
        listOf(typography.bodyLarge, typography.titleMedium, typography.labelSmall).forEach { style ->
            assertEquals(PlektraFonts.UrbanistFamily, style.fontFamily)
            assertEquals(PlektraFonts.URBANIST_SCALE_X, style.textGeometricTransform?.scaleX)
        }
        assertEquals(Typography.bodyLarge.fontSize, typography.bodyLarge.fontSize)
    }

    @Test fun theSettingHasItsOwnLink() {
        val entry = requireNotNull(SettingLinkRegistry.byId(SettingLinkIds.APP_APPEARANCE_URBANIST_FONT))
        assertTrue(entry.isAvailable(context))
        assertEquals(SettingsDestination.AppAppearance, entry.route.destination)
    }
}
