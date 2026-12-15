package rocks.pkb.plektra.inputmethod.statusbar

import android.app.Activity
import android.content.Context
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Rect
import android.graphics.drawable.ShapeDrawable
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import rocks.pkb.plektra.inputmethod.statusbar.button.StatusBarButtonFactory
import rocks.pkb.plektra.inputmethod.ui.HamburgerMenuView
import rocks.pkb.plektra.inputmethod.ui.KeyboardThemeColors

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

    private class CountingImageView(context: Context) : ImageView(context) {
        var invalidateCalls = 0
        var requestLayoutCalls = 0
        var setImageMatrixCalls = 0

        fun resetCounters() {
            invalidateCalls = 0
            requestLayoutCalls = 0
            setImageMatrixCalls = 0
        }

        override fun invalidate() {
            invalidateCalls++
            super.invalidate()
        }

        @Deprecated("Deprecated in Java")
        override fun invalidate(dirty: Rect?) {
            invalidateCalls++
            super.invalidate(dirty)
        }

        @Deprecated("Deprecated in Java")
        override fun invalidate(l: Int, t: Int, r: Int, b: Int) {
            invalidateCalls++
            super.invalidate(l, t, r, b)
        }

        override fun requestLayout() {
            requestLayoutCalls++
            super.requestLayout()
        }

        override fun setImageMatrix(matrix: Matrix?) {
            setImageMatrixCalls++
            super.setImageMatrix(matrix)
        }
    }

    @Test
    fun keyboardBarRowGeometry_preDrawWithoutStateChangeDoesNotInvalidateCenteredImageButton() {
        val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
        val container = FrameLayout(activity)
        val icon = ShapeDrawable().apply {
            intrinsicWidth = 24
            intrinsicHeight = 24
        }
        val button = CountingImageView(activity).apply {
            scaleType = ImageView.ScaleType.CENTER
            setImageDrawable(icon)
        }
        // Style before attach/layout so onViewAttachedToWindow registers the OnPreDrawListener
        // and the initial captured imageMatrix is identity while post-layout CENTER matrix translates.
        KeyboardBarRowGeometry.style(
            view = button,
            normal = Color.DKGRAY,
            pressed = Color.BLUE,
            radius = 8f,
            border = Color.GRAY,
            borderWidth = 1
        )
        container.addView(button, FrameLayout.LayoutParams(64, 48))
        activity.setContentView(container)
        assertTrue("Button must be attached so OnPreDrawListener is active", button.isAttachedToWindow)

        val widthSpec = View.MeasureSpec.makeMeasureSpec(64, View.MeasureSpec.EXACTLY)
        val heightSpec = View.MeasureSpec.makeMeasureSpec(48, View.MeasureSpec.EXACTLY)
        container.measure(widthSpec, heightSpec)
        container.layout(0, 0, 64, 48)
        assertFalse("CENTER scaleType should have a non-identity draw matrix after layout", button.imageMatrix.isIdentity)

        // Confirm OnPreDrawListener actively invokes restoreContent on dispatchOnPreDraw().
        button.setPadding(1, 0, 0, 0)
        button.viewTreeObserver.dispatchOnPreDraw()
        assertEquals("PreDraw listener should have restored padding", 0, button.paddingLeft)

        button.resetCounters()
        repeat(5) {
            button.viewTreeObserver.dispatchOnPreDraw()
        }

        assertEquals(0, button.setImageMatrixCalls)
        assertEquals(0, button.invalidateCalls)
        assertEquals(0, button.requestLayoutCalls)
    }

    @Test
    fun keyboardBarRowGeometry_preDrawWithoutStateChangeDoesNotInvalidateCenterInsideAndSkipsHiddenViews() {
        val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
        val container = FrameLayout(activity)
        val icon = ShapeDrawable().apply {
            intrinsicWidth = 96
            intrinsicHeight = 96
        }
        val button = CountingImageView(activity).apply {
            scaleType = ImageView.ScaleType.CENTER_INSIDE
            setImageDrawable(icon)
        }
        // Attach before styling to also verify immediate OnPreDrawListener registration when already attached.
        container.addView(button, FrameLayout.LayoutParams(64, 48))
        activity.setContentView(container)
        assertTrue(button.isAttachedToWindow)

        KeyboardBarRowGeometry.style(
            view = button,
            normal = Color.DKGRAY,
            pressed = Color.BLUE,
            radius = 8f,
            border = Color.GRAY,
            borderWidth = 1
        )

        val widthSpec = View.MeasureSpec.makeMeasureSpec(64, View.MeasureSpec.EXACTLY)
        val heightSpec = View.MeasureSpec.makeMeasureSpec(48, View.MeasureSpec.EXACTLY)
        container.measure(widthSpec, heightSpec)
        container.layout(0, 0, 64, 48)
        assertFalse("CENTER_INSIDE scaleType should scale down with a non-identity matrix", button.imageMatrix.isIdentity)

        // Confirm OnPreDrawListener is active even though setStyle ran after attach.
        button.setPadding(2, 0, 0, 0)
        button.viewTreeObserver.dispatchOnPreDraw()
        assertEquals(0, button.paddingLeft)

        button.resetCounters()
        repeat(5) {
            button.viewTreeObserver.dispatchOnPreDraw()
        }
        assertEquals(0, button.setImageMatrixCalls)
        assertEquals(0, button.invalidateCalls)
        assertEquals(0, button.requestLayoutCalls)

        // Hidden views must exit OnPreDrawListener early without touching padding or invalidating.
        button.visibility = View.GONE
        button.setPadding(3, 0, 0, 0)
        button.resetCounters()
        button.viewTreeObserver.dispatchOnPreDraw()
        assertEquals(3, button.paddingLeft)
        assertEquals(0, button.invalidateCalls)
        assertEquals(0, button.setImageMatrixCalls)
    }

    @Test
    fun updateButtonLayout_skipsRedundantRequestLayoutForUnchangedWrappedDimensions() {
        val wrappedId = StatusBarButtonId.Custom("wrapped_counting")
        lateinit var countingButton: CountingImageView
        val factory = object : StatusBarButtonFactory {
            override fun create(context: Context, size: Int, callbacks: StatusBarCallbacks): ButtonCreationResult {
                countingButton = CountingImageView(context)
                return ButtonCreationResult(view = countingButton, badgeView = TextView(context))
            }

            override fun update(view: View, state: ButtonState) = Unit
        }
        val registry = StatusBarButtonRegistry().apply { register(wrappedId, factory) }
        val host = StatusBarButtonHost(context, registry)

        host.getOrCreateButton(wrappedId, 40, StatusBarCallbacks(), 48, 40)
        countingButton.resetCounters()

        repeat(3) {
            host.updateButtonLayout(wrappedId, 48, 40)
        }
        assertEquals(0, countingButton.requestLayoutCalls)

        host.updateButtonLayout(wrappedId, 52, 40)
        assertEquals(1, countingButton.requestLayoutCalls)
        assertEquals(52, countingButton.layoutParams.width)

        host.updateButtonLayout(wrappedId, 52, 40)
        assertEquals(1, countingButton.requestLayoutCalls)
    }

    @Test
    fun hamburgerMenu_secondOpenDoesNotTriggerRedundantRelayoutOrCloseButtonRebuild() {
        val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
        val hostParent = FrameLayout(activity)
        activity.setContentView(hostParent, ViewGroup.LayoutParams(600, 48))

        val menu = HamburgerMenuView(activity, StatusBarButtonRegistry()).apply {
            themeOverride = KeyboardThemeColors(
                background = Color.WHITE,
                divider = Color.GRAY,
                normalKey = Color.WHITE,
                specialKey = Color.LTGRAY,
                textAndIcons = Color.BLACK,
                ledInactive = Color.GRAY,
                ledActive = Color.DKGRAY,
                ledLocked = Color.BLACK,
                accent = Color.BLUE,
                cursorSwipe = Color.BLUE,
                keyPopup = Color.LTGRAY,
                keyPopupSelected = Color.BLUE,
                suggestion = Color.WHITE,
                statusBarButton = Color.LTGRAY
            )
            attachTo(hostParent)
        }

        fun layoutHost() {
            val w = View.MeasureSpec.makeMeasureSpec(600, View.MeasureSpec.EXACTLY)
            val h = View.MeasureSpec.makeMeasureSpec(48, View.MeasureSpec.EXACTLY)
            hostParent.measure(w, h)
            hostParent.layout(0, 0, 600, 48)
        }

        // First open -> close -> second open (reproduces the device repro sequence)
        menu.show(StatusBarCallbacks(), onClose = {})
        shadowOf(Looper.getMainLooper()).idle()
        layoutHost()
        menu.hide()

        menu.show(StatusBarCallbacks(), onClose = {})
        shadowOf(Looper.getMainLooper()).idle()
        layoutHost()

        val menuRoot = hostParent.getChildAt(0) as FrameLayout
        val menuRow = menuRoot.getChildAt(0) as LinearLayout
        val closeButton = menuRow.getChildAt(0) as ImageView
        val closeBackgroundBefore = closeButton.background
        val clipboardContainer = (0 until menuRow.childCount)
            .map { menuRow.getChildAt(it) }
            .first { it is FrameLayout } as FrameLayout
        val clipboardButton = clipboardContainer.getChildAt(0)

        // Force another layout pass on menuRow with identical bounds so OnLayoutChangeListener
        // definitely fires; it must neither request layout on children nor rebuild the close drawable.
        var rowLayoutChangeCalls = 0
        menuRow.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> rowLayoutChangeCalls++ }
        menuRow.requestLayout()
        layoutHost()
        assertEquals(1, rowLayoutChangeCalls)
        assertFalse(clipboardButton.isLayoutRequested)
        assertFalse(clipboardContainer.isLayoutRequested)
        assertFalse(menuRow.isLayoutRequested)
        assertSame(closeBackgroundBefore, closeButton.background)
    }
}
