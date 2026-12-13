package rocks.pkb.plektra

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.core.graphics.ColorUtils
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import rocks.pkb.plektra.ui.theme.DarkColorScheme
import rocks.pkb.plektra.ui.theme.LightColorScheme

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class SettingsCategoryColorsTest {
    @Test
    fun selectedCategoryTextHasContrastForEveryRole() {
        for (scheme in listOf(LightColorScheme, DarkColorScheme)) {
            for (role in SettingsAccentRole.entries) {
                val (background, foreground) = SettingsColors.categoryColors(scheme, role)
                val contrast = ColorUtils.calculateContrast(foreground.toArgb(), background.toArgb())
                assertTrue("$role contrast $contrast", contrast >= 4.5)
            }
        }
    }

    @Test
    fun everyCategoryUsesThePrimaryContainerAndItsMatchingForeground() {
        for ((background, foreground) in listOf(Color.Black to Color.White, Color.White to Color.Black)) {
            val scheme = LightColorScheme.copy(
                primaryContainer = background, onPrimaryContainer = foreground,
                secondaryContainer = Color.Red, onSecondaryContainer = Color.Yellow,
                tertiaryContainer = Color.Blue, onTertiaryContainer = Color.Cyan
            )
            for (role in SettingsAccentRole.entries) {
                val actual = SettingsColors.categoryColors(scheme, role)
                assertEquals("$role background", background, actual.first)
                assertEquals("$role foreground", foreground, actual.second)
            }
        }
    }
}
