package rocks.pkb.plektra.inputmethod

import android.graphics.Point
import android.graphics.Rect
import android.graphics.Region
import android.os.Looper
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.accessibility.AccessibilityNodeInfo
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import rocks.pkb.plektra.SettingsManager
import rocks.pkb.plektra.inputmethod.ui.LedStatusView
import java.util.concurrent.TimeUnit

/** The contour LEDs beside an outer key are part of that key's touch area. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], qualifiers = "w478dp-h850dp-360dpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class OuterKeyLedTouchTest {
    private val activity by lazy { Robolectric.buildActivity(android.app.Activity::class.java).setup().get() }

    private class Counter(var clicks: Int = 0, var longClicks: Int = 0)

    @Test
    fun tapOnLedBesideOuterKeyClicksThatKey() {
        val bar = keyboardBar(left = "emoji", right = "settings")
        for (left in listOf(true, false)) {
            val side = if (left) "left" else "right"
            val key = bar.outerKey(left)
            val counter = key.count()
            val point = bar.ledPoint(left, insideDisplay = true)
            bar.touch(MotionEvent.ACTION_DOWN, point, 0)
            idle(150)
            assertTrue("$side key shows its pressed state", key.isPressed)
            bar.touch(MotionEvent.ACTION_UP, point, 150)
            idle(10)
            assertEquals("$side tap clicks the key", 1, counter.clicks)
            assertEquals("$side tap does not long-click", 0, counter.longClicks)
        }
        assertEquals("Taps beside keys never toggle Slim", 0, bar.slimToggles)
    }

    @Test
    fun longPressOnLedBesideOuterKeyLongClicksThatKeyInsteadOfTogglingSlim() {
        val bar = keyboardBar(left = "emoji", right = "settings")
        for (left in listOf(true, false)) {
            val side = if (left) "left" else "right"
            val counter = bar.outerKey(left).count()
            val point = bar.ledPoint(left, insideDisplay = true)
            bar.touch(MotionEvent.ACTION_DOWN, point, 0)
            idle(700)
            bar.touch(MotionEvent.ACTION_UP, point, 700)
            idle(10)
            assertEquals("$side long press reaches the key", 1, counter.longClicks)
            assertEquals("$side long press does not also click", 0, counter.clicks)
        }
        assertEquals(0, bar.slimToggles)
    }

    @Test
    fun touchExplorationOnLedBesideOuterKeyFindsThatKey() {
        val bar = keyboardBar(left = "emoji", right = "settings")
        for (left in listOf(true, false)) {
            val key = bar.outerKey(left)
            val point = bar.ledPoint(left, insideDisplay = true)
            val center = bar.bounds(key).let { Point(it.centerX(), it.centerY()) }
            for (target in listOf(point, center)) {
                bar.hover(MotionEvent.ACTION_HOVER_ENTER, target)
                bar.hover(MotionEvent.ACTION_HOVER_MOVE, target)
                assertTrue("${if (left) "left" else "right"} key is the hovered view at $target", key.isHovered)
                assertFalse(bar.leds.getView()!!.isHovered)
                bar.hover(MotionEvent.ACTION_HOVER_EXIT, target)
            }
        }
    }

    @Test
    fun ledBeyondTheDisplayContourStaysUntouchable() {
        val bar = keyboardBar(left = "emoji", right = "settings")
        val key = bar.outerKey(left = true)
        val counter = key.count()
        val point = bar.ledPoint(left = true, insideDisplay = false)
        bar.touch(MotionEvent.ACTION_DOWN, point, 0)
        idle(700)
        assertFalse(key.isPressed)
        bar.touch(MotionEvent.ACTION_UP, point, 700)
        idle(10)
        assertEquals(0, counter.clicks)
        assertEquals(0, counter.longClicks)
        assertEquals(0, bar.slimToggles)
    }

    @Test
    fun ledWithoutAdjacentOuterKeyKeepsSlimLongPressAndAccessibilityAction() {
        // Slim with only a left menu button: nothing reaches the right display edge.
        rocks.pkb.plektra.KeyboardBarConfiguration.setSlimProfile(activity,
            rocks.pkb.plektra.KeyboardBarProfile(false, false, true, false, false))
        SettingsManager.setSlimStatusBarSlotsLeft(activity, listOf(SettingsManager.STATUS_BAR_BUTTON_SETTINGS))
        SettingsManager.setSlimStatusBarSlotsRight(activity, emptyList())
        val bar = keyboardBar(left = "emoji", right = null, slim = true)
        assertTrue(bar.chrome.geometry.ledsVisible)
        assertNotNull(bar.chrome.geometry.leftSurface)
        assertNull("No key reaches the right edge", bar.chrome.geometry.rightSurface)
        val point = bar.ledPoint(left = false, insideDisplay = true)
        bar.touch(MotionEvent.ACTION_DOWN, point, 0)
        idle(700)
        bar.touch(MotionEvent.ACTION_UP, point, 700)
        idle(10)
        assertEquals("A rail without an adjacent key keeps the Slim gesture", 1, bar.slimToggles)
        bar.hover(MotionEvent.ACTION_HOVER_ENTER, point)
        assertTrue("Touch exploration still finds that rail", bar.leds.getView()!!.isHovered)
        bar.hover(MotionEvent.ACTION_HOVER_EXIT, point)
        val leftPoint = bar.ledPoint(left = true, insideDisplay = true)
        bar.touch(MotionEvent.ACTION_DOWN, leftPoint, 1_000)
        idle(700)
        bar.touch(MotionEvent.ACTION_UP, leftPoint, 1_700)
        idle(10)
        assertEquals("The rail beside the left key still belongs to that key", 1, bar.slimToggles)

        val strip = bar.leds.getView()!!
        val node = strip.createAccessibilityNodeInfo()
        assertTrue("The LED strip keeps its Slim action",
            node.actionList.any { it.id == AccessibilityNodeInfo.ACTION_LONG_CLICK })
        assertTrue(strip.performAccessibilityAction(AccessibilityNodeInfo.ACTION_LONG_CLICK, null))
        assertEquals(2, bar.slimToggles)
    }

    @Test
    fun ledOnlyStripKeepsSlimLongPress() {
        SettingsManager.setSlimStatusBarSlotsLeft(activity, emptyList())
        SettingsManager.setSlimStatusBarSlotsRight(activity, emptyList())
        SettingsManager.setSuggestionsEnabled(activity, false)
        SettingsManager.setStatusBarVariationsEnabled(activity, false)
        SettingsManager.setModifierIndicators(activity, setOf(SettingsManager.MODIFIER_INDICATOR_BOTTOM_STRIP))
        val bar = keyboardBar(left = "emoji", right = "settings", slim = true)
        assertNotNull(bar.chrome.ledOnlyReservedHeightPx)
        val strip = bar.leds.getView()!!
        val origin = bar.bounds(strip)
        val point = bar.railPoint(left = true) { x, y ->
            bar.chrome.geometry.ledContains(bar.chrome.width.toFloat(), bar.chrome.height.toFloat(), x.toFloat(), y.toFloat()) &&
                origin.contains(x, y)
        }
        bar.touch(MotionEvent.ACTION_DOWN, point, 0)
        idle(700)
        bar.touch(MotionEvent.ACTION_UP, point, 700)
        idle(10)
        assertEquals(1, bar.slimToggles)
    }

    @Test
    fun hardwareSymPageLedsActAsItsOuterKeys() {
        val bar = keyboardBar(left = "emoji", right = "settings", symPage = 1)
        val keyboard = bar.controller.field("emojiKeyboardContainer") as ViewGroup
        val bottom = keyboard.getChildAt(2) as ViewGroup
        val first = bottom.getChildAt(0)
        val close = bar.controller.field("symSurfaceCloseButton") as View
        assertEquals(bar.bounds(first), Rect().also { bar.chrome.geometry.leftSurface!!.bounds.round(it) })
        assertEquals(bar.bounds(close), Rect().also { bar.chrome.geometry.rightSurface!!.bounds.round(it) })
        for ((left, key) in listOf(true to first, false to close)) {
            val counter = key.count()
            val point = bar.ledPoint(left, insideDisplay = true)
            bar.touch(MotionEvent.ACTION_DOWN, point, 0)
            idle(100)
            bar.touch(MotionEvent.ACTION_UP, point, 100)
            idle(10)
            assertEquals("SYM ${if (left) "first key" else "Close"} receives the LED tap", 1, counter.clicks)
        }
        assertEquals(0, bar.slimToggles)
    }

    private inner class Bar(val controller: StatusBarController, val chrome: ImeChromeLayout, val leds: LedStatusView) {
        var slimToggles = 0

        fun bounds(view: View) = Rect(0, 0, view.width, view.height).also { chrome.offsetDescendantRectToMyCoords(view, it) }

        fun outerKey(left: Boolean): View {
            val surface = Rect().also {
                (if (left) chrome.geometry.leftSurface else chrome.geometry.rightSurface)!!.bounds.round(it)
            }
            fun find(view: View): View? {
                if (view.visibility != View.VISIBLE) return null
                if (view is ViewGroup) for (index in view.childCount - 1 downTo 0) find(view.getChildAt(index))?.let { return it }
                return view.takeIf { it.isClickable && bounds(it) == surface }
            }
            return find(chrome) ?: error("No outer key at $surface")
        }

        /** A point on a rail, within the adjacent outer key's slot if there is one. */
        fun ledPoint(left: Boolean, insideDisplay: Boolean): Point {
            val width = chrome.width.toFloat()
            val height = chrome.height.toFloat()
            val display = Region().apply {
                setPath(chrome.geometry.displayPath(width, height)!!, Region(0, 0, chrome.width, chrome.height))
            }
            val surface = if (left) chrome.geometry.leftSurface else chrome.geometry.rightSurface
            return railPoint(left) { x, y ->
                surface?.bounds?.contains(x.toFloat(), y.toFloat()) != false && display.contains(x, y) == insideDisplay &&
                    chrome.geometry.ledContains(width, height, x.toFloat(), y.toFloat())
            }
        }

        fun railPoint(left: Boolean, accept: (Int, Int) -> Boolean): Point {
            for (segment in leds.layout.segments.filter { (it.x < 0.5f) == left }) {
                val measure = android.graphics.PathMeasure(
                    chrome.geometry.ledRailPath(chrome.width.toFloat(), chrome.height.toFloat(), segment), false)
                val position = FloatArray(2)
                val normal = FloatArray(2)
                var distance = measure.length / 2f
                while (distance > 0f) {
                    measure.getPosTan(distance, position, normal)
                    for (offset in -6..6) {
                        val x = (position[0] - normal[1] * offset).toInt()
                        val y = (position[1] + normal[0] * offset).toInt()
                        if (accept(x, y)) return Point(x, y)
                    }
                    distance -= 1f
                }
            }
            error("No matching ${if (left) "left" else "right"} rail point")
        }

        fun hover(action: Int, point: Point) {
            val event = MotionEvent.obtain(0, 0, action, point.x + 0.5f, point.y + 0.5f, 0)
            event.source = android.view.InputDevice.SOURCE_TOUCHSCREEN
            try { chrome.dispatchGenericMotionEvent(event) } finally { event.recycle() }
        }

        fun touch(action: Int, point: Point, time: Long) {
            val event = MotionEvent.obtain(0, time, action, point.x + 0.5f, point.y + 0.5f, 0)
            try { chrome.dispatchTouchEvent(event) } finally { event.recycle() }
        }
    }

    private fun keyboardBar(left: String, right: String?, slim: Boolean = false, symPage: Int = 0): Bar {
        SettingsManager.setTitan2LayoutEnabled(activity, true)
        SettingsManager.setPhysicalKeyboardProfileOverride(activity, "titan2elite_qwerty")
        SettingsManager.setTitan2EliteRoundedCornerInsetsEnabled(activity, true)
        SettingsManager.setSoftwareKeyboardMode(activity, SettingsManager.SoftwareKeyboardMode.FORCE_HARDWARE)
        SettingsManager.setStatusBarSlotsLeft(activity, listOf(left))
        SettingsManager.setStatusBarSlotsRight(activity, listOfNotNull(right))
        val controller = StatusBarController(activity,
            clipboardHistoryManager = rocks.pkb.plektra.clipboard.ClipboardHistoryManager(activity))
        if (slim) controller.setSlimModeActive(true)
        val leds = controller.field("ledStatusView") as LedStatusView
        leds.bottomCornerRadiiPx = RADII
        val mappings = mapOf(KeyEvent.KEYCODE_Q to "0", KeyEvent.KEYCODE_A to "*",
            KeyEvent.KEYCODE_Z to "7", KeyEvent.KEYCODE_M to ".")
        controller.update(snapshot(symPage), symMappings = mappings)
        val chrome = controller.field("statusBarLayout") as ImeChromeLayout
        activity.setContentView(chrome, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT))
        chrome.bottomCornerRadiiPx = RADII
        (controller.field("emojiKeyboardContainer") as View).translationY = 0f
        idle(1_000)
        assertTrue(chrome.height > 0)
        return Bar(controller, chrome, leds).also { bar ->
            controller.onMinimalUiToggleRequested = { bar.slimToggles++ }
        }
    }

    private fun View.count(): Counter = Counter().also { counter ->
        setOnClickListener { counter.clicks++ }
        setOnLongClickListener { counter.longClicks++; true }
    }

    private fun idle(milliseconds: Long) = shadowOf(Looper.getMainLooper()).idleFor(milliseconds, TimeUnit.MILLISECONDS)

    private fun StatusBarController.field(name: String): Any? =
        javaClass.getDeclaredField(name).apply { isAccessible = true }.get(this)

    private fun snapshot(page: Int) = StatusBarController.StatusSnapshot(false, false, false,
        false, false, false, false, false, false, false, page)

    private companion object {
        val RADII = 110 to 110
    }
}
