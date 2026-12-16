package rocks.pkb.plektra.inputmethod.statusbar

import android.app.Activity
import android.content.Context
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Rect
import android.graphics.drawable.ShapeDrawable
import android.os.Looper
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.widget.TextViewCompat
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
import org.robolectric.annotation.GraphicsMode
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

    private class CountingTextView(context: Context) : TextView(context) {
        var setPaddingCalls = 0
        var requestLayoutCalls = 0

        fun resetCounters() {
            setPaddingCalls = 0
            requestLayoutCalls = 0
        }

        override fun setPadding(left: Int, top: Int, right: Int, bottom: Int) {
            setPaddingCalls++
            super.setPadding(left, top, right, bottom)
        }

        override fun requestLayout() {
            requestLayoutCalls++
            super.requestLayout()
        }
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun keyboardBarRowGeometry_textBaselineAndPaddingStayConstantAcrossAscendersAndDescenders() {
        val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
        val container = FrameLayout(activity)
        val button = CountingTextView(activity).apply {
            gravity = Gravity.CENTER
            includeFontPadding = false
            setTextSize(TypedValue.COMPLEX_UNIT_PX, 28f)
            setPadding(8, 3, 8, 3)
            text = "H"
        }
        KeyboardBarRowGeometry.style(
            view = button,
            normal = Color.DKGRAY,
            pressed = Color.BLUE,
            radius = 8f,
            border = Color.GRAY,
            borderWidth = 1
        )
        container.addView(button, FrameLayout.LayoutParams(200, 48))
        activity.setContentView(container)
        shadowOf(Looper.getMainLooper()).idle()

        fun layoutAndPreDraw() {
            button.forceLayout()
            container.forceLayout()
            container.measure(
                View.MeasureSpec.makeMeasureSpec(200, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(48, View.MeasureSpec.EXACTLY)
            )
            container.layout(0, 0, 200, 48)
            button.viewTreeObserver.dispatchOnPreDraw()
            if (button.isLayoutRequested || button.layout == null) {
                button.forceLayout()
                container.forceLayout()
                container.measure(
                    View.MeasureSpec.makeMeasureSpec(200, View.MeasureSpec.EXACTLY),
                    View.MeasureSpec.makeMeasureSpec(48, View.MeasureSpec.EXACTLY)
                )
                container.layout(0, 0, 200, 48)
            }
        }

        layoutAndPreDraw()
        val capBounds = Rect().also { button.paint.getTextBounds("H", 0, 1, it) }
        val descenderBounds = Rect().also { button.paint.getTextBounds("ja", 0, 2, it) }
        assertTrue(
            "Native text bounds should distinguish 'H' ($capBounds) from 'ja' ($descenderBounds)",
            capBounds.exactCenterY() != descenderBounds.exactCenterY()
        )
        val referencePadding = listOf(button.paddingLeft, button.paddingTop, button.paddingRight, button.paddingBottom)
        val referenceBaseline = button.baseline
        assertEquals("Flat buttons must keep symmetric left padding", 8, button.paddingLeft)
        assertEquals("Flat buttons must keep symmetric right padding", 8, button.paddingRight)
        assertTrue(
            "Baseline must be measured after layout, got $referenceBaseline (layout=${button.layout}, padding=$referencePadding)",
            referenceBaseline > 0
        )

        button.resetCounters()
        for (word in listOf("ja", "Hg", "aus", "Typ", "H")) {
            button.text = word
            layoutAndPreDraw()
            assertEquals("Padding changed for '$word'", referencePadding,
                listOf(button.paddingLeft, button.paddingTop, button.paddingRight, button.paddingBottom))
            assertEquals("Baseline jumped for '$word'", referenceBaseline, button.baseline)
        }
        assertEquals("Word changes must not trigger setPadding", 0, button.setPaddingCalls)
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun keyboardBarRowGeometry_autoSizeTextUsesActualTextSizeWithoutOverwritingIt() {
        val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
        val container = FrameLayout(activity)
        val button = TextView(activity).apply {
            gravity = Gravity.CENTER
            includeFontPadding = false
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
            setPadding(4, 2, 4, 2)
            setTextSize(TypedValue.COMPLEX_UNIT_PX, 32f)
            TextViewCompat.setAutoSizeTextTypeUniformWithConfiguration(
                this, 10, 32, 1, TypedValue.COMPLEX_UNIT_PX
            )
            text = "Supercalifragilisticexpialidocious"
        }
        KeyboardBarRowGeometry.style(
            view = button,
            normal = Color.DKGRAY,
            pressed = Color.BLUE,
            radius = 8f,
            border = Color.GRAY,
            borderWidth = 1
        )
        container.addView(button, FrameLayout.LayoutParams(90, 40))
        activity.setContentView(container)
        shadowOf(Looper.getMainLooper()).idle()

        container.measure(
            View.MeasureSpec.makeMeasureSpec(90, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(40, View.MeasureSpec.EXACTLY)
        )
        container.layout(0, 0, 90, 40)
        val shrunkSize = button.textSize
        assertTrue("Expected auto-size to shrink below 32px, got $shrunkSize", shrunkSize < 32f)

        button.viewTreeObserver.dispatchOnPreDraw()
        assertEquals("Auto-sized textSize must not be overwritten", shrunkSize, button.textSize, 0.01f)

        // Verify the shrunken word's actual TextView baseline matches the exact anchored baseline
        // of an unshrunk word at anchorSize (mixed (capHeight + xHeight)/4 reference).
        val rawBaseMetrics = android.text.TextPaint(button.paint).apply { textSize = 32f }.fontMetrics
        val rawBaseLineHeight = rawBaseMetrics.descent - rawBaseMetrics.ascent
        val availBaseHeight = (40 - 2 - 2).toFloat()
        val anchorSize = if (rawBaseLineHeight > availBaseHeight) {
            (32f * (availBaseHeight / rawBaseLineHeight)).coerceAtLeast(10f)
        } else {
            32f
        }
        val anchorPaint = android.text.TextPaint(button.paint).apply { textSize = anchorSize }
        val capBounds = Rect().also { anchorPaint.getTextBounds("H", 0, 1, it) }
        val xBounds = Rect().also { anchorPaint.getTextBounds("x", 0, 1, it) }
        val anchorCenterY = -(capBounds.height() + xBounds.height()) / 4f
        val anchorFmInt = anchorPaint.fontMetricsInt
        val anchorShift = kotlin.math.round(2f * ((anchorFmInt.ascent + anchorFmInt.descent) / 2f - anchorCenterY)).toInt()
        val anchorTop = if (anchorShift >= 0) 2 + (anchorShift - minOf(2, anchorShift / 2)) else 2 - minOf(2, -anchorShift / 2)
        val anchorBottom = if (anchorShift >= 0) 2 - minOf(2, anchorShift / 2) else 2 + (-anchorShift - minOf(2, -anchorShift / 2))
        val expectedBaseline = anchorTop + ((40 - anchorTop - anchorBottom - (anchorFmInt.descent - anchorFmInt.ascent)) shr 1) - anchorFmInt.ascent
        button.requestLayout()
        container.measure(
            View.MeasureSpec.makeMeasureSpec(90, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(40, View.MeasureSpec.EXACTLY)
        )
        container.layout(0, 0, 90, 40)
        assertEquals(expectedBaseline, button.baseline)
        assertEquals(4, button.paddingLeft)
        assertEquals(4, button.paddingRight)

        // Repeated layout + PreDraw passes must remain stable (no auto-size <-> padding oscillation).
        val settledPadding = listOf(button.paddingLeft, button.paddingTop, button.paddingRight, button.paddingBottom)
        val settledSize = button.textSize
        repeat(6) {
            button.forceLayout()
            container.forceLayout()
            container.measure(
                View.MeasureSpec.makeMeasureSpec(90, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(40, View.MeasureSpec.EXACTLY)
            )
            container.layout(0, 0, 90, 40)
            button.viewTreeObserver.dispatchOnPreDraw()
            assertEquals(settledSize, button.textSize, 0.01f)
            assertEquals(settledPadding,
                listOf(button.paddingLeft, button.paddingTop, button.paddingRight, button.paddingBottom))
        }
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun keyboardBarRowGeometry_zeroBasePaddingAutoSizeSettlesWithoutOscillation() {
        val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
        val container = FrameLayout(activity)
        val button = TextView(activity).apply {
            gravity = Gravity.CENTER
            includeFontPadding = true
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
            setPadding(0, 0, 0, 0)
            TextViewCompat.setAutoSizeTextTypeUniformWithConfiguration(
                this, 6, 36, 1, TypedValue.COMPLEX_UNIT_PX
            )
            text = "ä"
        }
        KeyboardBarRowGeometry.style(
            view = button,
            normal = Color.DKGRAY,
            pressed = Color.BLUE,
            radius = 8f,
            border = Color.GRAY,
            borderWidth = 1
        )
        container.addView(button, FrameLayout.LayoutParams(48, 36))
        activity.setContentView(container)
        shadowOf(Looper.getMainLooper()).idle()

        fun layoutAndPreDraw() {
            button.forceLayout()
            container.forceLayout()
            container.measure(
                View.MeasureSpec.makeMeasureSpec(48, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(36, View.MeasureSpec.EXACTLY)
            )
            container.layout(0, 0, 48, 36)
            button.viewTreeObserver.dispatchOnPreDraw()
        }

        // First two passes allow initial optical padding + any single auto-size shrink to converge.
        repeat(2) { layoutAndPreDraw() }
        val settledSize = button.textSize
        val settledPadding = listOf(button.paddingLeft, button.paddingTop, button.paddingRight, button.paddingBottom)
        val settledBaseline = button.baseline

        repeat(6) {
            layoutAndPreDraw()
            assertEquals("Auto-size must stay stable across passes", settledSize, button.textSize, 0.01f)
            assertEquals("Padding must stay stable across passes", settledPadding,
                listOf(button.paddingLeft, button.paddingTop, button.paddingRight, button.paddingBottom))
            assertEquals("Baseline must stay stable across passes", settledBaseline, button.baseline)
        }
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun keyboardBarRowGeometry_curvedOuterSlotKeepsAnchoredBaselineAndFixedHorizontalPaddingAcrossWords() {
        val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
        rocks.pkb.plektra.SettingsManager.setTitan2EliteRoundedCornerInsetsEnabled(activity, true)
        try {
            val chrome = rocks.pkb.plektra.inputmethod.ImeChromeLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                bottomCornerRadiiPx = 100 to 100
            }
            val row = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER
                isBaselineAligned = false
            }
            fun makeSlot(initialText: String) = TextView(activity).apply {
                gravity = Gravity.CENTER
                includeFontPadding = false
                maxLines = 1
                ellipsize = android.text.TextUtils.TruncateAt.END
                setPadding(8, 6, 8, 6)
                TextViewCompat.setAutoSizeTextTypeUniformWithConfiguration(
                    this, 10, 28, 1, TypedValue.COMPLEX_UNIT_PX
                )
                text = initialText
                KeyboardBarRowGeometry.style(
                    view = this,
                    normal = Color.DKGRAY,
                    pressed = Color.BLUE,
                    radius = 8f,
                    border = Color.GRAY,
                    borderWidth = 1
                )
                layoutParams = LinearLayout.LayoutParams(0, 96, 1f)
            }
            val leftSlot = makeSlot("ja")
            val centerSlot = makeSlot("Hg")
            val rightSlot = makeSlot("aus")
            row.addView(leftSlot)
            row.addView(centerSlot)
            row.addView(rightSlot)
            KeyboardBarRowGeometry.bind(row, listOf(leftSlot, centerSlot, rightSlot))
            chrome.addView(row, LinearLayout.LayoutParams(900, 96))
            activity.setContentView(chrome)
            shadowOf(Looper.getMainLooper()).idle()

            fun settle() {
                repeat(2) {
                    leftSlot.requestLayout()
                    centerSlot.requestLayout()
                    rightSlot.requestLayout()
                    chrome.measure(
                        View.MeasureSpec.makeMeasureSpec(900, View.MeasureSpec.EXACTLY),
                        View.MeasureSpec.makeMeasureSpec(96, View.MeasureSpec.EXACTLY)
                    )
                    chrome.layout(0, 0, 900, 96)
                    KeyboardBarRowGeometry.updateRows(chrome)
                    leftSlot.viewTreeObserver.dispatchOnPreDraw()
                    centerSlot.viewTreeObserver.dispatchOnPreDraw()
                    rightSlot.viewTreeObserver.dispatchOnPreDraw()
                }
                if (leftSlot.layout == null || centerSlot.layout == null || rightSlot.layout == null) {
                    leftSlot.requestLayout()
                    centerSlot.requestLayout()
                    rightSlot.requestLayout()
                    chrome.measure(
                        View.MeasureSpec.makeMeasureSpec(900, View.MeasureSpec.EXACTLY),
                        View.MeasureSpec.makeMeasureSpec(96, View.MeasureSpec.EXACTLY)
                    )
                    chrome.layout(0, 0, 900, 96)
                }
            }

            settle()
            assertTrue(leftSlot.background is CurvedCornerButtonDrawable)
            assertFalse(centerSlot.background is CurvedCornerButtonDrawable)
            assertTrue(rightSlot.background is CurvedCornerButtonDrawable)

            val expectedLeftPadH = leftSlot.paddingLeft to leftSlot.paddingRight
            val expectedLeftPadV = leftSlot.paddingTop to leftSlot.paddingBottom
            val expectedBaseline = centerSlot.baseline
            assertTrue("Curved left slot should inset from rounded corner", leftSlot.paddingLeft > 8)
            assertEquals("Outer curved slot must share baseline with center flat slot", expectedBaseline, leftSlot.baseline)

            val addIcon = ShapeDrawable().apply {
                intrinsicWidth = 18
                intrinsicHeight = 18
                setBounds(0, 0, 18, 18)
            }
            for ((word, drawable) in listOf(
                "ja" to null,
                "Hg" to null,
                "aus" to null,
                "Typ" to null,
                "internationalisation" to addIcon,
                "Donaudampfschifffahrtsgesellschaft" to null
            )) {
                leftSlot.text = word
                leftSlot.setCompoundDrawables(null, null, drawable, null)
                leftSlot.compoundDrawablePadding = if (drawable != null) 6 else 0
                settle()
                assertEquals(
                    "Horizontal padding must stay constant for '$word'",
                    expectedLeftPadH, leftSlot.paddingLeft to leftSlot.paddingRight
                )
                assertEquals("Baseline must stay anchored for '$word' (textSize=${leftSlot.textSize})",
                    expectedBaseline, leftSlot.baseline)
                if (word == "internationalisation" || word == "Donaudampfschifffahrtsgesellschaft") {
                    assertTrue("Expected '$word' to auto-size smaller than ${centerSlot.textSize}, got ${leftSlot.textSize}",
                        leftSlot.textSize < centerSlot.textSize)
                } else {
                    assertEquals("Vertical padding must stay constant for '$word'",
                        expectedLeftPadV, leftSlot.paddingTop to leftSlot.paddingBottom)
                }
            }
        } finally {
            rocks.pkb.plektra.SettingsManager.getPreferences(activity).edit().clear().commit()
        }
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun keyboardBarRowGeometry_setBaseTextSizeHandlesAutoSizeToFixedModeTransitions() {
        val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
        val container = FrameLayout(activity)
        val button = TextView(activity).apply {
            gravity = Gravity.CENTER
            includeFontPadding = false
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
            setPadding(8, 4, 8, 4)
            setTextSize(TypedValue.COMPLEX_UNIT_PX, 16f)
            TextViewCompat.setAutoSizeTextTypeUniformWithConfiguration(
                this, 10, 24, 1, TypedValue.COMPLEX_UNIT_PX
            )
            text = "Wort"
        }
        KeyboardBarRowGeometry.style(
            view = button,
            normal = Color.DKGRAY,
            pressed = Color.BLUE,
            radius = 8f,
            border = Color.GRAY,
            borderWidth = 1
        )
        container.addView(button, FrameLayout.LayoutParams(200, 48))
        activity.setContentView(container)
        shadowOf(Looper.getMainLooper()).idle()

        fun settle() {
            button.forceLayout()
            container.forceLayout()
            container.measure(
                View.MeasureSpec.makeMeasureSpec(200, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(48, View.MeasureSpec.EXACTLY)
            )
            container.layout(0, 0, 200, 48)
            button.viewTreeObserver.dispatchOnPreDraw()
        }

        settle()
        // Switch from auto-size to fixed size larger than initially captured 16px.
        TextViewCompat.setAutoSizeTextTypeWithDefaults(button, TextViewCompat.AUTO_SIZE_TEXT_TYPE_NONE)
        KeyboardBarRowGeometry.setBaseTextSize(button, 28f)
        settle()
        assertEquals(28f, button.textSize, 0.01f)

        // Update fixed base text size again (e.g. suggestionsHeightScale change).
        KeyboardBarRowGeometry.setBaseTextSize(button, 32f)
        settle()
        assertEquals(32f, button.textSize, 0.01f)

        // Switch back to auto-size with a long word -> must shrink cleanly without being reverted to 32px.
        TextViewCompat.setAutoSizeTextTypeUniformWithConfiguration(
            button, 10, 32, 1, TypedValue.COMPLEX_UNIT_PX
        )
        button.text = "Supercalifragilisticexpialidocious"
        settle()
        assertTrue("Expected auto-size to shrink below 32px, got ${button.textSize}", button.textSize < 32f)
        val shrunk = button.textSize
        button.viewTreeObserver.dispatchOnPreDraw()
        assertEquals(shrunk, button.textSize, 0.01f)
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun keyboardBarRowGeometry_placeGroupAppliesBasePaddingOnCurvedActionSlotAndClearsDescenders() {
        val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
        rocks.pkb.plektra.SettingsManager.setTitan2EliteRoundedCornerInsetsEnabled(activity, true)
        try {
            val chrome = rocks.pkb.plektra.inputmethod.ImeChromeLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                bottomCornerRadiiPx = 80 to 80
            }
            val actionSlot = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                setPadding(8, 8, 8, 8)
                addView(ImageView(activity), LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f))
            }
            KeyboardBarRowGeometry.style(
                view = actionSlot,
                normal = Color.DKGRAY,
                pressed = Color.BLUE,
                radius = 8f,
                border = Color.GRAY,
                borderWidth = 1,
                left = true
            )
            val symKey = FrameLayout(activity)
            val contentText = TextView(activity).apply {
                text = "_"
                gravity = Gravity.CENTER
                setTextSize(TypedValue.COMPLEX_UNIT_PX, 24f)
            }
            val labelText = TextView(activity).apply {
                text = "Q"
                gravity = Gravity.TOP or Gravity.END
                setTextSize(TypedValue.COMPLEX_UNIT_PX, 12f)
            }
            val contentGroup = FrameLayout(activity).apply {
                addView(contentText, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
                addView(labelText, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
            }
            symKey.addView(contentGroup, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
            KeyboardBarRowGeometry.style(
                view = symKey,
                normal = Color.DKGRAY,
                pressed = Color.BLUE,
                radius = 8f,
                border = Color.GRAY,
                borderWidth = 1,
                content = contentGroup,
                right = true
            )

            chrome.addView(actionSlot, LinearLayout.LayoutParams(200, 80))
            chrome.addView(symKey, LinearLayout.LayoutParams(120, 80))
            activity.setContentView(chrome)
            shadowOf(Looper.getMainLooper()).idle()

            fun layoutChrome() {
                chrome.forceLayout()
                chrome.measure(
                    View.MeasureSpec.makeMeasureSpec(200, View.MeasureSpec.EXACTLY),
                    View.MeasureSpec.makeMeasureSpec(160, View.MeasureSpec.EXACTLY)
                )
                chrome.layout(0, 0, 200, 160)
                actionSlot.viewTreeObserver.dispatchOnPreDraw()
                symKey.viewTreeObserver.dispatchOnPreDraw()
            }

            layoutChrome()
            assertTrue(actionSlot.background is CurvedCornerButtonDrawable)
            assertEquals(listOf(8, 8, 8, 8),
                listOf(actionSlot.paddingLeft, actionSlot.paddingTop, actionSlot.paddingRight, actionSlot.paddingBottom))

            // Updating base padding while curved (e.g. toggling Slim mode) must apply immediately.
            KeyboardBarRowGeometry.setBasePadding(actionSlot, 4, 4, 4, 4)
            assertEquals(listOf(4, 4, 4, 4),
                listOf(actionSlot.paddingLeft, actionSlot.paddingTop, actionSlot.paddingRight, actionSlot.paddingBottom))

            // Descender glyph in placeGroup must be scaled/translated cleanly without NaN or zero scale.
            assertTrue(symKey.background is CurvedCornerButtonDrawable)
            assertTrue(contentText.scaleX > 0f && contentText.scaleX <= 1f)
            assertFalse(contentText.translationY.isNaN())
            assertFalse(labelText.translationY.isNaN())
        } finally {
            rocks.pkb.plektra.SettingsManager.getPreferences(activity).edit().clear().commit()
        }
    }

    private class LayoutGuardedTextView(context: Context) : TextView(context) {
        var simulateInLayout = false
        var requestLayoutDuringLayoutCalls = 0

        override fun isInLayout(): Boolean = simulateInLayout || super.isInLayout()

        override fun requestLayout() {
            if (isInLayout) {
                requestLayoutDuringLayoutCalls++
            }
            super.requestLayout()
        }
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun keyboardBarRowGeometry_doesNotCallRequestLayoutDuringLayoutPass() {
        val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
        val container = FrameLayout(activity)
        val button = LayoutGuardedTextView(activity).apply {
            gravity = Gravity.CENTER
            includeFontPadding = false
            setTextSize(TypedValue.COMPLEX_UNIT_PX, 28f)
            setPadding(8, 3, 8, 3)
            text = ""
        }
        KeyboardBarRowGeometry.style(
            view = button,
            normal = Color.DKGRAY,
            pressed = Color.BLUE,
            radius = 8f,
            border = Color.GRAY,
            borderWidth = 1
        )
        container.addView(button, FrameLayout.LayoutParams(240, 48))
        activity.setContentView(container)
        shadowOf(Looper.getMainLooper()).idle()

        fun layoutInLayoutPass() {
            button.requestLayout()
            container.measure(
                View.MeasureSpec.makeMeasureSpec(240, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(48, View.MeasureSpec.EXACTLY)
            )
            button.simulateInLayout = true
            try {
                container.layout(0, 0, 240, 48)
            } finally {
                button.simulateInLayout = false
            }
        }

        // Simulate a pending padding change triggered while the view is inside layout:
        // must defer padding mutation to PreDraw rather than calling requestLayout in layout.
        button.setPadding(8, 3, 8, 3)
        button.simulateInLayout = true
        try {
            KeyboardBarRowGeometry.setBasePadding(button, 10, 5, 10, 5)
        } finally {
            button.simulateInLayout = false
        }
        assertEquals("Must not requestLayout during initial layout pass", 0, button.requestLayoutDuringLayoutCalls)
        assertEquals("Deferred padding must not be applied while in layout", listOf(8, 3, 8, 3),
            listOf(button.paddingLeft, button.paddingTop, button.paddingRight, button.paddingBottom))
        button.viewTreeObserver.dispatchOnPreDraw()
        val expectedPaint = android.text.TextPaint(button.paint).apply { textSize = 28f }
        val capH = Rect().also { expectedPaint.getTextBounds("H", 0, 1, it) }.height()
        val xH = Rect().also { expectedPaint.getTextBounds("x", 0, 1, it) }.height()
        val fmInt = expectedPaint.fontMetricsInt
        val expectedShift = kotlin.math.round(2f * ((fmInt.ascent + fmInt.descent) / 2f - (-(capH + xH) / 4f))).toInt()
        val expectedTopAfter = if (expectedShift >= 0) 5 + (expectedShift - minOf(5, expectedShift / 2)) else 5 - minOf(5, -expectedShift / 2)
        val expectedBottomAfter = if (expectedShift >= 0) 5 - minOf(5, expectedShift / 2) else 5 + (-expectedShift - minOf(5, -expectedShift / 2))
        assertEquals("Deferred left padding must arrive on PreDraw", 10, button.paddingLeft)
        assertEquals("Deferred right padding must arrive on PreDraw", 10, button.paddingRight)
        assertEquals("Deferred top padding must arrive on PreDraw", expectedTopAfter, button.paddingTop)
        assertEquals("Deferred bottom padding must arrive on PreDraw", expectedBottomAfter, button.paddingBottom)

        // Defer a textSize update triggered during layout and verify it arrives on PreDraw.
        button.simulateInLayout = true
        try {
            KeyboardBarRowGeometry.setBaseTextSize(button, 22f)
        } finally {
            button.simulateInLayout = false
        }
        assertEquals("Must not requestLayout when base textSize changes in layout", 0, button.requestLayoutDuringLayoutCalls)
        assertEquals("Deferred textSize must not be applied while in layout", 28f, button.textSize, 0.01f)
        button.viewTreeObserver.dispatchOnPreDraw()
        assertEquals("Deferred textSize must arrive on PreDraw", 22f, button.textSize, 0.01f)

        // Word transitions with and without '+' compound drawable must never requestLayout during layout.
        val addDrawable = ShapeDrawable().apply {
            intrinsicWidth = 18
            intrinsicHeight = 18
            setBounds(0, 0, 18, 18)
        }
        for ((word, drawable) in listOf("ja" to null, "Hg" to addDrawable, "aus" to null, "Typ" to addDrawable)) {
            button.text = word
            button.setCompoundDrawables(null, null, drawable, null)
            layoutInLayoutPass()
            button.viewTreeObserver.dispatchOnPreDraw()
            assertEquals("Must not requestLayout during layout for '$word'", 0, button.requestLayoutDuringLayoutCalls)
        }
    }

    private class LayoutGuardedImageView(context: Context) : ImageView(context) {
        var simulateInLayout = false
        var requestLayoutDuringLayoutCalls = 0

        override fun isInLayout(): Boolean = simulateInLayout || super.isInLayout()

        override fun requestLayout() {
            if (isInLayout) {
                requestLayoutDuringLayoutCalls++
            }
            super.requestLayout()
        }
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun keyboardBarRowGeometry_imageViewScaleTypeDefersDuringLayoutAndAppliesOnPreDraw() {
        val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
        rocks.pkb.plektra.SettingsManager.setTitan2EliteRoundedCornerInsetsEnabled(activity, true)
        try {
            val chrome = rocks.pkb.plektra.inputmethod.ImeChromeLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                bottomCornerRadiiPx = 80 to 80
            }
            val icon = ShapeDrawable().apply {
                intrinsicWidth = 24
                intrinsicHeight = 24
            }
            val button = LayoutGuardedImageView(activity).apply {
                scaleType = ImageView.ScaleType.CENTER
                setImageDrawable(icon)
            }
            KeyboardBarRowGeometry.style(
                view = button,
                normal = Color.DKGRAY,
                pressed = Color.BLUE,
                radius = 8f,
                border = Color.GRAY,
                borderWidth = 1,
                left = true
            )
            chrome.addView(button, LinearLayout.LayoutParams(96, 80))
            activity.setContentView(chrome)
            shadowOf(Looper.getMainLooper()).idle()

            fun layoutInLayoutPass() {
                button.requestLayout()
                chrome.measure(
                    View.MeasureSpec.makeMeasureSpec(300, View.MeasureSpec.EXACTLY),
                    View.MeasureSpec.makeMeasureSpec(80, View.MeasureSpec.EXACTLY)
                )
                button.simulateInLayout = true
                try {
                    chrome.layout(0, 0, 300, 80)
                } finally {
                    button.simulateInLayout = false
                }
            }

            // Force a fresh rounded layout pass after Activity setup by toggling rounded off->on in layout.
            rocks.pkb.plektra.SettingsManager.setTitan2EliteRoundedCornerInsetsEnabled(activity, false)
            KeyboardBarRowGeometry.style(
                view = button,
                normal = Color.DKGRAY,
                pressed = Color.BLUE,
                radius = 8f,
                border = Color.GRAY,
                borderWidth = 1,
                left = true
            )
            assertEquals(ImageView.ScaleType.CENTER, button.scaleType)

            rocks.pkb.plektra.SettingsManager.setTitan2EliteRoundedCornerInsetsEnabled(activity, true)
            button.simulateInLayout = true
            try {
                KeyboardBarRowGeometry.style(
                    view = button,
                    normal = Color.DKGRAY,
                    pressed = Color.BLUE,
                    radius = 8f,
                    border = Color.GRAY,
                    borderWidth = 1,
                    left = true
                )
            } finally {
                button.simulateInLayout = false
            }
            layoutInLayoutPass()
            assertTrue(button.background is CurvedCornerButtonDrawable)
            assertEquals("Must not requestLayout from setScaleType during layout", 0, button.requestLayoutDuringLayoutCalls)
            assertEquals(ImageView.ScaleType.CENTER, button.scaleType)
            button.viewTreeObserver.dispatchOnPreDraw()
            assertEquals(ImageView.ScaleType.MATRIX, button.scaleType)

            // Disable rounded corners: restoring MATRIX -> CENTER must also defer during layout and apply on PreDraw.
            rocks.pkb.plektra.SettingsManager.setTitan2EliteRoundedCornerInsetsEnabled(activity, false)
            button.simulateInLayout = true
            try {
                KeyboardBarRowGeometry.style(
                    view = button,
                    normal = Color.DKGRAY,
                    pressed = Color.BLUE,
                    radius = 8f,
                    border = Color.GRAY,
                    borderWidth = 1,
                    left = true
                )
            } finally {
                button.simulateInLayout = false
            }
            assertEquals("Must not requestLayout from restoring scaleType during layout", 0, button.requestLayoutDuringLayoutCalls)
            assertEquals(ImageView.ScaleType.MATRIX, button.scaleType)
            button.viewTreeObserver.dispatchOnPreDraw()
            assertEquals(ImageView.ScaleType.CENTER, button.scaleType)
        } finally {
            rocks.pkb.plektra.SettingsManager.getPreferences(activity).edit().clear().commit()
        }
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun keyboardBarRowGeometry_hiddenViewSkipsPreDrawAndAppliesWhenShown() {
        val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
        val container = FrameLayout(activity)
        val button = LayoutGuardedTextView(activity).apply {
            gravity = Gravity.CENTER
            includeFontPadding = false
            setTextSize(TypedValue.COMPLEX_UNIT_PX, 28f)
            setPadding(8, 3, 8, 3)
            text = "Hg"
            visibility = View.GONE
        }
        KeyboardBarRowGeometry.style(
            view = button,
            normal = Color.DKGRAY,
            pressed = Color.BLUE,
            radius = 8f,
            border = Color.GRAY,
            borderWidth = 1
        )
        container.addView(button, FrameLayout.LayoutParams(240, 48))
        activity.setContentView(container)
        shadowOf(Looper.getMainLooper()).idle()

        // Defer a geometry update while GONE -> PreDraw must skip because !view.isShown.
        button.layout(0, 0, 240, 48)
        button.setPadding(8, 3, 8, 3)
        button.simulateInLayout = true
        try {
            KeyboardBarRowGeometry.setBasePadding(button, 10, 5, 10, 5)
        } finally {
            button.simulateInLayout = false
        }
        button.viewTreeObserver.dispatchOnPreDraw()
        assertFalse(button.isShown)
        assertEquals(listOf(8, 3, 8, 3),
            listOf(button.paddingLeft, button.paddingTop, button.paddingRight, button.paddingBottom))

        // Become visible -> PreDraw must now apply the deferred padding + optical offset.
        button.visibility = View.VISIBLE
        assertTrue(button.isShown)
        button.viewTreeObserver.dispatchOnPreDraw()
        assertEquals(10, button.paddingLeft)
        assertEquals(10, button.paddingRight)
        assertFalse("Optical padding should be applied once view is shown",
            button.paddingTop == 5 && button.paddingBottom == 5)
    }
}
