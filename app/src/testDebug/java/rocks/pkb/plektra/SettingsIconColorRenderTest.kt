package rocks.pkb.plektra

import android.content.Context
import android.graphics.Bitmap
import androidx.activity.ComponentActivity
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.test.core.app.ApplicationProvider
import java.io.File
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import rocks.pkb.plektra.ui.theme.AppSettingsStyle
import rocks.pkb.plektra.ui.theme.PlektraTheme

/**
 * Before/after renders of settings icon colours: main page and subpages, Graphite and
 * standard palette, light and dark, both layout styles. Runs only when
 * PLEKTRA_ICON_RENDER names an output directory.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], qualifiers = "w411dp-h1100dp-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class SettingsIconColorRenderTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val context: Context = ApplicationProvider.getApplicationContext()

    private data class Variant(val graphite: Boolean, val dark: Boolean, val style: AppSettingsStyle) {
        val name get() = "${if (graphite) "graphite" else "standard"}-${if (dark) "dark" else "light"}-${style.storageValue}"
    }

    private val screens: List<Pair<String, @Composable () -> Unit>> = listOf(
        "main" to { SettingsScreen(page = SettingsPage(SettingsDestination.Main)) },
        "accessibility" to { AccessibilitySettingsScreen(onBack = {}) },
        "advanced" to { AdvancedSettingsScreen(onBack = {}) },
        "appearance" to { AppAppearanceSettingsScreen(onBack = {}) }
    )

    private var current by mutableStateOf<Pair<Variant, Pair<String, @Composable () -> Unit>>?>(null)

    /** Runs without rendering: every catalogued screen composes under Graphite. */
    @Test
    fun theCatalogComposesUnderGraphite() {
        check(screens.map { it.first }.toSet().size == screens.size)
        SettingsManager.getPreferences(context).edit().clear().commit()
        SettingsManager.setAppSmokePaletteEnabled(context, true)
        compose.setContent {
            val (variant, screen) = current ?: return@setContent
            key(variant, screen.first) {
                PlektraTheme(darkTheme = variant.dark, dynamicColor = false, settingsStyle = variant.style, applySystemBars = false) {
                    screen.second()
                }
            }
        }
        for (screen in screens) {
            compose.runOnUiThread { current = Variant(true, true, AppSettingsStyle.MATERIAL) to screen }
            compose.waitForIdle()
            compose.onAllNodes(androidx.compose.ui.test.isRoot()).fetchSemanticsNodes().let { check(it.isNotEmpty()) }
        }
    }

    @Test
    fun render() {
        val dir = System.getenv("PLEKTRA_ICON_RENDER")
        assumeTrue(!dir.isNullOrBlank())
        val out = File(dir!!).apply { mkdirs() }
        compose.setContent {
            val (variant, screen) = current ?: return@setContent
            key(variant, screen.first) {
                PlektraTheme(darkTheme = variant.dark, dynamicColor = false, settingsStyle = variant.style, applySystemBars = false) {
                    Surface(color = MaterialTheme.colorScheme.background) { screen.second() }
                }
            }
        }
        for (graphite in listOf(true, false)) for (dark in listOf(true, false)) for (style in AppSettingsStyle.entries) {
            val variant = Variant(graphite, dark, style)
            for (screen in screens) {
                SettingsManager.getPreferences(context).edit().clear().commit()
                SettingsManager.setAppSmokePaletteEnabled(context, graphite)
                compose.runOnUiThread { current = variant to screen }
                compose.waitForIdle()
                compose.runOnUiThread {
                    val root = compose.activity.window.decorView
                    val bitmap = Bitmap.createBitmap(root.width, root.height, Bitmap.Config.ARGB_8888)
                    root.draw(android.graphics.Canvas(bitmap))
                    File(out, "${screen.first}-${variant.name}.png").outputStream().use {
                        bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)
                    }
                    bitmap.recycle()
                }
            }
        }
    }
}
