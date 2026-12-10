package rocks.pkb.plektra.inputmethod.statusbar

import android.content.Context
import android.graphics.Color
import android.view.View
import android.widget.ImageView
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import rocks.pkb.plektra.inputmethod.statusbar.button.StatusBarButtonFactory

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class StatusBarButtonHostTest {
    private val context: Context get() = RuntimeEnvironment.getApplication()

    private class CountingButtonFactory : StatusBarButtonFactory {
        var updateCalls = 0
        var lastState: ButtonState? = null

        override fun create(context: Context, size: Int, callbacks: StatusBarCallbacks): ButtonCreationResult =
            ButtonCreationResult(ImageView(context))

        override fun update(view: View, state: ButtonState) {
            updateCalls++
            lastState = state
        }
    }

    @Test
    fun updateButton_skipsRedundantRebuildOnIdenticalStateAndUpdatesOnChange() {
        val customId = StatusBarButtonId.Custom("counting_test")
        val factory = CountingButtonFactory()
        val registry = StatusBarButtonRegistry().apply {
            register(customId, factory)
        }
        val host = StatusBarButtonHost(context, registry).apply {
            themeOverride = StatusBarButtonStyles.ThemeOverride(
                normalColor = Color.DKGRAY,
                pressedColor = Color.BLUE,
                iconColor = Color.WHITE
            )
        }

        val hosted = host.getOrCreateButton(customId, 48, StatusBarCallbacks(), 48, 48)!!
        host.updateButton(customId, ButtonState.ClipboardState(3))
        val backgroundAfterFirstUpdate = hosted.button.background
        assertEquals(1, factory.updateCalls)
        assertEquals(ButtonState.ClipboardState(3), factory.lastState)

        // Repeating identical state must not invoke factory.update or rebuild drawable.
        host.updateButton(customId, ButtonState.ClipboardState(3))
        assertEquals(1, factory.updateCalls)
        assertSame(backgroundAfterFirstUpdate, hosted.button.background)

        // Changing state must immediately invoke factory.update and refresh theme drawable.
        host.updateButton(customId, ButtonState.ClipboardState(4))
        assertEquals(2, factory.updateCalls)
        assertEquals(ButtonState.ClipboardState(4), factory.lastState)
        assertNotSame(backgroundAfterFirstUpdate, hosted.button.background)
    }

    @Test
    fun updateClipboardCount_skipsRedundantDrawableRebuildForUnchangedCount() {
        val host = StatusBarButtonHost(context, StatusBarButtonRegistry()).apply {
            themeOverride = StatusBarButtonStyles.ThemeOverride(
                normalColor = Color.DKGRAY,
                pressedColor = Color.BLUE,
                iconColor = Color.WHITE
            )
        }

        val hosted = host.getOrCreateButton(
            StatusBarButtonId.Clipboard, 48, StatusBarCallbacks(), 48, 48
        )!!
        host.updateClipboardCount(2)
        val backgroundAfterInitial = hosted.button.background

        host.updateClipboardCount(2)
        assertSame(backgroundAfterInitial, hosted.button.background)

        host.updateClipboardCount(5)
        assertNotSame(backgroundAfterInitial, hosted.button.background)
    }

    @Test
    fun minimalUiActiveState_survivesThemeOverrideChange() {
        val host = StatusBarButtonHost(context, StatusBarButtonRegistry()).apply {
            themeOverride = StatusBarButtonStyles.ThemeOverride(
                normalColor = Color.DKGRAY,
                pressedColor = Color.BLUE,
                iconColor = Color.WHITE
            )
        }

        val hosted = host.getOrCreateButton(
            StatusBarButtonId.MinimalUi, 48, StatusBarCallbacks(), 48, 48
        )!!
        host.setMinimalUiActive(true)
        val activeBackground = hosted.button.background

        // Repeating same active state keeps drawable intact.
        host.setMinimalUiActive(true)
        assertSame(activeBackground, hosted.button.background)

        // Updating themeOverride must re-theme the button immediately.
        host.themeOverride = StatusBarButtonStyles.ThemeOverride(
            normalColor = Color.BLACK,
            pressedColor = Color.CYAN,
            iconColor = Color.YELLOW
        )
        assertNotSame(activeBackground, hosted.button.background)
    }
}
