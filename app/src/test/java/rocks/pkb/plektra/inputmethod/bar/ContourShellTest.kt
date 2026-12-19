package rocks.pkb.plektra.inputmethod.bar

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Rect
import android.graphics.RectF
import android.view.MotionEvent
import android.view.View
import android.view.accessibility.AccessibilityNodeInfo
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import rocks.pkb.plektra.SettingsManager
import rocks.pkb.plektra.T2eCornerCalibration
import rocks.pkb.plektra.T2eCornerGeometry
import rocks.pkb.plektra.inputmethod.ImeChromeLayout
import rocks.pkb.plektra.inputmethod.StatusBarController
import rocks.pkb.plektra.inputmethod.statusbar.KeyboardBarRowGeometry
import rocks.pkb.plektra.inputmethod.ui.LightGuidePainter
import rocks.pkb.plektra.inputmethod.ui.ModifierLedState
import rocks.pkb.plektra.graphiteKeyboardThemePreset
import rocks.pkb.plektra.toSettingsTheme
import java.io.File
import kotlin.math.roundToInt

/**
 * The keyboard bar styles on the Titan 2 Elite panel (1076 × 1200 px at 360 dpi). Renders each
 * state to build/contour-render.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], qualifiers = "w478dp-h533dp-360dpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ContourShellTest {
    private val smoke = graphiteKeyboardThemePreset()
    private val activity = Robolectric.buildActivity(android.app.Activity::class.java).setup().get()

    private fun controller(shell: String, mode: StatusBarController.Mode = StatusBarController.Mode.INPUT_VIEW): StatusBarController {
        SettingsManager.setKeyboardBarShell(activity, shell)
        SettingsManager.setPhysicalKeyboardProfileOverride(activity, "titan2elite_qwerty")
        SettingsManager.setTitan2EliteRoundedCornerInsetsEnabled(activity, true)
        SettingsManager.setSoftwareKeyboardMode(activity, SettingsManager.SoftwareKeyboardMode.FORCE_HARDWARE)
        SettingsManager.setKeyboardTheme(activity, SettingsManager.KeyboardThemeTarget.HARDWARE, smoke.toSettingsTheme())
        return StatusBarController(activity, mode, clipboardHistoryManager = rocks.pkb.plektra.clipboard.ClipboardHistoryManager(activity))
    }

    private val symMappings = ('A'..'Z').mapIndexed { index, letter ->
        android.view.KeyEvent.keyCodeFromString("KEYCODE_$letter") to "!@#$%^&*()-_=+[]{};:'\",.<>/?"[index].toString()
    }.toMap()

    private fun render(controller: StatusBarController, status: StatusBarController.StatusSnapshot, attach: Boolean = true): ImeChromeLayout {
        controller.update(status, symMappings = symMappings)
        val chrome = controller.getOrCreateLayout() as ImeChromeLayout
        if (attach && chrome.parent == null) activity.setContentView(chrome)
        chrome.bottomCornerRadiiPx = 112 to 112
        chrome.contourShell.cornerRadii = 112 to 112
        controller.refreshContourShell()
        repeat(2) { layout(chrome) }
        shadowOf(android.os.Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(600))
        layout(chrome)
        return chrome
    }

    @Test
    fun bottomRowFollowsTheCornersAndLightGuidesShowModifierStates() {
        val controller = controller(ContourShell.SHELL_CONTOUR)
        val suggestions = listOf("mor", "morgen", "morgens")
        val states = listOf(
            "idle" to snapshot(suggestions),
            "shift-alt" to snapshot(suggestions, shiftOneShot = true, altLatch = true),
            "caps-ctrl-sym" to snapshot(suggestions, caps = true, ctrlOneShot = true, symPressed = true)
        )
        val out = File("build/contour-render").apply { mkdirs() }
        val colors = mutableMapOf<String, List<Int>>()
        for ((label, status) in states) {
            val chrome = render(controller, status)
            assertTrue("The contour bar draws the hardware bar", chrome.contourShell.engaged)
            val bitmap = Bitmap.createBitmap(chrome.width, chrome.height, Bitmap.Config.ARGB_8888)
            Canvas(bitmap).apply { drawColor(Color.WHITE); chrome.draw(this) }
            File(out, "$label.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
            colors[label] = ContourShell.TITAN_2_ELITE.indices.map(chrome.contourShell::segmentColor)
            if (label == "idle") assertGeometry(chrome)
        }
        val segments = ContourShell.TITAN_2_ELITE
        fun at(label: String, state: ModifierLedState?) =
            segments.indices.filter { segments[it].state == state }.map { colors.getValue(label)[it] }
        assertTrue(colors.getValue("idle").all { it == smoke.ledInactive })
        assertEquals("Both corners show Shift", listOf(smoke.ledActive, smoke.ledActive), at("shift-alt", ModifierLedState.SHIFT))
        assertEquals(listOf(smoke.ledLocked), at("shift-alt", ModifierLedState.ALT))
        assertEquals(listOf(smoke.ledLocked, smoke.ledLocked), at("caps-ctrl-sym", ModifierLedState.SHIFT))
        assertEquals(listOf(smoke.ledActive), at("caps-ctrl-sym", ModifierLedState.CTRL))
        assertEquals(listOf(smoke.ledActive), at("caps-ctrl-sym", ModifierLedState.SYM))
    }

    /** The arc style as on a device: the window's insets hand the display's corners to the chrome and to the LED strip. */
    private fun renderArcs(controller: StatusBarController, status: StatusBarController.StatusSnapshot): ImeChromeLayout {
        controller.update(status, symMappings = symMappings)
        val chrome = controller.getOrCreateLayout() as ImeChromeLayout
        if (chrome.parent == null) activity.setContentView(chrome)
        rocks.pkb.plektra.inputmethod.dispatchImeInsets(chrome, captionVisible = false, radius = 112)
        repeat(2) { layout(chrome) }
        shadowOf(android.os.Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(600))
        layout(chrome)
        return chrome
    }

    @Test
    fun theArcsEndInLineWithTheirKeysInnerEdgeAndTop() {
        val controller = controller(ContourShell.SHELL_ARC)
        val chrome = renderArcs(controller, snapshot(listOf("mor", "morgen", "morgens"), shiftOneShot = true, altLatch = true))
        val geometry = chrome.geometry
        val (width, height) = chrome.width.toFloat() to chrome.contentBottom.toFloat()
        assertTrue("Graphite paints the rails with their groove", geometry.ledGlow)
        for (left in listOf(true, false)) {
            val key = (if (left) geometry.leftSurface else geometry.rightSurface)!!.bounds
            val side = if (left) "left" else "right"
            // What a rail paints: its groove, wider than the lit line, with round caps.
            val painted = geometry.ledLayout.segments.filter { (it.x < 0.5f) == left }.map { segment ->
                val half = geometry.ledStrokeWidth(segment) * LightGuidePainter.GROOVE_SCALE / 2f
                RectF().also { geometry.ledSectionPath(width, height, segment).computeBounds(it, true) }.apply { inset(-half, -half) }
            }
            assertTrue("$side: rails are drawn", painted.isNotEmpty() && painted.all { it.height() > 0f })
            // Extend the key's top edge sideways and its inner edge downwards: no rail crosses either line,
            // and the rails reach both.
            assertEquals("$side: the rails end in line with the key's top", key.top, painted.minOf { it.top }, 0.75f)
            if (left) assertEquals("left: the rails end in line with the key's inner edge", key.right, painted.maxOf { it.right }, 0.75f)
            else assertEquals("right: the rails end in line with the key's inner edge", key.left, painted.minOf { it.left }, 0.75f)
            for (rail in painted) {
                assertTrue("$side: no rail rises above the key's top (${rail.top} < ${key.top})", rail.top >= key.top - 0.75f)
                assertTrue("$side: no rail passes the key's inner edge",
                    if (left) rail.right <= key.right + 0.75f else rail.left >= key.left - 0.75f)
            }
        }
    }

    @Test
    fun aLitArcFadesOutAboveItsEndInsteadOfBeingCutByTheStrip() {
        val controller = controller(ContourShell.SHELL_ARC)
        val suggestions = listOf("mor", "morgen", "morgens")
        renderArcs(controller, snapshot(suggestions))
        val chrome = renderArcs(controller, snapshot(suggestions, shiftOneShot = true, altLatch = true))
        val strip = chrome.indicatorView!!
        val stripTop = android.graphics.Rect(0, 0, strip.width, strip.height).also { chrome.offsetDescendantRectToMyCoords(strip, it) }.top
        val glowTop = chrome.geometry.ledGlowTop(chrome.width.toFloat(), chrome.contentBottom.toFloat())
        assertNotNull("Graphite's guides glow", glowTop)
        assertTrue("The strip reaches the halo's end ($stripTop, halo $glowTop, content above ${chrome.geometry.ledContentAbove})",
            stripTop + strip.paddingTop <= maxOf(glowTop!!, chrome.geometry.ledContentAbove))

        val bitmap = Bitmap.createBitmap(chrome.width, chrome.height, Bitmap.Config.ARGB_8888)
        Canvas(bitmap).apply { drawColor(Color.WHITE); chrome.draw(this) }
        File(File("build/contour-render").apply { mkdirs() }, "arc-shift-alt.png").outputStream().use {
            bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)
        }
        fun step(x: Int, y: Int): Int {
            val (here, above) = bitmap.getPixel(x, y) to bitmap.getPixel(x, y - 1)
            return maxOf(kotlin.math.abs(Color.red(here) - Color.red(above)), kotlin.math.abs(Color.green(here) - Color.green(above)),
                kotlin.math.abs(Color.blue(here) - Color.blue(above)))
        }
        val lit = (stripTop until chrome.contentBottom).maxOf { y -> (0 until bitmap.width).maxOf { x -> Color.red(bitmap.getPixel(x, y)) } }
        assertTrue("The rails are lit ($lit)", lit > 200)
        // A halo that the strip cut off showed as a hard horizontal edge along the strip's top.
        // The strip clips its rails to its padding, so the halo can end anywhere down to there.
        val edge = (stripTop..stripTop + strip.paddingTop).maxOf { y -> (0 until bitmap.width).maxOf { step(it, y) } }
        // The tile above ends with its own border there; a cut-off halo stepped by more than 70.
        assertTrue("The halo has faded out where the strip ends (step $edge at y $stripTop)", edge <= 24)
    }

    @Test
    fun switchingTheSettingKeepsTheViewTreeAndAppliesAtOnce() {
        val controller = controller(ContourShell.SHELL_ARC)
        val status = snapshot(listOf("mor", "morgen", "morgens"))
        val chrome = render(controller, status)
        val children = (0 until chrome.childCount).map(chrome::getChildAt)
        assertFalse(chrome.contourShell.engaged)
        assertTrue("The established LED strip shows", chrome.contourIntegratedIndicators)

        SettingsManager.setKeyboardBarShell(activity, ContourShell.SHELL_CONTOUR)
        controller.refreshContourShell()
        layout(chrome)
        assertSame("Same chrome", chrome, controller.getOrCreateLayout())
        assertEquals("Same children", children, (0 until chrome.childCount).map(chrome::getChildAt))
        assertTrue(chrome.contourShell.engaged)
        assertNotNull(chrome.contourShell.snapshot)
        assertFalse("The LED strip rests while the contour bar draws", chrome.contourIntegratedIndicators)

        SettingsManager.setKeyboardBarShell(activity, ContourShell.SHELL_ARC)
        controller.refreshContourShell()
        layout(chrome)
        assertSame(chrome, controller.getOrCreateLayout())
        assertFalse(chrome.contourShell.engaged)
        assertNull(chrome.contourShell.snapshot)
        assertTrue(chrome.contourIntegratedIndicators)
    }

    @Test
    fun expandedSurfacesPutEveryGuideInTheCornersWithoutExtraHeightOrOverlap() {
        for ((label, status) in listOf(
            "sym" to snapshot(emptyList(), symPage = 1),
            "sym2" to snapshot(emptyList(), symPage = 2),
            "sym5" to snapshot(emptyList(), symPage = 5),
            "emoji" to snapshot(emptyList(), symPage = 4),
            "emoji-search" to snapshot(emptyList(), symPage = 4),
            "clipboard" to snapshot(emptyList(), clipboardOverlay = true)
        )) {
            val controller = controller(ContourShell.SHELL_ARC)
            // The search puts its own bottom row with differently wide tabs under the picker.
            if (label == "emoji-search") controller.requestEmojiPickerSearch()
            val chrome = render(controller, status)
            val legacyHeight = chrome.height
            fun lowestKeys() = KeyboardBarRowGeometry.surfaces(chrome).map { view ->
                RectF(Rect(0, 0, view.width, view.height).also { chrome.offsetDescendantRectToMyCoords(view, it) }) }
                .let { all -> val low = all.maxOf { it.bottom }; all.filter { it.bottom >= low - 1f } }
            val legacyKeys = lowestKeys()
            fun transforms(view: View): Map<View, List<Float>> = buildMap {
                put(view, listOf(view.translationX, view.translationY, view.scaleX, view.scaleY))
                if (view is android.view.ViewGroup) for (i in 0 until view.childCount) putAll(transforms(view.getChildAt(i)))
            }
            val legacyTransforms = transforms(chrome)
            val children = (0 until chrome.childCount).map { chrome.getChildAt(it) to chrome.getChildAt(it).visibility }

            SettingsManager.setKeyboardBarShell(activity, ContourShell.SHELL_CONTOUR)
            controller.refreshContourShell()
            layout(chrome)
            assertEquals("$label: same children and visibility", children,
                (0 until chrome.childCount).map { chrome.getChildAt(it) to chrome.getChildAt(it).visibility })
            assertEquals(ContourShell.Mode.CORNERS, chrome.contourShell.mode)
            assertTrue(chrome.contourShell.engaged)
            assertEquals("$label: no extra height", legacyHeight, chrome.height)
            assertEquals("$label: the lowest row keeps its keys", legacyKeys, lowestKeys())
            val snap = chrome.contourShell.snapshot!!
            assertTrue("$label: guides in the corners", snap.segments.isNotEmpty())
            val (leftEnd, rightStart) = snap.cornerZones!!
            for ((_, line) in snap.segments) for (p in line.points)
                assertTrue("$label: guides stay in the corners", p.x <= leftEnd + 1f || p.x >= rightStart - 1f)
            // What is drawn, not the model: the light guides (full groove, lit) may only change
            // panel pixels, never pixels of keys, tabs, icons or text.
            // Calm guides: every segment a real light guide, both corners the same extent.
            val density = chrome.resources.displayMetrics.density
            for ((segment, line) in snap.segments)
                assertTrue("$label: ${segment.state} is ${line.length} px, not a fragment", line.length >= 8f * density)
            fun extent(left: Boolean) = snap.segments.filter { it.first.left == left }.flatMap { it.second.points }.let { points ->
                fun x(p: Pt) = if (left) p.x else chrome.width - p.x
                listOf(points.minOf { it.y }, points.maxOf { it.y }, points.minOf(::x), points.maxOf(::x))
            }
            extent(true).zip(extent(false)).forEach { (l, r) -> assertEquals("$label: both corners mirror", l, r, 2f) }
            assertGuidesOnlyOnPanel(chrome, controller, label)
            saveRender(chrome, "corners-$label")

            // Back on the established chrome, every moved icon is where it was.
            SettingsManager.setKeyboardBarShell(activity, ContourShell.SHELL_ARC)
            controller.refreshContourShell()
            layout(chrome)
            val after = transforms(chrome)
            assertEquals("$label: nothing stays moved", legacyTransforms.filterKeys { it in after }, after.filterKeys { it in legacyTransforms })
        }
    }

    @Test
    fun keyShadowsRunPastTheKeyBottom() {
        val controller = controller(ContourShell.SHELL_CONTOUR)
        val chrome = render(controller, snapshot(listOf("a", "b", "c")))
        val snap = chrome.contourShell.snapshot!!
        val bitmap = Bitmap.createBitmap(chrome.width, chrome.height, Bitmap.Config.ARGB_8888)
        Canvas(bitmap).apply { drawColor(smoke.background); chrome.draw(this) }
        val key = KeyboardBarRowGeometry.surfaces(chrome).map { bounds(chrome, it) }
            .filter { it.bottom >= snap.keyBottom - 1f }.minByOrNull { kotlin.math.abs(it.centerX() - chrome.width / 2) }!!
        val x = key.centerX()
        // Zoomed crop of the key bottom for review.
        val crop = Bitmap.createBitmap(bitmap, key.left - 12, key.bottom - 40, key.width() + 24, chrome.height - key.bottom + 40)
        File("build/contour-render").apply { mkdirs() }.resolve("shadow-zoom.png").outputStream().use {
            Bitmap.createScaledBitmap(crop, crop.width * 6, crop.height * 6, false).compress(Bitmap.CompressFormat.PNG, 100, it)
        }
        val below = bitmap.getPixel(x, (snap.keyBottom + 2f).toInt())
        val panel = bitmap.getPixel(x, (snap.keyBottom + 10f * chrome.resources.displayMetrics.density).toInt().coerceAtMost(chrome.height - 1))
        assertTrue("The soft shadow continues below the key instead of ending at its edge",
            Color.red(below) + Color.green(below) + Color.blue(below) < Color.red(panel) + Color.green(panel) + Color.blue(panel) - 6)
        val density = chrome.resources.displayMetrics.density
        assertTrue("No extra height for the shadow", chrome.height - snap.keyBottom <= 8f * density + 6f)
    }

    @Test
    fun ledOnlyPutsEveryGuideInTheRoundedCorners() {
        val controller = ledOnlyController(ContourShell.SHELL_CONTOUR)
        val chrome = render(controller, snapshot(emptyList(), shiftOneShot = true))
        assertNotNull(chrome.ledOnlyReservedHeightPx)
        val shell = chrome.contourShell
        assertEquals(ContourShell.Mode.LEDS_ONLY, shell.mode)
        assertTrue(shell.engaged)
        val corners = shell.snapshot!!
        assertEquals(ContourShell.TITAN_2_ELITE.size, corners.segments.size)
        val cornerEnd = corners.segments.filter { it.first.left }.maxOf { line -> line.second.points.maxOf { it.x } }
        assertTrue("The straight edge stays free", cornerEnd < chrome.width * 0.2f)
        assertEquals("Shift lights", smoke.ledActive,
            shell.segmentColor(ContourShell.TITAN_2_ELITE.indexOfFirst { it.state == ModifierLedState.SHIFT }))
        saveRender(chrome, "led-only-corners")
    }

    private fun ledOnlyController(shell: String): StatusBarController {
        val controller = controller(shell, StatusBarController.Mode.CANDIDATES_ONLY)
        SettingsManager.setSlimStatusBarSlotsLeft(activity, emptyList())
        SettingsManager.setSlimStatusBarSlotsRight(activity, emptyList())
        SettingsManager.setSuggestionsEnabled(activity, false)
        SettingsManager.setStatusBarVariationsEnabled(activity, false)
        SettingsManager.setModifierIndicators(activity, setOf(SettingsManager.MODIFIER_INDICATOR_BOTTOM_STRIP))
        controller.setSlimModeActive(true)
        return controller
    }

    @Test
    fun ledOnlyGuidesFitTheirSurfaceInEverySpacingAndCalibration() {
        val controller = ledOnlyController(ContourShell.SHELL_CONTOUR)
        val chrome = render(controller, snapshot(emptyList(), shiftOneShot = true))
        val density = chrome.resources.displayMetrics.density
        val reach = LightGuidePainter.reach(ContourShell.STROKE_DP * density)
        for (calibration in listOf(T2eCornerCalibration.NEUTRAL, T2eCornerCalibration(), T2eCornerCalibration().copy(size = 1.35f))) {
            calibration.save(activity)
            for (spacing in listOf("compact", "roomy")) {
                SettingsManager.setContourLightGuideSpacing(activity, spacing)
                controller.refreshContourShell()
                layout(chrome)
                val height = chrome.height
                repeat(3) { layout(chrome); assertEquals("$spacing: stable height", height, chrome.height) }
                val label = "$spacing/$calibration"
                val snap = chrome.contourShell.snapshot!!
                assertEquals(label, ContourShell.TITAN_2_ELITE.size, snap.segments.size)
                val points = snap.segments.flatMap { it.second.points }
                // Groove, round caps and the full glow stay on the surface; the input region stays the strip.
                assertTrue("$label: guides with glow fit below the top, top ${points.minOf { it.y }}", points.minOf { it.y } - reach >= 0f)
                assertTrue("$label: guides fit above the bottom", points.maxOf { it.y } + LightGuidePainter.GROOVE_SCALE * ContourShell.STROKE_DP * density / 2f <= height)
                assertTrue("$label: the strip keeps the input region", chrome.ledOnlyReservedHeightPx!! < height)
                saveRender(chrome, "led-only-${spacing}-${calibration.size}")
            }
        }
    }

    @Test
    fun ledOnlyKeepsTheAccessibleLongPressToSlim() {
        fun actions(view: View): List<View> = if (view.visibility != View.VISIBLE ||
            view.importantForAccessibility == View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS) emptyList() else buildList {
            if (view.createAccessibilityNodeInfo().actionList.any { it.id == AccessibilityNodeInfo.ACTION_LONG_CLICK }) add(view)
            if (view is android.view.ViewGroup) for (i in 0 until view.childCount) addAll(actions(view.getChildAt(i)))
        }
        val controller = ledOnlyController(ContourShell.SHELL_ARC)
        var toggles = 0
        controller.onMinimalUiToggleRequested = { toggles++ }
        val chrome = render(controller, snapshot(emptyList()))
        val legacy = actions(chrome)
        assertEquals("The LED strip offers its long press", 1, legacy.size)

        SettingsManager.setKeyboardBarShell(activity, ContourShell.SHELL_CONTOUR)
        controller.refreshContourShell()
        layout(chrome)
        assertEquals(ContourShell.Mode.LEDS_ONLY, chrome.contourShell.mode)
        val contour = actions(chrome)
        assertEquals("The light guides offer the same long press", 1, contour.size)
        assertTrue(contour.single().isImportantForAccessibility)
        assertTrue(contour.single().performAccessibilityAction(AccessibilityNodeInfo.ACTION_LONG_CLICK, null))
        assertEquals("It toggles Slim like the strip", 1, toggles)

        SettingsManager.setKeyboardBarShell(activity, ContourShell.SHELL_ARC)
        controller.refreshContourShell()
        layout(chrome)
        assertEquals("Back on the strip, one long press again", 1, actions(chrome).size)
    }

    @Test
    fun pageGuidesStayCompleteCalmAndOffContentAtEveryWidth() {
        for (width in listOf(720, 1076, 1440)) for ((label, status) in listOf(
            "sym" to snapshot(emptyList(), symPage = 1),
            "sym2" to snapshot(emptyList(), symPage = 2),
            "sym5" to snapshot(emptyList(), symPage = 5),
            "emoji" to snapshot(emptyList(), symPage = 4),
            "clipboard" to snapshot(emptyList(), clipboardOverlay = true)
        )) {
            org.robolectric.RuntimeEnvironment.setQualifiers("w${(width / 2.25f).roundToInt()}dp-h533dp-360dpi")
            val controller = controller(ContourShell.SHELL_CONTOUR)
            val chrome = render(controller, status)
            for (spacing in listOf("compact", "roomy")) {
                SettingsManager.setContourLightGuideSpacing(activity, spacing)
                controller.refreshContourShell()
                layout(chrome)
                val name = "$label/$width/$spacing"
                val snap = chrome.contourShell.snapshot!!
                val density = chrome.resources.displayMetrics.density
                assertEquals("$name: every segment has a guide", ContourShell.TITAN_2_ELITE.size, snap.segments.size)
                for ((segment, line) in snap.segments)
                    assertTrue("$name: ${segment.state} is ${line.length} px", line.length >= 8f * density)
                fun extent(left: Boolean) = snap.segments.filter { it.first.left == left }.flatMap { it.second.points }.let { points ->
                    fun x(p: Pt) = if (left) p.x else chrome.width - p.x
                    listOf(points.minOf { it.y }, points.maxOf { it.y }, points.minOf(::x), points.maxOf(::x))
                }
                extent(true).zip(extent(false)).forEach { (l, r) -> assertEquals("$name: both corners mirror", l, r, 2f) }
                assertOnTheArc(chrome, snap, name)
                // Moved icons keep their full touch area: only the drawable shrinks.
                @Suppress("UNCHECKED_CAST")
                val moved = ContourShell::class.java.getDeclaredField("yielded").apply { isAccessible = true }.get(chrome.contourShell) as Map<View, Any>
                for (icon in moved.keys) assertEquals("$name: ${icon.javaClass.simpleName} keeps its scale", listOf(1f, 1f), listOf(icon.scaleX, icon.scaleY))
                assertGuidesOnlyOnPanel(chrome, controller, name)
                if (spacing == "roomy" && label in setOf("sym", "emoji")) saveRender(chrome, "corners-$label-$width")
            }
        }
    }

    @Test
    fun aSideWithoutRoomKeepsTheOtherSidesColours() {
        val controller = controller(ContourShell.SHELL_CONTOUR)
        val chrome = render(controller, snapshot(emptyList(), symPage = 4))
        val shell = chrome.contourShell
        val method = ContourShell::class.java.declaredMethods.single { it.name == "guideLines" }.apply { isAccessible = true }
        @Suppress("UNCHECKED_CAST")
        val lines = method.invoke(shell, chrome.width.toFloat(), chrome.height.toFloat(), 112 to 112,
            T2eCornerCalibration.read(activity), listOf(RectF(0f, 0f, chrome.width / 2f, chrome.height.toFloat()))) as List<Pair<ContourShell.Segment, Polyline?>>
        assertEquals("One entry per segment, in order", shell.segments, lines.map { it.first })
        lines.forEach { (segment, line) -> assertEquals("${segment.state}/${segment.left}: room only on the right", !segment.left, line != null) }

        // Drawn: with the left side blocked, each right guide keeps its own modifier's colour.
        shell.updateLeds(snapshot(emptyList(), altLatch = true, symPage = 2))
        shadowOf(android.os.Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(400))
        for ((segment, line) in lines) if (line != null) assertEquals("${segment.state}: its own colour",
            if (segment.state == ModifierLedState.SYM) smoke.ledLocked else smoke.ledInactive, shell.guideColor(segment))
    }

    @Test
    fun aVisibleOutlineCountsAsContentAndATransparentFillDoesNot() {
        val chrome = render(controller(ContourShell.SHELL_CONTOUR), snapshot(emptyList(), symPage = 4))
        val shows = ContourShell::class.java.getDeclaredMethod("shows", android.graphics.drawable.Drawable::class.java).apply { isAccessible = true }
        fun shows(drawable: android.graphics.drawable.Drawable) = shows.invoke(chrome.contourShell, drawable) as Boolean
        assertTrue("Outline", shows(android.graphics.drawable.GradientDrawable().apply { setColor(Color.TRANSPARENT); setStroke(4, Color.WHITE) }))
        assertFalse("Transparent fill", shows(android.graphics.drawable.GradientDrawable().apply { setColor(Color.TRANSPARENT) }))
        assertTrue("Fill", shows(android.graphics.drawable.GradientDrawable().apply { setColor(Color.GRAY) }))
        assertFalse("Transparent colour", shows(android.graphics.drawable.ColorDrawable(Color.TRANSPARENT)))
        val same = android.graphics.drawable.GradientDrawable().apply { setColor(Color.TRANSPARENT); setBounds(0, 0, 64, 64) }
        assertFalse("Before the stroke", shows(same))
        same.setStroke(4, Color.WHITE)
        assertTrue("A stroke set later on the same drawable", shows(same))
    }

    @Test
    fun movedIconsGetTheirOwnTransformBack() {
        val controller = controller(ContourShell.SHELL_ARC)
        val chrome = render(controller, snapshot(emptyList(), symPage = 1))
        fun shell(value: String) {
            SettingsManager.setKeyboardBarShell(activity, value)
            controller.refreshContourShell()
            layout(chrome)
        }
        shell(ContourShell.SHELL_CONTOUR)
        @Suppress("UNCHECKED_CAST")
        val moved = ContourShell::class.java.getDeclaredField("yielded").apply { isAccessible = true }.get(chrome.contourShell) as Map<View, Any>
        val icon = moved.keys.single()
        shell(ContourShell.SHELL_ARC)
        icon.scaleX = 0.9f; icon.scaleY = 0.8f; icon.translationX = 3f; icon.translationY = -2f; icon.pivotX = 5f; icon.pivotY = 7f
        shell(ContourShell.SHELL_CONTOUR)
        assertEquals("The icon keeps its own scale, so its touch area", listOf(0.9f, 0.8f, 5f, 7f), listOf(icon.scaleX, icon.scaleY, icon.pivotX, icon.pivotY))
        // Where the icon really shows, with its own pivot and scales: clear of every guide.
        val image = icon as android.widget.ImageView
        val drawn = RectF(0f, 0f, image.drawable.intrinsicWidth.toFloat(), image.drawable.intrinsicHeight.toFloat())
            .also(image.imageMatrix::mapRect).apply { offset(image.paddingLeft.toFloat(), image.paddingTop.toFloat()) }
            .also(icon.matrix::mapRect)
        val origin = Rect(0, 0, icon.width, icon.height).also { chrome.offsetDescendantRectToMyCoords(icon, it) }
        drawn.offset(origin.left.toFloat(), origin.top.toFloat())
        val keyGap = ContourShell.Spacing.COMPACT.keyGapDp * chrome.resources.displayMetrics.density
        for ((_, line) in chrome.contourShell.snapshot!!.segments) for (p in line.points) {
            val dx = maxOf(drawn.left - p.x, 0f, p.x - drawn.right)
            val dy = maxOf(drawn.top - p.y, 0f, p.y - drawn.bottom)
            assertTrue("The icon as drawn, $drawn, keeps clear of $p", kotlin.math.hypot(dx, dy) >= keyGap)
        }
        assertGuidesOnlyOnPanel(chrome, controller, "mixed transform")
        shell(ContourShell.SHELL_ARC)
        assertEquals(listOf(0.9f, 0.8f, 3f, -2f, 5f, 7f),
            listOf(icon.scaleX, icon.scaleY, icon.translationX, icon.translationY, icon.pivotX, icon.pivotY))
    }

    @Test
    fun theGlowLightsThePanelUpToTheRoundedKeyCorners() {
        val controller = controller(ContourShell.SHELL_CONTOUR)
        val chrome = render(controller, snapshot(listOf("mor", "morgen", "morgens")))
        val shell = chrome.contourShell
        shell.updateLeds(snapshot(emptyList(), caps = true, ctrlLatch = true, altLatch = true, symPage = 2))
        shadowOf(android.os.Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(400))
        layout(chrome)
        val mask = android.graphics.Region().apply {
            setPath(shell.snapshot!!.occluders!!, android.graphics.Region(0, 0, chrome.width, chrome.height))
        }
        fun draw(leds: Boolean): Bitmap {
            shell.ledsVisible = leds
            return Bitmap.createBitmap(chrome.width, chrome.height, Bitmap.Config.ARGB_8888).also {
                Canvas(it).apply { drawColor(smoke.background); chrome.draw(this) }
            }
        }
        val dark = draw(false)
        val lit = draw(true)
        val bottom = shell.rows.last { it.view.visibility == View.VISIBLE && it.view.height > 0 }.view
        val radius = KeyboardBarRowGeometry.surfaces(bottom).firstNotNullOf {
            (it.background as? rocks.pkb.plektra.inputmethod.statusbar.CurvedCornerButtonDrawable)?.cornerRadius
        }.roundToInt()
        val out = File("build/contour-render").apply { mkdirs() }
        val snap = shell.snapshot!!
        for ((label, outer, innerLeft) in listOf(Triple("left", snap.leftKey, false), Triple("right", snap.rightKey, true))) {
            val rect = Rect().also(outer::roundOut)
            assertTrue("$label key $rect: its surface hides the glow", mask.contains(rect.centerX(), rect.centerY()))
            val x = if (innerLeft) rect.left else rect.right - 1
            val inward = if (innerLeft) 1 else -1
            for ((edge, y, down) in listOf(Triple("top", rect.top, 1), Triple("bottom", rect.bottom - 1, -1))) {
                // The corner of the key's bounds lies outside its rounded surface, on the panel.
                assertFalse("$label key, inner $edge corner: the mask follows the rounding", mask.contains(x + inward, y + down))
                var glow = 0
                for (dx in 0 until radius) for (dy in 0 until radius) {
                    val px = x + inward * dx
                    val py = y + down * dy
                    if (!mask.contains(px, py) && lit.getPixel(px, py) != dark.getPixel(px, py)) glow++
                }
                if (edge == "top") assertTrue("$label key, inner top corner: the glow reaches the panel beside the rounding", glow > 0)
                // Ten times enlarged, for a look at single pixels.
                val half = 24
                val crop = Bitmap.createBitmap(lit, (x - half).coerceIn(0, lit.width - 2 * half), (y - half).coerceIn(0, lit.height - 2 * half), 2 * half, 2 * half)
                val zoom = Bitmap.createScaledBitmap(crop, crop.width * 10, crop.height * 10, false)
                File(out, "glow-corner-$label-$edge.png").outputStream().use { zoom.compress(Bitmap.CompressFormat.PNG, 100, it) }
            }
        }
        shell.ledsVisible = true
    }

    @Test
    fun theGlowMaskFollowsKeysAndObstaclesThatMove() {
        val controller = controller(ContourShell.SHELL_CONTOUR)
        val chrome = render(controller, snapshot(listOf("mor", "morgen", "morgens")))
        val shell = chrome.contourShell
        // An obstacle above the keys, away from the outer keys, so it does not crowd them.
        val marker = View(activity)
        shell.suggestionRow!!.addView(marker, android.widget.FrameLayout.LayoutParams(60, 20,
            android.view.Gravity.BOTTOM or android.view.Gravity.START).apply { leftMargin = 400 })
        KeyboardBarRowGeometry.style(marker, Color.GRAY, Color.GRAY, 4f, null, 0)
        layout(chrome)
        val bottom = shell.rows.last { it.view.visibility == View.VISIBLE && it.view.height > 0 }.view
        val inner = KeyboardBarRowGeometry.surfaces(bottom).sortedBy { it.left }.drop(1).dropLast(1).first()
        var before = shell.snapshot!!
        inner.offsetLeftAndRight(2)
        shell.afterLayout()
        assertNotSame("An inner key that moves rebuilds the model and its glow mask", before, shell.snapshot)
        before = shell.snapshot!!
        marker.offsetLeftAndRight(5)
        shell.afterLayout()
        assertNotSame("An obstacle above that moves rebuilds them too", before, shell.snapshot)
    }

    @Test
    fun aMovedControlTakesTapsUpToItsEdgeAndFreePanelKeepsTheLongPress() {
        org.robolectric.RuntimeEnvironment.setQualifiers("w320dp-h533dp-360dpi")
        val controller = controller(ContourShell.SHELL_CONTOUR)
        var toggles = 0
        controller.onMinimalUiToggleRequested = { toggles++ }
        val chrome = render(controller, snapshot(emptyList(), symPage = 1))
        val shell = chrome.contourShell
        @Suppress("UNCHECKED_CAST")
        val moved = ContourShell::class.java.getDeclaredField("yielded").apply { isAccessible = true }.get(shell) as Map<View, Any>
        val icon = moved.keys.single()
        var clicks = 0
        icon.setOnClickListener { clicks++ }
        // The control as it shows: through every transform up to the chrome.
        val frame = RectF(0f, 0f, icon.width.toFloat(), icon.height.toFloat()).also { rect ->
            var view: View = icon
            while (view !== chrome) {
                view.matrix.mapRect(rect)
                val parent = view.parent as android.view.ViewGroup
                rect.offset((view.left - parent.scrollX).toFloat(), (view.top - parent.scrollY).toFloat())
                view = parent
            }
        }
        fun dispatch(action: Int, x: Float, y: Float, time: Long) =
            MotionEvent.obtain(time, time, action, x, y, 0).let { event -> chrome.dispatchTouchEvent(event).also { event.recycle() } }
        fun tap(x: Float, y: Float) {
            val now = android.os.SystemClock.uptimeMillis()
            dispatch(MotionEvent.ACTION_DOWN, x, y, now)
            dispatch(MotionEvent.ACTION_UP, x, y, now + 20)
            shadowOf(android.os.Looper.getMainLooper()).idle()
            layout(chrome)
        }
        val inset = 1.5f
        // Points of the control on the display: the centre, near every edge and corner, and the
        // review's points at (35.5, 329.85), (7.15, 301.5) and (7.15, 273.15).
        val display = android.graphics.Region().apply {
            setPath(shell.snapshot!!.displayClip, android.graphics.Region(0, 0, chrome.width, chrome.height))
        }
        val points = listOf(frame.centerX() to frame.centerY(), frame.centerX() to frame.top + frame.height() * 0.95f,
            frame.left + inset to frame.top + inset, frame.left + inset to frame.centerY(), frame.left + inset to frame.bottom - inset,
            frame.right - inset to frame.top + inset, frame.right - inset to frame.bottom - inset, frame.centerX() to frame.bottom - inset,
            35.5f to 329.85f, 7.15f to 301.5f, 7.15f to 273.15f)
            .filter { (x, y) -> frame.contains(x, y) && display.contains(x.toInt(), y.toInt()) }
        assertTrue("The review's points are among them", points.containsAll(listOf(35.5f to 329.85f, 7.15f to 301.5f, 7.15f to 273.15f)))
        val guides = shell.snapshot!!.segments
        assertTrue("Some points lie in the light guides' touch reach",
            points.any { (x, y) -> guides.any { it.second.distanceTo(x, y) <= 17f } })
        points.forEachIndexed { index, (x, y) ->
            tap(x, y)
            assertEquals("Tap ${index + 1} at ($x, $y) inside $frame reaches the control", index + 1, clicks)
        }

        // On free panel, a light guide still takes the long press to Slim.
        val free = guides.flatMap { it.second.points }.first { point ->
            !frame.contains(point.x, point.y) && KeyboardBarRowGeometry.surfaces(chrome).none { view ->
                RectF(Rect(0, 0, view.width, view.height).also { chrome.offsetDescendantRectToMyCoords(view, it) }).contains(point.x, point.y)
            }
        }
        val now = android.os.SystemClock.uptimeMillis()
        assertTrue("The guide takes the touch on free panel", dispatch(MotionEvent.ACTION_DOWN, free.x, free.y, now))
        shadowOf(android.os.Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(android.view.ViewConfiguration.getLongPressTimeout() + 50L))
        dispatch(MotionEvent.ACTION_UP, free.x, free.y, now + 800)
        assertEquals("The long press toggles Slim", 1, toggles)
        assertEquals("The control was not clicked by it", points.size, clicks)
        assertTrue("The long press stays available to accessibility services",
            chrome.createAccessibilityNodeInfo().actionList.any { it.id == AccessibilityNodeInfo.ACTION_LONG_CLICK })
    }

    @Test
    fun anUnchangedPageDrawsNoBackgroundAgainButALaterStrokeCounts() {
        val controller = controller(ContourShell.SHELL_CONTOUR)
        val chrome = render(controller, snapshot(emptyList(), symPage = 4))
        // The emoji data loads off the main thread; wait for the tabs.
        val picker = StatusBarController::class.java.getDeclaredField("emojiPickerView").apply { isAccessible = true }
            .get(controller) as rocks.pkb.plektra.inputmethod.ui.EmojiPickerView
        val tabRow = picker.javaClass.getDeclaredField("tabRow").apply { isAccessible = true }.get(picker) as android.view.ViewGroup
        val deadline = System.nanoTime() + 10_000_000_000L
        while (tabRow.childCount == 0 && System.nanoTime() < deadline) {
            shadowOf(android.os.Looper.getMainLooper()).idle()
            Thread.sleep(20)
        }
        layout(chrome)
        val shell = chrome.contourShell
        fun transparentTabs(view: View): List<View> = buildList {
            if (view.visibility != View.VISIBLE) return@buildList
            (view.background as? android.graphics.drawable.GradientDrawable)?.takeIf { background ->
                background.color?.defaultColor?.let { Color.alpha(it) == 0 } == true && background.colors == null
            }?.let { add(view) }
            if (view is android.view.ViewGroup) for (i in 0 until view.childCount) addAll(transparentTabs(view.getChildAt(i)))
        }
        val tabs = transparentTabs(chrome)
        assertTrue("The loaded emoji page has transparent tab backgrounds, ${tabs.size}", tabs.size >= 5)
        shell.afterLayout()
        val rasters = shell.rasterized
        val pixels = shell.rasterizedPixels
        val snap = shell.snapshot
        repeat(16) { shell.afterLayout() }
        println("RASTER tabs=${tabs.size} perUnchangedLayout=${(shell.rasterized - rasters) / 16.0} pixels=${(shell.rasterizedPixels - pixels) / 16.0}")
        assertEquals("An unchanged page draws no background again", rasters, shell.rasterized)
        assertSame("and keeps its model", snap, shell.snapshot)

        // A stroke set later on the same drawable shows at the next layout.
        val tab = tabs.minByOrNull { it.left }!!
        (tab.background as android.graphics.drawable.GradientDrawable).setStroke(4, Color.WHITE)
        shell.afterLayout()
        assertEquals("Only the changed background is drawn again", rasters + 1, shell.rasterized)
        val shows = ContourShell::class.java.getDeclaredMethod("showsFor", android.graphics.drawable.Drawable::class.java, View::class.java)
            .apply { isAccessible = true }
        assertTrue("and counts as content", shows.invoke(shell, tab.background, tab) as Boolean)

        // Tabs the page rebuilds give their callbacks back at the next layout, while still held.
        val pickerClass = picker.javaClass
        val categories = pickerClass.getDeclaredField("regularCategories").apply { isAccessible = true }.get(picker)
        val rebuild = pickerClass.getDeclaredMethod("updateTabs", List::class.java).apply { isAccessible = true }
        val hooked = transparentTabs(chrome).filter { it.background.callback !== it }
        assertTrue("Tabs are hooked before the rebuild, ${hooked.size}", hooked.isNotEmpty())
        repeat(4) { rebuild.invoke(picker, categories); layout(chrome) }
        for (view in hooked) {
            assertNull("A rebuilt tab is off the page", view.parent)
            assertSame("and its background has its view's callback again", view, view.background.callback)
        }
        assertTrue("The new tabs are hooked", transparentTabs(chrome).any { it.background.callback !== it })

        // Leaving the page gives the drawables their view's callback back.
        SettingsManager.setKeyboardBarShell(activity, ContourShell.SHELL_ARC)
        controller.refreshContourShell()
        layout(chrome)
        for (view in transparentTabs(chrome)) assertSame("${view.javaClass.simpleName} gets its callback back", view, view.background.callback)
    }

    @Test(timeout = 120000)
    fun theActiveSlimToggleInTheOpenMenuKeepsItsFullSurfaceAndIcon() {
        val controller = controller(ContourShell.SHELL_CONTOUR)
        SettingsManager.setStatusBarPresentationMode(activity, SettingsManager.StatusBarPresentationMode.SLIM)
        SettingsManager.setSlimModeActive(activity, true)
        controller.setSlimModeActive(true)
        val chrome = render(controller, snapshot(listOf("mor", "morgen", "morgens")))
        fun all(v: View): List<View> = listOf(v) + ((v as? android.view.ViewGroup)?.let { g -> (0 until g.childCount).flatMap { all(g.getChildAt(it)) } } ?: emptyList())
        fun shown(description: String) = all(chrome).firstOrNull { it.isShown && it.contentDescription == description }
        fun settle() = repeat(3) { shadowOf(android.os.Looper.getMainLooper()).runOneTask(); layout(chrome) }
        fun tap(view: View) {
            val r = bounds(chrome, view)
            val now = android.os.SystemClock.uptimeMillis()
            for ((action, time) in listOf(MotionEvent.ACTION_DOWN to now, MotionEvent.ACTION_UP to now + 20))
                MotionEvent.obtain(now, time, action, r.exactCenterX(), r.exactCenterY(), 0).let { chrome.dispatchTouchEvent(it); it.recycle() }
            settle()
        }
        // Slim turns on while the bar exists, as on the device, so the menu learns the state.
        controller.setSlimModeActive(false)
        controller.setSlimModeActive(true)
        settle()
        val toggle = "Toggle compact keyboard UI"
        repeat(2) { round ->
            // Open the menu with the button row's own control, as on the device.
            tap(shown("Quick actions")!!)
            // The menu rebuilds its buttons in a posted task, also when it opens again.
            repeat(4) { settle() }
            val slim = shown(toggle)
            assertNotNull("Round $round: the menu shows the Slim toggle", slim)
            slim!!
            // Its neighbour in the menu row (the slim row has a language button of its own).
            val row = slim.parent as android.view.ViewGroup
            val neighbour = row.getChildAt(row.indexOfChild(slim) - 1)
            assertEquals("Round $round: the toggle is not turned as a whole", 0f, slim.rotation)
            assertEquals("Round $round: as high as its neighbour", bounds(chrome, neighbour).height(), bounds(chrome, slim).height())

            // Drawn: the accent surface fills the toggle as the neighbour's surface fills its slot.
            val bitmap = Bitmap.createBitmap(chrome.width, chrome.height, Bitmap.Config.ARGB_8888)
            Canvas(bitmap).apply { drawColor(smoke.background); chrome.draw(this) }
            fun filled(view: View, matches: (Int) -> Boolean): Float {
                val r = bounds(chrome, view)
                var hits = 0
                for (y in r.top until r.bottom) for (x in r.left until r.right) if (matches(bitmap.getPixel(x, y))) hits++
                return hits.toFloat() / (r.width() * r.height())
            }
            fun near(a: Int, b: Int) = kotlin.math.abs(Color.red(a) - Color.red(b)) + kotlin.math.abs(Color.green(a) - Color.green(b)) +
                kotlin.math.abs(Color.blue(a) - Color.blue(b)) < 60
            val slimFill = filled(slim) { !near(it, smoke.background) }
            val neighbourFill = filled(neighbour) { !near(it, smoke.background) }
            val orange = filled(slim) { Color.red(it) - Color.blue(it) > 80 && Color.red(it) > 150 }
            assertTrue("Round $round: the active toggle shows the accent over most of its slot ($orange)", orange >= 0.6f)
            saveRender(chrome, "slim-menu-round-$round")
            assertTrue("Round $round: the active toggle's surface covers $slimFill of its slot, the neighbour's $neighbourFill",
                slimFill >= neighbourFill * 0.85f)
            // The icon keeps its size and is turned over by itself.
            val icon = (slim as android.widget.ImageView).drawable
            assertTrue("Round $round: the icon is turned, not the view", icon is android.graphics.drawable.RotateDrawable)
            val drawn = RectF(0f, 0f, icon.intrinsicWidth.toFloat(), icon.intrinsicHeight.toFloat()).also(slim.imageMatrix::mapRect)
            val neighbourIcon = shown("Choose another Android keyboard") as android.widget.ImageView
            val reference = RectF(0f, 0f, neighbourIcon.drawable.intrinsicWidth.toFloat(), neighbourIcon.drawable.intrinsicHeight.toFloat())
                .also(neighbourIcon.imageMatrix::mapRect)
            assertTrue("Round $round: icon ${drawn.height()} px as the neighbour's ${reference.height()} px",
                drawn.height() >= reference.height() * 0.85f)

            // Close with the menu's own close control; the row comes back.
            tap(shown("Close quick actions")!!)
            repeat(4) { settle() }
            assertNull("Round $round: the menu closed", shown(toggle))
            assertNotNull("Round $round: the row is back", shown("Quick actions"))
        }
    }

    @Test
    fun withoutRoundedCornersTheSettingHasNoEffect() {
        val controller = controller(ContourShell.SHELL_CONTOUR)
        SettingsManager.setTitan2EliteRoundedCornerInsetsEnabled(activity, false)
        val chrome = render(controller, snapshot(listOf("a", "b", "c")))
        assertFalse(chrome.contourShell.engaged)
    }

    @Test
    fun bothControllerInstancesFollowTheSetting() {
        val input = controller(ContourShell.SHELL_CONTOUR)
        val candidates = StatusBarController(activity, StatusBarController.Mode.CANDIDATES_ONLY,
            clipboardHistoryManager = rocks.pkb.plektra.clipboard.ClipboardHistoryManager(activity))
        val status = snapshot(listOf("a", "b", "c"))
        val inputChrome = render(input, status)
        val candidatesChrome = render(candidates, status, attach = false)
        assertTrue(inputChrome.contourShell.engaged)
        SettingsManager.setKeyboardBarShell(activity, ContourShell.SHELL_ARC)
        input.refreshContourShell(); candidates.refreshContourShell()
        assertFalse(inputChrome.contourShell.engaged)
        assertFalse(candidatesChrome.contourShell.engaged)
    }

    @Test
    fun actionsFirstPutsTheContourOnTheSuggestionsRow() {
        val controller = controller(ContourShell.SHELL_CONTOUR)
        rocks.pkb.plektra.KeyboardBarConfiguration.setArrangement(activity, rocks.pkb.plektra.KeyboardBarArrangement.ACTIONS_FIRST)
        val chrome = render(controller, snapshot(listOf("mor", "morgen", "morgens")))
        assertTrue(chrome.contourShell.engaged)
        assertBottomRowContour(chrome, chrome.contourShell.rows.first().view)
        saveRender(chrome, "actions-first")
    }

    @Test
    fun theSlimSharedRowGetsTheContourWithoutDuplicatedContent() {
        // Which rows Slim shows is the shared Slim content decision; the contour bar only shapes the last one.
        val controller = controller(ContourShell.SHELL_ARC)
        SettingsManager.setStatusBarPresentationMode(activity, SettingsManager.StatusBarPresentationMode.SLIM)
        SettingsManager.setSlimModeActive(activity, true)
        val status = snapshot(listOf("mor", "morgen", "morgens"))
        val chrome = render(controller, status)
        fun visibleRows() = chrome.contourShell.rows.take(2).filter { it.view.visibility == View.VISIBLE && it.view.height > 0 }.map { it.view }
        val legacyRows = visibleRows()
        SettingsManager.setKeyboardBarShell(activity, ContourShell.SHELL_CONTOUR)
        render(controller, status)
        assertEquals("The contour bar adds or removes no rows", legacyRows, visibleRows())
        assertTrue(chrome.contourShell.engaged)
        assertBottomRowContour(chrome, visibleRows().maxBy { chrome.indexOfChild(it) })
        saveRender(chrome, "slim")
    }

    @Test
    fun theCalibrationPreviewReshapesTheContour() {
        val controller = controller(ContourShell.SHELL_CONTOUR)
        val chrome = render(controller, snapshot(listOf("a", "b", "c")))
        val before = chrome.contourShell.snapshot!!
        val owner = Any()
        try {
            T2eCornerCalibration.setPreview(owner, T2eCornerCalibration.read(activity).copy(size = 1.35f))
            layout(chrome)
            val after = chrome.contourShell.snapshot!!
            assertTrue("A new contour model follows the preview", before !== after)
            val beforeBounds = RectF().also { before.leftRegion!!.computeBounds(it, true) }
            val afterBounds = RectF().also { after.leftRegion!!.computeBounds(it, true) }
            assertTrue("A larger corner moves the outer key's contour", beforeBounds != afterBounds)
        } finally {
            T2eCornerCalibration.setPreview(owner, null)
        }
    }

    @Test
    fun theBarUsesTheTitanSegmentMap() {
        val controller = controller(ContourShell.SHELL_CONTOUR)
        val chrome = render(controller, snapshot(listOf("a", "b", "c")))
        assertTrue(chrome.contourShell.engaged)
        assertEquals(ContourShell.TITAN_2_ELITE, chrome.contourShell.segments)
        assertEquals(ContourShell.TITAN_2_ELITE.size, chrome.contourShell.snapshot!!.segments.size)
    }

    @Test
    fun theSoftwareKeyboardGetsConcentricOuterKeysWithoutLightGuides() {
        val legacy = controller(ContourShell.SHELL_ARC)
        SettingsManager.setSoftwareKeyboardMode(activity, SettingsManager.SoftwareKeyboardMode.FORCE_VIRTUAL)
        val status = snapshot(listOf("mor", "morgen", "morgens"))
        val chrome = render(legacy, status)
        val legacyHeight = chrome.height
        SettingsManager.setKeyboardBarShell(activity, ContourShell.SHELL_CONTOUR)
        legacy.refreshContourShell()
        layout(chrome)
        val shell = chrome.contourShell
        assertTrue(shell.engaged)
        assertEquals("Only the keys take the contour", ContourShell.Mode.KEYS_ONLY, shell.mode)
        val snap = shell.snapshot
        assertNotNull("The software keyboard's bottom row meets the corners", snap)
        assertTrue("No light guides", snap!!.segments.isEmpty())
        assertEquals("No added inset: the keyboard keeps its height", legacyHeight, chrome.height)
        val density = chrome.resources.displayMetrics.density
        for ((bounds, left) in listOf(snap.leftKey to true, snap.rightKey to false)) {
            val path = chrome.geometry.surfacePath(chrome.width.toFloat(), chrome.height.toFloat(), bounds, 6f * density, left, !left)
            val drawn = RectF().also { path.computeBounds(it, true) }
            assertEquals("Outer key bottom stays", bounds.bottom, drawn.bottom, 1.5f)
            assertTrue("The outer key follows the corner", if (left) drawn.left >= bounds.left else drawn.right <= bounds.right)
        }
        saveRender(chrome, "software")
    }

    @Test
    fun compactSpacingIsTheDefaultAndRoomySwitchesLive() {
        val controller = controller(ContourShell.SHELL_CONTOUR)
        val chrome = render(controller, snapshot(listOf("a", "b", "c")))
        assertEquals(ContourShell.Spacing.COMPACT, chrome.contourShell.spacing)
        val compactHeight = chrome.height
        val compactGap = chrome.height - chrome.contourShell.snapshot!!.keyBottom
        SettingsManager.setContourLightGuideSpacing(activity, "roomy")
        controller.refreshContourShell()
        repeat(2) { layout(chrome) }
        assertEquals(ContourShell.Spacing.ROOMY, chrome.contourShell.spacing)
        val density = chrome.resources.displayMetrics.density
        assertEquals("Roomy adds the difference of both distances below the keys", compactGap + 3f * density,
            chrome.height - chrome.contourShell.snapshot!!.keyBottom, 1f)
        assertTrue(chrome.height > compactHeight)
    }

    @Test
    fun aKeyRowWithoutSuggestionsAboveKeepsAllSegmentsInTheCorners() {
        val controller = controller(ContourShell.SHELL_CONTOUR)
        SettingsManager.setSuggestionsEnabled(activity, false)
        val chrome = render(controller, snapshot(emptyList()))
        val snap = chrome.contourShell.snapshot!!
        val firstVisible = (0 until chrome.childCount).map(chrome::getChildAt).first { it.visibility == View.VISIBLE && it.height > 0 }
        assertSame("The key row is the first row", chrome.contourShell.rows.last().view, firstVisible)
        for ((_, line) in snap.segments) assertTrue("No segment above the outer keys", line.points.all { it.y >= snap.leftKey.top })
        val keyTop = firstVisible.top + KeyboardBarRowGeometry.surfaces(chrome.contourShell.rows.last().view).minOf { it.top }
        assertTrue("No extra height above the row", keyTop <= 12f * chrome.resources.displayMetrics.density)
        saveRender(chrome, "first-row")
    }

    @Test
    fun slimButtonsInTheSuggestionsRowKeepTheirSurface() {
        val controller = controller(ContourShell.SHELL_CONTOUR)
        SettingsManager.setStatusBarPresentationMode(activity, SettingsManager.StatusBarPresentationMode.SLIM)
        SettingsManager.setSlimModeActive(activity, true)
        SettingsManager.setSlimStatusBarSlotsLeft(activity, listOf("language"))
        SettingsManager.setSlimStatusBarSlotsRight(activity, listOf("hamburger"))
        controller.setSlimModeActive(true)
        val chrome = render(controller, snapshot(listOf("mor", "morgen", "morgens")))
        val snap = chrome.contourShell.snapshot ?: return
        val tilesView = chrome.contourShell.suggestionTiles!!
        val suggestionsRow = chrome.contourShell.suggestionRow!!
        val buttons = KeyboardBarRowGeometry.surfaces(suggestionsRow) - KeyboardBarRowGeometry.surfaces(tilesView).toSet()
        for (button in buttons) {
            val bounds = RectF(Rect(0, 0, button.width, button.height).also { chrome.offsetDescendantRectToMyCoords(button, it) })
            assertFalse("A Slim button is no borderless suggestion tile", snap.suggestionTiles.any { it == bounds })
            if (bounds.right > snap.leftKey.left && bounds.left < snap.leftKey.right || bounds.left < snap.rightKey.right && bounds.right > snap.rightKey.left)
                for ((_, line) in snap.segments) assertTrue("No segment between a Slim button and the outer key",
                    line.points.none { it.y < snap.leftKey.top && it.y > bounds.bottom - 1f && it.x in bounds.left..bounds.right })
        }
    }

    /**
     * Every guide lies on its display corner: nowhere above the corner's top, close to the corner
     * inset by the guide spacing, and each side spans most of the corner's width, not a column.
     */
    private fun assertOnTheArc(chrome: ImeChromeLayout, snap: ContourShell.Snapshot, label: String) {
        val calibration = T2eCornerCalibration.read(chrome.context)
        val h = chrome.height.toFloat()
        val inset = SettingsManager.getContourLightGuideSpacing(chrome.context).let {
            ContourShell.Spacing.fromStorage(it).railInsetDp * chrome.resources.displayMetrics.density }
        val corner = (0..256).map { T2eCornerGeometry.point(112f, h, Math.PI / 2 * it / 256, calibration) }
            .map { Pt(it.x + calibration.shiftXPx, it.y + calibration.shiftYPx) }
        val top = corner.first().y
        val width = corner.last().x - corner.first().x
        for (left in listOf(true, false)) {
            val points = snap.segments.filter { it.first.left == left }.flatMap { it.second.points }
                .map { if (left) it else Pt(chrome.width - it.x, it.y) }
            for (p in points) {
                assertTrue("$label: $p lies below the corner's top $top", p.y >= top - 0.5f)
                val distance = corner.minOf { kotlin.math.hypot(it.x - p.x, it.y - p.y) }
                assertEquals("$label: $p follows the corner at the guide spacing", inset, distance, 1.5f)
            }
            assertTrue("$label: the guides span the corner, not a column", points.maxOf { it.x } - points.minOf { it.x } >= width * 0.6f)
        }
    }

    /** Renders with and without light guides and checks that the guides never cover content. */
    private fun assertGuidesOnlyOnPanel(chrome: ImeChromeLayout, controller: StatusBarController, label: String) {
        fun render(leds: Boolean): Bitmap {
            chrome.contourShell.ledsVisible = leds
            return Bitmap.createBitmap(chrome.width, chrome.height, Bitmap.Config.ARGB_8888).also {
                Canvas(it).apply { drawColor(smoke.background); chrome.draw(this) }
            }
        }
        // Light every segment so the full glow counts too.
        chrome.contourShell.updateLeds(snapshot(emptyList(), caps = true, ctrlLatch = true, altLatch = true, symPage = 2))
        val size = chrome.width to chrome.height
        shadowOf(android.os.Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(400))
        // Idling lets the test activity lay the chrome out at its window size; measure it as the IME does again.
        layout(chrome)
        assertEquals("$label: the chrome keeps its size", size, chrome.width to chrome.height)
        val without = render(false)
        val with = render(true)
        chrome.contourShell.ledsVisible = true
        fun differs(a: Int, b: Int, limit: Int) = kotlin.math.abs(Color.red(a) - Color.red(b)) > limit ||
            kotlin.math.abs(Color.green(a) - Color.green(b)) > limit || kotlin.math.abs(Color.blue(a) - Color.blue(b)) > limit
        var overlap = 0
        var first: Pair<Int, Int>? = null
        var guide = 0
        for (y in 0 until chrome.height) for (x in 0 until chrome.width) {
            val base = without.getPixel(x, y)
            val lit = with.getPixel(x, y)
            if (differs(lit, base, 40)) guide++
            // Content is anything that differs from the panel; the guides, glow included, must
            // leave it as it is.
            if (differs(base, smoke.background, 12) && differs(lit, base, 12)) { overlap++; if (first == null) first = x to y }
        }
        assertTrue("$label: guides are drawn", guide > 0)
        assertEquals("$label: guides or glow change content pixels, first at $first", 0, overlap)
    }

    private fun assertBottomRowContour(chrome: ImeChromeLayout, row: android.view.ViewGroup) {
        val snap = chrome.contourShell.snapshot
        assertNotNull("The contour model is built for the last row", snap)
        val keys = KeyboardBarRowGeometry.surfaces(row)
            .map { view -> RectF(Rect(0, 0, view.width, view.height).also { chrome.offsetDescendantRectToMyCoords(view, it) }) }
            .sortedBy { it.left }
        assertTrue(keys.size >= 2)
        assertEquals(keys.first().left, snap!!.leftKey.left, 0.5f)
        assertEquals(keys.last().right, snap.rightKey.right, 0.5f)
        val calibration = T2eCornerCalibration.read(chrome.context)
        val density = chrome.resources.displayMetrics.density
        val expected = calibration.offsetPx - calibration.shiftYPx + (chrome.contourShell.spacing.railInsetDp + chrome.contourShell.spacing.keyGapDp) * density
        assertEquals("Row clearance", maxOf(expected, chrome.paddingBottom.toFloat()), chrome.height - snap.keyBottom, 1f)
    }

    private fun bounds(root: View, v: View) = Rect(0, 0, v.width, v.height).also { (root as android.view.ViewGroup).offsetDescendantRectToMyCoords(v, it) }

    private fun saveRender(chrome: ImeChromeLayout, label: String) {
        val bitmap = Bitmap.createBitmap(chrome.width, chrome.height, Bitmap.Config.ARGB_8888)
        Canvas(bitmap).apply { drawColor(Color.WHITE); chrome.draw(this) }
        File(File("build/contour-render").apply { mkdirs() }, "$label.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }

    private fun assertGeometry(chrome: ImeChromeLayout) {
        val snap = chrome.contourShell.snapshot
        assertNotNull("The contour model is built after layout", snap)
        snap!!
        val density = chrome.resources.displayMetrics.density
        val width = chrome.width.toFloat()
        val height = chrome.height.toFloat()
        val row = chrome.contourShell.rows.last().view
        val keys = KeyboardBarRowGeometry.surfaces(row)
            .map { view -> RectF(Rect(0, 0, view.width, view.height).also { chrome.offsetDescendantRectToMyCoords(view, it) }) }
        assertTrue("The bottom row has keys", keys.size >= 4)
        for (key in keys) {
            assertEquals("Common key top", keys.first().top, key.top, 0.5f)
            assertEquals("Common key bottom", keys.first().bottom, key.bottom, 0.5f)
        }
        val calibration = T2eCornerCalibration.read(chrome.context)
        val expected = calibration.offsetPx - calibration.shiftYPx +
            (chrome.contourShell.spacing.railInsetDp + chrome.contourShell.spacing.keyGapDp) * density
        assertEquals("Row clearance", maxOf(expected, chrome.paddingBottom.toFloat()), height - snap.keyBottom, 1f)
        for ((bounds, left) in listOf(snap.leftKey to true, snap.rightKey to false)) {
            val path = chrome.geometry.surfacePath(width, height, bounds, 8f * density, left, !left)
            val drawn = RectF().also { path.computeBounds(it, true) }
            assertEquals("Outer key bottom", snap.keyBottom, drawn.bottom, 1f)
            assertEquals("Outer key top", bounds.top, drawn.top, 1f)
            assertTrue("The corner opens for the light guide",
                if (left) drawn.left > bounds.left + 2f * density else drawn.right < bounds.right - 2f * density)
        }
        assertEquals(ContourShell.TITAN_2_ELITE.size, snap.segments.size)
        for ((segment, line) in snap.segments) {
            val points = line.points
            assertTrue("${segment.state} has length", line.length > 6f * density)
            if (segment.left) assertTrue(points.all { it.x <= snap.leftKey.right + 1f })
            else assertTrue(points.all { it.x >= snap.rightKey.left - 1f })
            if (segment.arcSpan == null) {
                val outer = if (segment.left) snap.leftKey else snap.rightKey
                assertTrue("Top segment above its key", points.minOf { it.y } < outer.top)
            }
        }
        fun mirrored(a: Pt, b: Pt) = assertEquals(0f, kotlin.math.hypot(a.x - (width - b.x), a.y - b.y), 1.5f)
        val left = snap.segments.filter { it.first.left }.map { it.second.points }
        val right = snap.segments.filter { !it.first.left }.map { it.second.points }
        // Above the keys one guide on each side; in the corners Shift on the left, Shift and Ctrl on the right.
        mirrored(left[0].first(), right[0].first()); mirrored(left[0].last(), right[0].last())
        mirrored(left[1].first(), right[1].first()); mirrored(left[1].last(), right[2].last())
        assertTrue("Suggestion tiles above the keys lose their surface", snap.suggestionTiles.size >= 2)
    }

    private fun snapshot(
        suggestions: List<String>,
        caps: Boolean = false,
        shiftOneShot: Boolean = false,
        ctrlOneShot: Boolean = false,
        ctrlLatch: Boolean = false,
        altLatch: Boolean = false,
        symPressed: Boolean = false,
        symPage: Int = 0,
        clipboardOverlay: Boolean = false
    ) = StatusBarController.StatusSnapshot(caps, false, shiftOneShot, false, ctrlLatch, ctrlOneShot, false,
        altLatch, false, false, symPage, symPhysicallyPressed = symPressed, clipboardOverlay = clipboardOverlay,
        suggestions = suggestions)

    private fun layout(view: View) {
        view.measure(View.MeasureSpec.makeMeasureSpec(view.resources.displayMetrics.widthPixels, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED))
        view.layout(0, 0, view.measuredWidth, view.measuredHeight)
        view.viewTreeObserver.dispatchOnPreDraw()
    }
}
