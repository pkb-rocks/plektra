package rocks.pkb.plektra.inputmethod.statusbar.button

import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.widget.TextView
import androidx.core.graphics.ColorUtils
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import rocks.pkb.plektra.R
import rocks.pkb.plektra.inputmethod.statusbar.StatusBarButtonHost
import rocks.pkb.plektra.inputmethod.statusbar.StatusBarButtonId
import rocks.pkb.plektra.inputmethod.statusbar.StatusBarButtonRegistry
import rocks.pkb.plektra.inputmethod.statusbar.StatusBarButtonStyles
import rocks.pkb.plektra.inputmethod.statusbar.StatusBarCallbacks
import rocks.pkb.plektra.keyboardThemePresets

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class ClipboardBadgeColorsTest {

    @Test
    fun everyBuiltInThemeHasHighContrastBadgePillAndText() {
        keyboardThemePresets().forEach { preset ->
            val surface = preset.statusBarButton
            val palette = ClipboardBadgeColors.resolve(surface, preset.textAndIcons)
            val opaqueSurface = ColorUtils.compositeColors(surface, Color.BLACK)
            val pillContrast = ColorUtils.calculateContrast(palette.backgroundColor, opaqueSurface)
            val textContrast = ColorUtils.calculateContrast(palette.textColor, palette.backgroundColor)

            assertTrue(
                "${preset.name}: pill contrast $pillContrast < ${ClipboardBadgeColors.MIN_BADGE_CONTRAST}",
                pillContrast >= ClipboardBadgeColors.MIN_BADGE_CONTRAST
            )
            assertTrue(
                "${preset.name}: text contrast $textContrast < ${ClipboardBadgeColors.MIN_TEXT_CONTRAST}",
                textContrast >= ClipboardBadgeColors.MIN_TEXT_CONTRAST
            )
            assertEquals(opaqueSurface, palette.borderColor)
        }
    }

    @Test
    fun lowContrastIconColorFallsBackToContrastingPill() {
        val midGray = Color.rgb(128, 128, 128)
        val palette = ClipboardBadgeColors.resolve(midGray, midGray)
        val pillContrast = ColorUtils.calculateContrast(palette.backgroundColor, midGray)
        val textContrast = ColorUtils.calculateContrast(palette.textColor, palette.backgroundColor)

        assertTrue("pill contrast $pillContrast", pillContrast >= ClipboardBadgeColors.MIN_BADGE_CONTRAST)
        assertTrue("text contrast $textContrast", textContrast >= ClipboardBadgeColors.MIN_TEXT_CONTRAST)
    }

    @Test
    fun clipboardButtonUsesHighContrastPillByDefaultAndUpdatesWithThemeOverride() {
        val context = RuntimeEnvironment.getApplication()
        val host = StatusBarButtonHost(context, StatusBarButtonRegistry())
        val hosted = requireNotNull(
            host.getOrCreateButton(StatusBarButtonId.Clipboard, 40, StatusBarCallbacks(), 40, 40)
        )
        host.updateClipboardCount(7)

        val badge = hosted.button.getTag(R.id.tag_badge_view) as TextView
        val defaultPill = badge.background as? GradientDrawable
        assertNotNull("default clipboard badge should have a pill background", defaultPill)
        val defaultBg = defaultPill!!.color!!.defaultColor
        val defaultTextContrast = ColorUtils.calculateContrast(badge.currentTextColor, defaultBg)
        assertTrue("default text contrast $defaultTextContrast", defaultTextContrast >= ClipboardBadgeColors.MIN_TEXT_CONTRAST)
        assertEquals("7", badge.text.toString())

        // Light theme override -> dark pill with light text
        host.themeOverride = StatusBarButtonStyles.ThemeOverride(
            normalColor = Color.rgb(224, 230, 238),
            pressedColor = Color.rgb(39, 110, 241),
            iconColor = Color.rgb(23, 26, 31)
        )
        val lightPillBg = (badge.background as GradientDrawable).color!!.defaultColor
        assertEquals(Color.rgb(23, 26, 31), lightPillBg)
        assertEquals(Color.WHITE, badge.currentTextColor)

        // Clearing themeOverride restores default high-contrast pill
        host.themeOverride = null
        val restoredBg = (badge.background as GradientDrawable).color!!.defaultColor
        assertEquals(Color.WHITE, restoredBg)
        assertEquals(Color.BLACK, badge.currentTextColor)
    }
}
