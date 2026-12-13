package rocks.pkb.plektra

import android.content.Context
import androidx.activity.ComponentActivity
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.text.TextLayoutResult
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import rocks.pkb.plektra.ui.theme.AppSettingsStyle
import rocks.pkb.plektra.ui.theme.PlektraTheme

/**
 * The six group headings of the settings main page are drawn in one heading colour, in
 * both layout styles, light and dark, with a palette whose primary, secondary and
 * tertiary roles differ, so a heading that still follows its section's accent fails.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], qualifiers = "w411dp-h900dp")
class SettingsHeadingColorTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val context: Context = ApplicationProvider.getApplicationContext()

    private val groups = listOf(
        R.string.settings_group_typing, R.string.settings_group_smart_features, R.string.settings_group_customization,
        R.string.settings_group_utility, R.string.settings_group_system, R.string.settings_group_plektra
    )

    private var variant by mutableStateOf<Pair<Boolean, AppSettingsStyle>?>(null)
    private var scheme: ColorScheme? = null

    private fun renderedColor(text: String): Color {
        val node = compose.onNode(hasText(text) and SemanticsMatcher.keyIsDefined(SemanticsProperties.Heading))
            .fetchSemanticsNode()
        val results = mutableListOf<TextLayoutResult>()
        node.config[SemanticsActions.GetTextLayoutResult].action!!.invoke(results)
        return results.single().layoutInput.style.color
    }

    @Test
    fun allSixGroupHeadingsShareTheHeadingColour() {
        SettingsManager.getPreferences(context).edit().clear().commit()
        compose.setContent {
            val (dark, style) = variant ?: return@setContent
            key(dark, style) {
                PlektraTheme(darkTheme = dark, dynamicColor = false, settingsStyle = style, applySystemBars = false) {
                    scheme = MaterialTheme.colorScheme
                    SettingsScreen(page = SettingsPage(SettingsDestination.Main))
                }
            }
        }
        for (dark in listOf(false, true)) for (style in AppSettingsStyle.entries) {
            compose.runOnUiThread { variant = dark to style }
            compose.waitForIdle()
            val colors = scheme!!
            // The palette must tell the accent roles apart, or the check below proves nothing.
            assertNotEquals(colors.primary, colors.tertiary)
            assertNotEquals(colors.primary, colors.secondary)
            groups.forEach { res ->
                val label = context.getString(res)
                assertEquals("$label in ${if (dark) "dark" else "light"} $style", colors.primary, renderedColor(label))
            }
        }
    }
}
