package rocks.pkb.plektra

import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.core.graphics.Insets
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * The scrolling home content ends above an open IME by exactly the hidden height: the IME's
 * bottom inset replaces the navigation bar's instead of adding to it, and a closed IME leaves
 * the usual end. Before, the content ignored the IME and its last rows stayed under the bar.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], qualifiers = "w540dp-h600dp-xhdpi")
class MainContentImeInsetsTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun theContentEndsAboveTheImeWithoutDoubleSpace() {
        var contentBottom by mutableIntStateOf(0)
        compose.setContent {
            Box(Modifier.fillMaxSize().windowInsetsPadding(mainContentWindowInsets())) {
                Box(Modifier.fillMaxSize().onGloballyPositioned {
                    contentBottom = (it.positionInRoot().y + it.size.height).toInt()
                })
            }
        }
        compose.waitForIdle()
        val window = compose.activity.window
        // Edge to edge like MainActivity, settled before the test's own insets arrive.
        compose.runOnUiThread { WindowCompat.setDecorFitsSystemWindows(window, false) }
        compose.waitForIdle()
        val height = window.decorView.height
        fun dispatch(navigationBar: Int, ime: Int) {
            compose.runOnUiThread {
                ViewCompat.dispatchApplyWindowInsets(
                    window.decorView,
                    WindowInsetsCompat.Builder()
                        .setInsets(WindowInsetsCompat.Type.navigationBars(), Insets.of(0, 0, 0, navigationBar))
                        .setInsets(WindowInsetsCompat.Type.ime(), Insets.of(0, 0, 0, ime))
                        .setVisible(WindowInsetsCompat.Type.ime(), ime > 0)
                        .build()
                )
            }
            compose.waitForIdle()
        }
        dispatch(navigationBar = 48, ime = 0)
        assertEquals(height - 48, contentBottom)
        dispatch(navigationBar = 48, ime = 102)
        assertEquals(height - 102, contentBottom)
        dispatch(navigationBar = 48, ime = 0)
        assertEquals(height - 48, contentBottom)
    }
}
