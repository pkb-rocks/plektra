package rocks.pkb.plektra

import android.graphics.Bitmap
import android.graphics.Canvas
import android.view.View
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.unit.dp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], qualifiers = "w360dp-h600dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class SettingsPageTransitionTest {
    @get:Rule val compose = createComposeRule()

    @Test
    fun identicalSectionTitlesKeepIndependentPositionsUntilTheirDividerLeaves() {
        var showSecond by mutableStateOf(true)
        var gap by mutableStateOf(40.dp)
        lateinit var index: SettingsSectionIndex
        compose.setContent {
            SettingsSectionScrollColumn {
                index = requireNotNull(LocalSettingsSectionIndex.current)
                SettingsSectionDivider("About")
                Spacer(Modifier.height(gap))
                if (showSecond) SettingsSectionDivider("About")
            }
        }

        val initial = compose.runOnIdle { index.ordered.value }
        assertEquals(listOf("About", "About"), initial.map { it.first })
        assertTrue(initial[0].second < initial[1].second)

        compose.runOnIdle { gap = 80.dp }
        val moved = compose.runOnIdle { index.ordered.value }
        assertEquals(2, moved.size)
        assertEquals(initial.first(), moved.first())
        assertTrue(moved.last().second > initial.last().second)

        compose.runOnIdle { showSecond = false }
        compose.runOnIdle { assertEquals(listOf(initial.first()), index.ordered.value) }
        compose.runOnIdle { showSecond = true }
        compose.runOnIdle { assertEquals(moved, index.ordered.value) }
    }

    @Test
    fun navigationNeverExposesABlankFrameEvenWhenReversed() {
        val main = SettingsPage(SettingsDestination.Main)
        val detail = SettingsPage(SettingsDestination.Advanced)
        var page by mutableStateOf(main)
        lateinit var root: View
        compose.setContent {
            root = LocalView.current
            Box(Modifier.fillMaxSize().background(Color.Black)) {
                SettingsPageTransition(page, Modifier.fillMaxSize()) { shown ->
                    Box(Modifier.fillMaxSize().background(if (shown == main) Color.Red else Color.Blue))
                }
            }
        }
        compose.waitForIdle()
        compose.mainClock.autoAdvance = false
        val bitmap = compose.runOnIdle {
            Bitmap.createBitmap(root.width, root.height, Bitmap.Config.ARGB_8888)
        }
        val canvas = Canvas(bitmap)
        fun sample(): Int = compose.runOnIdle {
            bitmap.eraseColor(android.graphics.Color.BLACK)
            root.draw(canvas)
            bitmap.getPixel(bitmap.width / 2, bitmap.height / 2)
        }
        fun checkFrames(target: SettingsPage, count: Int) {
            compose.runOnIdle { page = target }
            repeat(count) { index ->
                compose.mainClock.advanceTimeByFrame()
                val pixel = sample()
                val brightness = android.graphics.Color.red(pixel) + android.graphics.Color.blue(pixel)
                assertTrue("Blank frame $index on the way to $target", brightness > 100)
            }
        }
        assertTrue(android.graphics.Color.red(sample()) > 240)
        checkFrames(detail, 16)
        assertTrue(android.graphics.Color.blue(sample()) > 240)
        checkFrames(main, 16)
        assertTrue(android.graphics.Color.red(sample()) > 240)
        checkFrames(detail, 5)
        checkFrames(main, 16)
        assertTrue(android.graphics.Color.red(sample()) > 240)
    }
}
