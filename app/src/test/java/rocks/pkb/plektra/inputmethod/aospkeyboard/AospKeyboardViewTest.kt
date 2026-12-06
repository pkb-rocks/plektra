package rocks.pkb.plektra.inputmethod.aospkeyboard

import android.content.Context
import android.graphics.RectF
import android.os.Looper
import android.os.VibratorManager
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.MotionEvent.PointerCoords
import android.view.MotionEvent.PointerProperties
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import rocks.pkb.plektra.SettingsManager
import rocks.pkb.plektra.inputmethod.SoftwareKeyboardPageChoices
import rocks.pkb.plektra.inputmethod.SoftwareKeypad
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class AospKeyboardViewTest {

    private class RecordingListener : AospKeyboardView.Listener {
        val texts = mutableListOf<String>()
        var consumeStrokes = false
        val strokes = mutableListOf<Pair<Int, String>>()
        override fun onKeyStroke(keyCode: Int, text: String): Boolean {
            if (consumeStrokes) strokes += keyCode to text
            return consumeStrokes
        }
        var shiftCount = 0
        var symbolCount = 0
        var languageSwitchCount = 0
        var cursorDelta = 0
        var backspaceCount = 0
        var enterCount = 0
        var ctrlCount = 0
        val soundKeyCodes = mutableListOf<Int>()
        val symbolLongPressKeyCodes = mutableListOf<Int>()
        val symbolTexts = mutableListOf<String>()
        val modifierDownKeyCodes = mutableListOf<Int>()
        val modifierUpKeyCodes = mutableListOf<Int>()
        val pageChoices = mutableListOf<String>()

        override fun onPageChoice(id: String) { pageChoices += id }

        override fun onText(text: String) { texts += text }
        override fun onBackspace() { backspaceCount++ }
        override fun onEnter() { enterCount++ }
        override fun onShift() { shiftCount++ }
        override fun onSymbols() { symbolCount++ }
        override fun onCtrl() { ctrlCount++ }
        override fun onLanguageSwitch() { languageSwitchCount++ }
        override fun onCursorMove(delta: Int) { cursorDelta += delta }
        override fun onKeyPressSound(keyCode: Int) { soundKeyCodes += keyCode }
        override fun onSymbolLongPress(keyCode: Int): Boolean {
            symbolLongPressKeyCodes += keyCode
            return true
        }
        override fun onSymbolText(text: String): Boolean {
            symbolTexts += text
            return true
        }
        override fun onModifierKeyDown(keyCode: Int): Boolean {
            modifierDownKeyCodes += keyCode
            return true
        }
        override fun onModifierKeyUp(keyCode: Int): Boolean {
            modifierUpKeyCodes += keyCode
            return true
        }
    }

    @Test
    fun ctrlDisplayModesPreserveOriginalKeyDispatchAndAccessibleReference() {
        val listener = RecordingListener().apply { consumeStrokes = true }
        val view = measuredKeyboard().apply {
            this.listener = listener
            ctrlPreviewActive = true
            ctrlPreviewLabels = mapOf(KeyEvent.KEYCODE_P to "Slim mode")
        }
        SettingsManager.SoftwareCtrlShortcutDisplay.entries.forEach { mode ->
            view.ctrlShortcutDisplay = mode
            assertEquals("p · Slim mode", accessibilitySnapshot(view, "plektra_key_p").label)
            assertTrue(view.performAccessibilityClickForResourceName("plektra_key_p"))
            assertEquals(KeyEvent.KEYCODE_P to "p", listener.strokes.last())
        }
        assertTrue(listener.texts.isEmpty())
    }

    @Test
    fun nonLatinProfilesRenderAndCommitTheirOwnMappingsInEverySoftwareStyle() {
        val context = RuntimeEnvironment.getApplication()
        val layouts = listOf("russian_standard", "russian_jcuken", "russian_translit", "ukrainian",
            "serbian_cyrillic", "bulgarian_phonetic", "bulgarian_phonetic_traditional", "Cyrillic_Translite", "uyghur", "arabic")
        layouts.forEach { layout ->
            val mappings = requireNotNull(rocks.pkb.plektra.data.layout.JsonLayoutLoader.loadLayout(context.assets, layout, context))
            AospKeyboardView.SoftwareLayoutStyle.entries.forEach { style ->
                val listener = RecordingListener()
                val view = measuredKeyboard().apply { layoutName = layout; layoutStyle = style; this.listener = listener }
                for (shift in listOf(false, true)) {
                    view.shifted = shift
                    for (letter in 'a'..'z') {
                        val mapping = mappings[KeyEvent.KEYCODE_A + (letter - 'a')] ?: continue
                        val expected = if (shift) mapping.uppercase else mapping.lowercase
                        val key = requireNotNull(view.visibleAccessibilitySnapshots().find { it.resourceName == "plektra_key_$letter" })
                        assertEquals("$layout/$style/$letter shift=$shift", expected, key.label)
                        assertTrue(view.performAccessibilityClickForResourceName(key.resourceName))
                        assertEquals(expected, listener.texts.last())
                    }
                }
                view.layoutName = "qwerty"
                assertEquals("Q", view.visibleAccessibilitySnapshots().first { it.resourceName == "plektra_key_q" }.label)
            }
        }
    }

    @Test
    fun customCyrillicProfileKeepsItsCaseSensitiveNameAndMultitapAlternates() {
        val context = RuntimeEnvironment.getApplication()
        val name = "Русский Custom Profile"
        val mapping = rocks.pkb.plektra.data.layout.LayoutMapping("й", "Й", true,
            listOf(rocks.pkb.plektra.data.layout.TapMapping("й", "Й"), rocks.pkb.plektra.data.layout.TapMapping("ё", "Ё")))
        assertTrue(rocks.pkb.plektra.data.layout.LayoutFileStore.saveLayout(context, name, mapOf(KeyEvent.KEYCODE_Q to mapping)))
        val view = measuredKeyboard().apply { layoutName = name }
        assertEquals("й", view.visibleAccessibilitySnapshots().first { it.resourceName == "plektra_key_q" }.label)
        assertEquals("ё", displayHint(view, keyForLabel(view, "q")))
        view.shifted = true
        assertEquals("Й", view.visibleAccessibilitySnapshots().first { it.resourceName == "plektra_key_q" }.label)
        assertEquals("Ё", displayHint(view, keyForLabel(view, "q")))
        view.symPageActive = true
        view.symPageLabels = mapOf(KeyEvent.KEYCODE_Q to "@")
        assertEquals("@", symPageLabel(view, keyForLabel(view, "q")))
        assertTrue(rocks.pkb.plektra.data.layout.LayoutFileStore.saveLayout(context, name,
            mapOf(KeyEvent.KEYCODE_Q to rocks.pkb.plektra.data.layout.LayoutMapping("жж", "ЖЖ"))))
        view.layoutName = name
        view.symPageActive = false
        assertEquals("ЖЖ", view.visibleAccessibilitySnapshots().first { it.resourceName == "plektra_key_q" }.label)
    }

    @Test
    fun keyTouchUsesConfiguredCustomTapDuration() {
        val context = RuntimeEnvironment.getApplication() as android.app.Application
        SettingsManager.setTapHapticUseSystem(context, false)
        SettingsManager.setTapHapticDurationMs(context, 40L)
        org.robolectric.shadows.ShadowVibrator.reset()
        val vibrator = (context.getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as VibratorManager)
            .defaultVibrator
        val shadowVibrator = Shadows.shadowOf(vibrator).apply { setHasVibrator(true) }
        val view = measuredKeyboard()
        val (x, y) = centerOfLabel(view, "a")

        view.dispatchTouchEvent(motion(MotionEvent.ACTION_DOWN, x, y, 0L))

        assertEquals(40L, shadowVibrator.milliseconds)
        view.dispatchTouchEvent(motion(MotionEvent.ACTION_CANCEL, x, y, 10L))
    }

    @Test
    fun accessibilityIdsFollowLogicalLettersAcrossQwertyQwertzAndAzerty() {
        val view = measuredKeyboard()
        val qwertyY = accessibilitySnapshot(view, "plektra_key_y")
        val qwertyYId = qwertyY.virtualId

        view.layoutName = "qwertz"
        val qwertzY = accessibilitySnapshot(view, "plektra_key_y")

        assertEquals(qwertyYId, accessibilityVirtualId(view, "plektra_key_y"))
        assertNotEquals(qwertyY.bounds.top, qwertzY.bounds.top)

        val qwertzABounds = accessibilitySnapshot(view, "plektra_key_a").bounds
        view.layoutName = "azerty"
        val azertyABounds = accessibilitySnapshot(view, "plektra_key_a").bounds

        assertNotEquals(qwertzABounds.top, azertyABounds.top)
        assertEquals("plektra_key_a", accessibilitySnapshot(view, "plektra_key_a").resourceName)
    }

    @Test
    fun everyVisibleKeyHasUniqueAccessibleIdentityLabelAndBounds() {
        val view = measuredKeyboard().apply {
            layoutName = "german_multitap_qwertz"
            layoutStyle = AospKeyboardView.SoftwareLayoutStyle.FULL_ISO
            includeNumberRow = true
        }

        val snapshots = view.visibleAccessibilitySnapshots()

        assertEquals(keys(view).size, snapshots.size)
        assertEquals(snapshots.size, snapshots.map { it.virtualId }.distinct().size)
        assertEquals(snapshots.size, snapshots.map { it.resourceName }.distinct().size)
        assertTrue(snapshots.all { it.label.isNotBlank() })
        assertTrue(snapshots.all { it.bounds.width() > 0 && it.bounds.height() > 0 })
        assertTrue(snapshots.any { it.resourceName == "plektra_key_shift" })
        assertTrue(snapshots.any { it.resourceName == "plektra_key_shift_right" })
    }

    @Test
    fun accessibilitySemanticsTrackModifierAndSymStatesWithoutChangingId() {
        val view = measuredKeyboard()
        val eId = accessibilityVirtualId(view, "plektra_key_e")

        assertEquals("e", accessibilitySnapshot(view, "plektra_key_e").label)

        view.shifted = true
        assertEquals(eId, accessibilityVirtualId(view, "plektra_key_e"))
        assertEquals("E", accessibilitySnapshot(view, "plektra_key_e").label)

        view.shifted = false
        view.ctrlPreviewActive = true
        view.ctrlPreviewLabels = mapOf(KeyEvent.KEYCODE_E to "Move up")
        assertEquals("e · Move up", accessibilitySnapshot(view, "plektra_key_e").label)

        view.ctrlPreviewActive = false
        view.symPageActive = true
        view.symPageTextLabels = mapOf("e" to "€")
        assertEquals("€", accessibilitySnapshot(view, "plektra_key_e").label)

        view.symPageActive = false
        view.altPreviewActive = true
        view.altPreviewLabels = mapOf(KeyEvent.KEYCODE_E to "~")
        assertEquals("~", accessibilitySnapshot(view, "plektra_key_e").label)
        assertEquals(eId, accessibilityVirtualId(view, "plektra_key_e"))
    }

    @Test
    fun accessibilityNodesExposeBoundsAndSelectedPressedDisabledStates() {
        val view = measuredKeyboard()
        val ctrlNode = accessibilitySnapshot(view, "plektra_key_ctrl")
        val ctrlBounds = ctrlNode.bounds

        assertTrue(ctrlBounds.width() > 0)
        assertTrue(ctrlBounds.height() > 0)
        assertTrue(ctrlNode.clickable)
        assertTrue(ctrlNode.enabled)
        assertFalse(ctrlNode.selected)

        view.ctrlOneShot = true
        assertTrue(accessibilitySnapshot(view, "plektra_key_ctrl").selected)

        val (x, y) = centerOfLabel(view, "a")
        view.dispatchTouchEvent(motion(MotionEvent.ACTION_DOWN, x, y, 0L))
        assertEquals("Pressed", accessibilitySnapshot(view, "plektra_key_a").stateDescription)
        view.dispatchTouchEvent(motion(MotionEvent.ACTION_CANCEL, x, y, 10L))

        view.isEnabled = false
        val disabledNode = accessibilitySnapshot(view, "plektra_key_a")
        assertFalse(disabledNode.enabled)
        assertFalse(disabledNode.clickable)
        assertEquals("Disabled", disabledNode.stateDescription)
        assertFalse(view.performAccessibilityClickForResourceName("plektra_key_a"))
    }

    @Test
    fun accessibilityClickDispatchesCharacterBackspaceAndModifierLikeTouch() {
        val listener = RecordingListener()
        val view = measuredKeyboard().apply { this.listener = listener }
        assertTrue(view.performAccessibilityClickForResourceName("plektra_key_e"))
        assertTrue(view.performAccessibilityClickForResourceName("plektra_key_backspace"))
        assertTrue(view.performAccessibilityClickForResourceName("plektra_key_ctrl"))

        assertEquals(listOf("e"), listener.texts)
        assertEquals(1, listener.backspaceCount)
        assertEquals(listOf(KeyEvent.KEYCODE_CTRL_LEFT), listener.modifierDownKeyCodes)
        assertEquals(listOf(KeyEvent.KEYCODE_CTRL_LEFT), listener.modifierUpKeyCodes)
    }

    @Test
    fun germanMultitapQwertzCompact_normalizesToQwertzSoftwareGeometry() {
        val view = measuredKeyboard().apply {
            layoutName = "german_multitap_qwertz"
        }

        val labels = labels(view)

        assertTrue(!labels.contains("ä"))
        assertTrue(!labels.contains("ö"))
        assertTrue(!labels.contains("ü"))
        assertTrue(labels.containsAll(listOf("q", "w", "e", "r", "t", "z", "u", "i", "o", "p")))
    }

    @Test
    fun germanMultitapQwertzExtendedIso_rendersVisibleUmlautKeys() {
        val view = measuredKeyboard().apply {
            layoutName = "german_multitap_qwertz"
            layoutStyle = AospKeyboardView.SoftwareLayoutStyle.EXTENDED_ISO
        }

        val labels = labels(view)

        assertTrue(labels.containsAll(listOf("ä", "ö", "ü")))
        assertTrue(labels.containsAll(listOf("q", "w", "e", "r", "t", "z", "u", "i", "o", "p")))
    }

    @Test
    fun numberRowDisabledByDefaultInView_doesNotRenderDigits() {
        val view = measuredKeyboard()

        assertTrue(!labels(view).contains("1"))
        assertTrue(!labels(view).contains("0"))
    }

    @Test
    fun numberRowExtendedIso_alignsWithElevenKeyTopRow() {
        val view = measuredKeyboard().apply {
            layoutName = "german_multitap_qwertz"
            layoutStyle = AospKeyboardView.SoftwareLayoutStyle.EXTENDED_ISO
            includeNumberRow = true
        }

        val labels = labels(view)

        assertTrue(labels.containsAll(listOf("1", "0", "+", "ü")))
        assertEquals(leftOfLabel(view, "q"), leftOfLabel(view, "1"), 0.1f)
        assertEquals(leftOfLabel(view, "ü"), leftOfLabel(view, "+"), 0.1f)
    }

    @Test
    fun longPressDefaultSelection_survivesMoveOutsidePopup_andCommitsFirstAlternateOnRelease() {
        val listener = RecordingListener()
        val view = measuredKeyboard().apply {
            layoutName = "german_multitap_qwertz"
            longPressTimeoutMs = 50L
            longPressAlternatesProvider = { output -> if (output == "u") listOf("ü") else emptyList() }
            this.listener = listener
        }
        val (x, y) = centerOfLabel(view, "u")

        view.dispatchTouchEvent(motion(MotionEvent.ACTION_DOWN, x, y, 0L))
        Shadows.shadowOf(Looper.getMainLooper()).idleFor(60, TimeUnit.MILLISECONDS)
        view.dispatchTouchEvent(motion(MotionEvent.ACTION_MOVE, x, y, 70L))
        view.dispatchTouchEvent(motion(MotionEvent.ACTION_UP, x, y, 80L))

        assertEquals(listOf("ü"), listener.texts)
    }

    @Test
    fun keyHintsSwitch_hidesBothCornerHints_butKeepsCtrlReferencesAndLongPress() {
        val listener = RecordingListener()
        val view = measuredKeyboard().apply {
            longPressTimeoutMs = 50L
            longPressAlternatesProvider = { output -> if (output == "u") listOf("ü") else emptyList() }
            longPressHintProvider = { output -> if (output == "u") "§" else null }
            this.listener = listener
        }
        assertTrue(drawnTexts(view).containsAll(listOf("ü", "§")))

        view.showKeyHints = false
        val hidden = drawnTexts(view)
        assertFalse(hidden.contains("ü"))
        assertFalse(hidden.contains("§"))
        assertTrue(hidden.contains("u"))

        view.ctrlShortcutDisplay = SettingsManager.SoftwareCtrlShortcutDisplay.ICONS_WITH_CORNER_LETTERS
        view.ctrlPreviewActive = true
        view.ctrlPreviewLabels = mapOf(KeyEvent.KEYCODE_U to "Undo")
        val ctrl = drawnTexts(view)
        assertTrue(ctrl.containsAll(listOf("Undo", "u")))
        view.ctrlPreviewActive = false

        val (x, y) = centerOfLabel(view, "u")
        view.dispatchTouchEvent(motion(MotionEvent.ACTION_DOWN, x, y, 0L))
        Shadows.shadowOf(Looper.getMainLooper()).idleFor(60, TimeUnit.MILLISECONDS)
        view.dispatchTouchEvent(motion(MotionEvent.ACTION_UP, x, y, 80L))
        assertEquals(listOf("ü"), listener.texts)
    }

    @Test
    fun keyPreviewWiderThanAVeryNarrowKeyboard_startsAtItsEdgeInsteadOfCrashing() {
        val listener = RecordingListener()
        // Narrower than a key preview (52dp at least): clamping to an empty range used to throw
        val view = measuredKeyboard(width = 40).apply { this.listener = listener }
        val (x, y) = centerOfLabel(view, "a")

        view.dispatchTouchEvent(motion(MotionEvent.ACTION_DOWN, x, y, 0L))

        val preview = field<Any?>(view, "previewPopupState")
        assertTrue(preview != null)
        assertEquals(0f, field<RectF>(preview!!, "rect").left, 0f)
    }

    @Test
    fun touchDown_emitsKeyPressSoundImmediately() {
        val listener = RecordingListener()
        val view = measuredKeyboard().apply {
            this.listener = listener
        }
        val (x, y) = centerOfLabel(view, "a")

        view.dispatchTouchEvent(motion(MotionEvent.ACTION_DOWN, x, y, 0L))

        assertEquals(listOf(KeyEvent.KEYCODE_A), listener.soundKeyCodes)
    }

    @Test
    fun touchTrace_recordsGeometryTouchesAndCommitOnlyWhenEditorAllows() {
        val recorder = object : TouchTraceSink {
            val geometries = mutableListOf<KeyboardGeometrySnapshot>()
            val touches = mutableListOf<TouchSample>()
            val commits = mutableListOf<KeyCommit>()
            override fun onGeometry(snapshot: KeyboardGeometrySnapshot) { geometries += snapshot }
            override fun onTouch(sample: TouchSample) { touches += sample }
            override fun onKeyCommitted(commit: KeyCommit) { commits += commit }
        }
        val view = measuredKeyboard().apply { listener = RecordingListener() }
        val (x, y) = centerOfLabel(view, "a")
        try {
            TouchTraceHub.sink = recorder
            TouchTraceHub.editorAllowsTrace = false
            view.dispatchTouchEvent(motion(MotionEvent.ACTION_DOWN, x, y, 0L))
            view.dispatchTouchEvent(motion(MotionEvent.ACTION_UP, x, y, 20L))
            assertTrue(recorder.touches.isEmpty())

            TouchTraceHub.editorAllowsTrace = true
            view.dispatchTouchEvent(motion(MotionEvent.ACTION_DOWN, x, y, 40L))
            view.dispatchTouchEvent(motion(MotionEvent.ACTION_UP, x, y, 60L))
        } finally {
            TouchTraceHub.sink = null
            TouchTraceHub.editorAllowsTrace = false
        }

        assertEquals(1, recorder.geometries.size)
        assertEquals(listOf("down", "up"), recorder.touches.map { it.phase })
        val aIndex = recorder.geometries.single().keys.first { it.label == "a" }.index
        assertEquals(aIndex, recorder.touches.first().uiKeyIndex)
        assertEquals(aIndex, recorder.touches.first().nearby.first().index)
        assertEquals(listOf("a"), recorder.commits.map { it.output })
    }

    @Test
    fun backspaceInTypingTrainingMarksInsteadOfDeleting() {
        val listener = RecordingListener()
        val deletes = mutableListOf<Long>()
        val sink = object : TouchTraceSink {
            override fun onGeometry(snapshot: KeyboardGeometrySnapshot) = Unit
            override fun onTouch(sample: TouchSample) = Unit
            override fun onKeyCommitted(commit: KeyCommit) = Unit
            override fun onUserDelete(uptimeMs: Long) { deletes += uptimeMs }
        }
        val view = measuredKeyboard().apply { this.listener = listener }
        val (x, y) = centerOfLabel(view, "⌫")
        try {
            TouchTraceHub.sink = sink
            TouchTraceHub.editorAllowsTrace = true
            view.dispatchTouchEvent(motion(MotionEvent.ACTION_DOWN, x, y, 0L))
            view.dispatchTouchEvent(motion(MotionEvent.ACTION_UP, x, y, 20L))
            assertEquals(1, deletes.size)
            assertEquals(0, listener.backspaceCount)

            TouchTraceHub.editorAllowsTrace = false
            view.dispatchTouchEvent(motion(MotionEvent.ACTION_DOWN, x, y, 40L))
            view.dispatchTouchEvent(motion(MotionEvent.ACTION_UP, x, y, 60L))
        } finally {
            TouchTraceHub.sink = null
            TouchTraceHub.editorAllowsTrace = false
        }
        assertEquals(1, deletes.size)
        assertEquals(1, listener.backspaceCount)
    }

    @Test
    fun keyCorrectionPicksContextLetterAtBoundaryAndKeepsItWhileFingerStays() {
        val listener = RecordingListener()
        val view = measuredKeyboard().apply {
            this.listener = listener
            keyCorrectionEnabled = true
        }
        val e = field<RectF>(keyForLabel(view, "e"), "hitRect")
        val r = field<RectF>(keyForLabel(view, "r"), "hitRect")
        val (dx, dy) = centerOfLabel(view, "d")
        try {
            KeyCorrection.charContext = CharContext { prefix -> if (prefix == "d") mapOf('e' to 100f, 'r' to 1f) else null }
            KeyCorrection.editorAllowsCorrection = true
            TouchTraceHub.editorAllowsTrace = false
            KeyCorrection.invalidateWordContext()
            view.dispatchTouchEvent(motion(MotionEvent.ACTION_DOWN, dx, dy, 0L))
            view.dispatchTouchEvent(motion(MotionEvent.ACTION_UP, dx, dy, 20L))
            // Just inside r, at the e|r boundary; a small move stays on the touched key.
            val x = r.left + 0.5f
            view.dispatchTouchEvent(motion(MotionEvent.ACTION_DOWN, x, r.centerY(), 40L))
            view.dispatchTouchEvent(motion(MotionEvent.ACTION_MOVE, x + 1f, r.centerY(), 50L))
            view.dispatchTouchEvent(motion(MotionEvent.ACTION_UP, x + 1f, r.centerY(), 60L))
            // A clear hit in the middle of r is never re-decided.
            view.dispatchTouchEvent(motion(MotionEvent.ACTION_DOWN, r.centerX(), r.centerY(), 80L))
            view.dispatchTouchEvent(motion(MotionEvent.ACTION_UP, r.centerX(), r.centerY(), 100L))
        } finally {
            KeyCorrection.charContext = null
        }
        assertTrue(e.right <= r.left + 1f)
        assertEquals(listOf("d", "e", "r"), listener.texts)
    }

    @Test
    fun shiftKeyTap_notifiesListener() {
        val listener = RecordingListener()
        val view = measuredKeyboard().apply {
            this.listener = listener
        }
        val (x, y) = centerOfLabel(view, "⇧")

        view.dispatchTouchEvent(motion(MotionEvent.ACTION_DOWN, x, y, 0L))
        view.dispatchTouchEvent(motion(MotionEvent.ACTION_UP, x, y, 20L))

        assertEquals(1, listener.shiftCount)
    }

    @Test
    fun symPageShiftLongPress_doesNotOpenSymbolPicker() {
        val listener = RecordingListener()
        val view = measuredKeyboard().apply {
            symPageActive = true
            longPressTimeoutMs = 50L
            this.listener = listener
        }
        val (x, y) = centerOfLabel(view, "⇧")

        view.dispatchTouchEvent(motion(MotionEvent.ACTION_DOWN, x, y, 0L))
        Shadows.shadowOf(Looper.getMainLooper()).idleFor(60, TimeUnit.MILLISECONDS)
        view.dispatchTouchEvent(motion(MotionEvent.ACTION_UP, x, y, 70L))

        assertTrue(listener.symbolLongPressKeyCodes.isEmpty())
        assertEquals(1, listener.shiftCount)
    }

    @Test
    fun symPageCharacterLongPress_opensSymbolPicker() {
        val listener = RecordingListener()
        val view = measuredKeyboard().apply {
            symPageActive = true
            longPressTimeoutMs = 50L
            this.listener = listener
        }
        val (x, y) = centerOfLabel(view, "a")

        view.dispatchTouchEvent(motion(MotionEvent.ACTION_DOWN, x, y, 0L))
        Shadows.shadowOf(Looper.getMainLooper()).idleFor(60, TimeUnit.MILLISECONDS)
        view.dispatchTouchEvent(motion(MotionEvent.ACTION_UP, x, y, 70L))

        assertEquals(listOf(KeyEvent.KEYCODE_A), listener.symbolLongPressKeyCodes)
        assertEquals(emptyList<String>(), listener.texts)
    }

    @Test
    fun symPageTextLabels_commitExactVirtualSymbolText() {
        val listener = RecordingListener()
        val view = measuredKeyboard().apply {
            layoutName = "german_multitap_qwertz"
            layoutStyle = AospKeyboardView.SoftwareLayoutStyle.EXTENDED_ISO
            symPageActive = true
            symPageTextLabels = mapOf("ü" to "🙃")
            this.listener = listener
        }
        val (x, y) = centerOfLabel(view, "ü")

        view.dispatchTouchEvent(motion(MotionEvent.ACTION_DOWN, x, y, 0L))
        view.dispatchTouchEvent(motion(MotionEvent.ACTION_UP, x, y, 20L))

        assertEquals(listOf("🙃"), listener.symbolTexts)
        assertEquals(emptyList<String>(), listener.texts)
    }

    @Test
    fun activeSymPage_replacesCtrlSlotWithTappableZero() {
        val listener = RecordingListener()
        val view = measuredKeyboard().apply {
            symPageActive = true
            symPageLabels = mapOf(KeyEvent.KEYCODE_CTRL_LEFT to "0")
            this.listener = listener
        }
        val (x, y) = centerOfLabel(view, "CTRL")

        assertEquals("0", accessibilitySnapshot(view, "plektra_key_ctrl").label)
        view.dispatchTouchEvent(motion(MotionEvent.ACTION_DOWN, x, y, 0L))
        view.dispatchTouchEvent(motion(MotionEvent.ACTION_UP, x, y, 20L))

        assertEquals(listOf("0"), listener.symbolTexts)
        assertEquals(0, listener.ctrlCount)
        assertTrue(view.performAccessibilityClickForResourceName("plektra_key_ctrl"))
        assertEquals(listOf("0", "0"), listener.symbolTexts)
        assertEquals(0, listener.ctrlCount)
    }

    @Test
    fun heldSymPreview_replacesCtrlSlotWithTappableZero() {
        val listener = RecordingListener()
        val view = measuredKeyboard().apply {
            symPreviewLabels = mapOf(KeyEvent.KEYCODE_CTRL_LEFT to "0")
            this.listener = listener
        }
        val (symX, symY) = centerOfLabel(view, "SYM")
        val (ctrlX, ctrlY) = centerOfLabel(view, "CTRL")

        view.dispatchTouchEvent(motion(MotionEvent.ACTION_DOWN, symX, symY, 0L))
        assertEquals("0", previewLabel(view, keyForLabel(view, "CTRL")))
        view.dispatchTouchEvent(
            multiPointerMotion(
                actionMasked = MotionEvent.ACTION_POINTER_DOWN,
                actionIndex = 1,
                coordinates = listOf(symX to symY, ctrlX to ctrlY),
                offsetMs = 10L
            )
        )
        view.dispatchTouchEvent(
            multiPointerMotion(
                actionMasked = MotionEvent.ACTION_POINTER_UP,
                actionIndex = 1,
                coordinates = listOf(symX to symY, ctrlX to ctrlY),
                offsetMs = 20L
            )
        )
        view.dispatchTouchEvent(motion(MotionEvent.ACTION_UP, symX, symY, 30L))

        assertEquals(listOf("0"), listener.symbolTexts)
        assertEquals(0, listener.ctrlCount)
    }

    @Test
    fun ctrlPreviewActive_hidesSymPageTextLabels() {
        val view = measuredKeyboard().apply {
            layoutName = "german_multitap_qwertz"
            layoutStyle = AospKeyboardView.SoftwareLayoutStyle.EXTENDED_ISO
            symPageActive = true
            symPageLabels = mapOf(KeyEvent.KEYCODE_U to "❤️")
            symPageTextLabels = mapOf("ü" to "🙃")
            ctrlPreviewActive = true
            ctrlPreviewLabels = mapOf(KeyEvent.KEYCODE_U to "OK")
        }
        val uKey = keyForLabel(view, "u")
        val umlautKey = keyForLabel(view, "ü")

        assertEquals(null, symPageLabel(view, uKey))
        assertEquals("OK", previewLabel(view, uKey))
        assertEquals(null, symPageLabel(view, umlautKey))
        assertEquals(null, previewLabel(view, umlautKey))
    }

    @Test
    fun displayHint_usesCurrentLongPressProvider_evenWhenShiftedHintMatchesLabel() {
        val view = measuredKeyboard().apply {
            shifted = true
            longPressAlternatesProvider = { output -> if (output == "e") listOf("E") else emptyList() }
        }
        val key = keyForLabel(view, "e")

        assertEquals("E", displayHint(view, key))
    }

    @Test
    fun displayHint_usesAltProviderInsteadOfStaticNumberRow() {
        val view = measuredKeyboard().apply {
            longPressAlternatesProvider = { output -> if (output == "u") listOf("-") else emptyList() }
        }
        val key = keyForLabel(view, "u")

        assertEquals("-", displayHint(view, key))
    }

    @Test
    fun secondFingerShortPress_commitsHeldCharacterThenSecondCharacter() {
        val listener = RecordingListener()
        val view = measuredKeyboard().apply {
            longPressTimeoutMs = 50L
            longPressAlternatesProvider = { output -> if (output == "e") listOf("é") else emptyList() }
            this.listener = listener
        }
        val (kx, ky) = centerOfLabel(view, "k")
        val (ex, ey) = centerOfLabel(view, "e")

        view.dispatchTouchEvent(motion(MotionEvent.ACTION_DOWN, kx, ky, 0L))
        Shadows.shadowOf(Looper.getMainLooper()).idleFor(60, TimeUnit.MILLISECONDS)
        view.dispatchTouchEvent(
            multiPointerMotion(
                actionMasked = MotionEvent.ACTION_POINTER_DOWN,
                actionIndex = 1,
                coordinates = listOf(kx to ky, ex to ey),
                offsetMs = 70L
            )
        )
        view.dispatchTouchEvent(
            multiPointerMotion(
                actionMasked = MotionEvent.ACTION_MOVE,
                actionIndex = 0,
                coordinates = listOf(kx to ky, ex to ey),
                offsetMs = 80L
            )
        )
        view.dispatchTouchEvent(
            multiPointerMotion(
                actionMasked = MotionEvent.ACTION_POINTER_UP,
                actionIndex = 0,
                coordinates = listOf(kx to ky, ex to ey),
                offsetMs = 90L
            )
        )
        view.dispatchTouchEvent(motion(MotionEvent.ACTION_UP, ex, ey, 100L))

        assertEquals(listOf("k", "e"), listener.texts)
    }

    @Test
    fun secondFingerLongPress_commitsHeldCharacterThenSecondCharacterVariation() {
        val listener = RecordingListener()
        val view = measuredKeyboard().apply {
            longPressTimeoutMs = 50L
            longPressAlternatesProvider = { output -> if (output == "e") listOf("é") else emptyList() }
            this.listener = listener
        }
        val (kx, ky) = centerOfLabel(view, "k")
        val (ex, ey) = centerOfLabel(view, "e")

        view.dispatchTouchEvent(motion(MotionEvent.ACTION_DOWN, kx, ky, 0L))
        Shadows.shadowOf(Looper.getMainLooper()).idleFor(60, TimeUnit.MILLISECONDS)
        view.dispatchTouchEvent(
            multiPointerMotion(
                actionMasked = MotionEvent.ACTION_POINTER_DOWN,
                actionIndex = 1,
                coordinates = listOf(kx to ky, ex to ey),
                offsetMs = 70L
            )
        )
        view.dispatchTouchEvent(
            multiPointerMotion(
                actionMasked = MotionEvent.ACTION_MOVE,
                actionIndex = 0,
                coordinates = listOf(kx to ky, ex to ey),
                offsetMs = 80L
            )
        )
        view.dispatchTouchEvent(
            multiPointerMotion(
                actionMasked = MotionEvent.ACTION_POINTER_UP,
                actionIndex = 0,
                coordinates = listOf(kx to ky, ex to ey),
                offsetMs = 90L
            )
        )
        Shadows.shadowOf(Looper.getMainLooper()).idleFor(60, TimeUnit.MILLISECONDS)
        view.dispatchTouchEvent(motion(MotionEvent.ACTION_UP, ex, ey, 150L))

        assertEquals(listOf("k", "é"), listener.texts)
    }

    @Test
    fun fullSoftwareStylesUseCustomCyrillicPunctuationPositions() {
        val context = RuntimeEnvironment.getApplication()
        val name = "Cyrillic punctuation"
        val mapping = rocks.pkb.plektra.data.layout.LayoutMapping("х", "Х")
        assertTrue(rocks.pkb.plektra.data.layout.LayoutFileStore.saveLayout(context, name, mapOf(
            KeyEvent.KEYCODE_Q to rocks.pkb.plektra.data.layout.LayoutMapping("й", "Й"),
            KeyEvent.KEYCODE_P to rocks.pkb.plektra.data.layout.LayoutMapping("п", "П"),
            KeyEvent.KEYCODE_COMMA to mapping, KeyEvent.KEYCODE_PERIOD to mapping,
            KeyEvent.KEYCODE_LEFT_BRACKET to mapping, KeyEvent.KEYCODE_APOSTROPHE to mapping,
            KeyEvent.KEYCODE_SEMICOLON to mapping, KeyEvent.KEYCODE_SLASH to mapping)))
        for (style in AospKeyboardView.SoftwareLayoutStyle.entries) {
            val listener = RecordingListener()
            val view = measuredKeyboard().apply { layoutName = name; layoutStyle = style; this.listener = listener }
            if (style == AospKeyboardView.SoftwareLayoutStyle.COMPACT) {
                assertEquals("х", displayHint(view, keyForLabel(view, "p")))
            }
            for (base in (if (style in listOf(AospKeyboardView.SoftwareLayoutStyle.FULL_ANSI, AospKeyboardView.SoftwareLayoutStyle.FULL_ISO)) listOf("[", "'", ";", "/") else emptyList()) + listOf(",", ".")) {
                val key = keyForLabel(view, base)
                val method = AospKeyboardView::class.java.getDeclaredMethod("displayLabel", field<Any>(key, "spec").javaClass)
                method.isAccessible = true
                assertEquals("х", method.invoke(view, field<Any>(key, "spec")))
                val (x, y) = centerOfLabel(view, base)
                view.dispatchTouchEvent(motion(MotionEvent.ACTION_DOWN, x, y, 0L))
                view.dispatchTouchEvent(motion(MotionEvent.ACTION_UP, x, y, 20L))
                assertEquals("х", listener.texts.last())
            }
        }
    }

    @Test
    fun bulgarianSoftwareProfileExposesItsCompleteAlphabetAndPopupCommitsExtraLetter() {
        val context = RuntimeEnvironment.getApplication()
        val mappings = requireNotNull(rocks.pkb.plektra.data.layout.JsonLayoutLoader.loadLayout(context.assets, "bulgarian_phonetic", context))
        val available = mappings.values.flatMap { listOf(it.lowercase) + it.taps.map { tap -> tap.lowercase } }.joinToString("").toSet()
        assertTrue("Missing Bulgarian letters", available.containsAll("абвгдежзийклмнопрстуфхцчшщъьюя".toSet()))
        val listener = RecordingListener()
        val view = measuredKeyboard().apply { layoutName = "bulgarian_phonetic"; longPressTimeoutMs = 50L; this.listener = listener }
        val (x, y) = centerOfLabel(view, "z")
        view.dispatchTouchEvent(motion(MotionEvent.ACTION_DOWN, x, y, 0L))
        Shadows.shadowOf(Looper.getMainLooper()).idleFor(60, TimeUnit.MILLISECONDS)
        val panel = field<Any>(view, "moreKeysPanelState")
        val rect = field<RectF>(panel, "popupRectInView")
        view.dispatchTouchEvent(motion(MotionEvent.ACTION_MOVE, rect.centerX(), rect.centerY(), 65L))
        view.dispatchTouchEvent(motion(MotionEvent.ACTION_UP, rect.centerX(), rect.centerY(), 70L))
        assertEquals(listOf("ж"), listener.texts)
    }

    @Test
    fun everyBundledCyrillicMultitapLetterCanBeSelectedFromItsPopupWithAndWithoutShift() {
        val context = RuntimeEnvironment.getApplication()
        for (layout in listOf("russian_standard", "russian_jcuken", "russian_translit", "ukrainian",
            "serbian_cyrillic", "bulgarian_phonetic", "bulgarian_phonetic_traditional", "Cyrillic_Translite")) {
            val mappings = requireNotNull(rocks.pkb.plektra.data.layout.JsonLayoutLoader.loadLayout(context.assets, layout, context))
            for (shift in listOf(false, true)) {
                for ((code, mapping) in mappings.filterKeys { it in KeyEvent.KEYCODE_A..KeyEvent.KEYCODE_Z }) {
                    for (tap in mapping.taps.drop(1)) {
                        val expected = if (shift) tap.uppercase else tap.lowercase
                        val listener = RecordingListener()
                        val view = measuredKeyboard().apply { layoutName = layout; shifted = shift; longPressTimeoutMs = 50L; this.listener = listener }
                        val (x, y) = centerOfLabel(view, ('a' + code - KeyEvent.KEYCODE_A).toString())
                        view.dispatchTouchEvent(motion(MotionEvent.ACTION_DOWN, x, y, 0L))
                        Shadows.shadowOf(Looper.getMainLooper()).idleFor(60, TimeUnit.MILLISECONDS)
                        val panel = field<Any>(view, "moreKeysPanelState")
                        val choices = field<List<Any>>(panel, "keys")
                        val index = choices.indexOfFirst { field<String>(it, "output") == expected }
                        assertTrue("$layout missing popup output $expected", index >= 0)
                        val rect = field<RectF>(panel, "popupRectInView")
                        val px = rect.left + field<Float>(panel, "padding") + (index + .5f) * field<Float>(panel, "keyWidth")
                        view.dispatchTouchEvent(motion(MotionEvent.ACTION_MOVE, px, rect.centerY(), 65L))
                        view.dispatchTouchEvent(motion(MotionEvent.ACTION_UP, px, rect.centerY(), 70L))
                        assertEquals("$layout/$expected", expected, listener.texts.last())
                    }
                }
            }
        }
    }

    @Test
    fun narrowKeyboardWrapsManyCyrillicAlternatesAndCanSelectLastRow() {
        val context = RuntimeEnvironment.getApplication()
        val letters = "абвгдежзийклмнопрстуфхцчшщъьюя"
        val mapping = rocks.pkb.plektra.data.layout.LayoutMapping("я", "Я", true,
            letters.map { rocks.pkb.plektra.data.layout.TapMapping(it.toString(), it.uppercase()) })
        assertTrue(rocks.pkb.plektra.data.layout.LayoutFileStore.saveLayout(context, "Many Cyrillic taps", mapOf(KeyEvent.KEYCODE_Q to mapping)))
        val listener = RecordingListener()
        val view = measuredKeyboard().apply {
            layoutName = "Many Cyrillic taps"; longPressTimeoutMs = 50L; this.listener = listener
            longPressLayerAlternatesProvider = { listOf("@", "#", "€").map { AospKeyboardView.LongPressLayerAlternative(it, it) } }
        }
        view.layout(0, 0, 240, 240)
        val (x, y) = centerOfLabel(view, "q")
        view.dispatchTouchEvent(motion(MotionEvent.ACTION_DOWN, x, y, 0L))
        Shadows.shadowOf(Looper.getMainLooper()).idleFor(60, TimeUnit.MILLISECONDS)
        val panel = field<Any>(view, "moreKeysPanelState")
        val rect = field<RectF>(panel, "popupRectInView")
        assertTrue(rect.width() <= view.width)
        assertTrue("Popup must remain inside its IME window", rect.top >= 0f)
        assertTrue(rect.bottom <= view.rootView.height)
        val layerRect = field<RectF>(panel, "layerPopupRectInView")
        assertTrue(layerRect.top >= 0f && layerRect.bottom <= view.rootView.height)
        assertFalse("Character cells must not be covered by modifier layer", RectF.intersects(rect, layerRect))
        val choices = field<List<Any>>(panel, "keys")
        val columns = field<Int>(panel, "columns")
        assertTrue(choices.lastIndex >= columns)
        for (index in listOf(0, choices.size / 2, choices.lastIndex, choices.lastIndex)) {
            if (listener.texts.isNotEmpty()) {
                view.dispatchTouchEvent(motion(MotionEvent.ACTION_DOWN, x, y, 0L))
                Shadows.shadowOf(Looper.getMainLooper()).idleFor(60, TimeUnit.MILLISECONDS)
            }
            val px = rect.left + field<Float>(panel, "padding") + (index % columns + .5f) * field<Float>(panel, "keyWidth")
            val py = if (listener.texts.size == 3) rect.bottom - field<Float>(panel, "padding") - 2f else rect.top + field<Float>(panel, "padding") + (index / columns + .5f) * field<Float>(panel, "keyHeight")
            view.dispatchTouchEvent(motion(MotionEvent.ACTION_MOVE, px, py, 65L))
            view.dispatchTouchEvent(motion(MotionEvent.ACTION_UP, px, py, 70L))
            assertEquals(field<String>(choices[index], "output"), listener.texts.last())
        }
        assertEquals("ю", listener.texts.last())
    }

    @Test
    fun numberKeypad_replacesLettersAndLayoutKeyTapReturnsToFullKeyboard() {
        val listener = RecordingListener()
        val view = measuredKeyboard().apply {
            includeNumberRow = true
            keypad = SoftwareKeypad.NUMBER
            this.listener = listener
        }
        val rendered = labels(view)
        assertTrue(rendered.containsAll(listOf("1", "2", "3", "4", "5", "6", "7", "8", "9", "0", ".", "-", "ABC")))
        assertFalse(rendered.contains("q"))
        assertEquals(4, keys(view).map { field<RectF>(it, "hitRect").top }.distinct().size)
        val (zx, zy) = centerOfLabel(view, "0")
        view.dispatchTouchEvent(motion(MotionEvent.ACTION_DOWN, zx, zy, 0L))
        view.dispatchTouchEvent(motion(MotionEvent.ACTION_UP, zx, zy, 20L))
        val (x, y) = centerOfLabel(view, "ABC")
        view.dispatchTouchEvent(motion(MotionEvent.ACTION_DOWN, x, y, 30L))
        view.dispatchTouchEvent(motion(MotionEvent.ACTION_UP, x, y, 50L))
        assertEquals(listOf("0"), listener.texts)
        assertEquals(listOf(SoftwareKeyboardPageChoices.LETTERS), listener.pageChoices)
        assertTrue(listener.modifierDownKeyCodes.isEmpty())

        view.keypad = SoftwareKeypad.FULL
        assertTrue(labels(view).contains("q"))
    }

    @Test
    fun phoneKeypad_offersPlusStarHashAndKeepsBottomLeftLayoutKey() {
        val view = measuredKeyboard().apply { keypad = SoftwareKeypad.PHONE }
        val rendered = labels(view)
        assertTrue(rendered.containsAll(listOf("+", "*", "#", "0", "ABC")))
        val abcLeft = leftOfLabel(view, "ABC")
        assertTrue(keys(view).all { field<RectF>(it, "hitRect").left >= abcLeft })
        assertTrue(centerOfLabel(view, "ABC").second >= centerOfLabel(view, "7").second)
    }

    @Test
    fun keypadLongPressUsesOnlyItsOwnAlternates() {
        val listener = RecordingListener()
        val view = measuredKeyboard().apply {
            keypad = SoftwareKeypad.PHONE
            longPressTimeoutMs = 50L
            longPressAlternatesProvider = { listOf("x") }
            this.listener = listener
        }
        val (x, y) = centerOfLabel(view, "0")
        view.dispatchTouchEvent(motion(MotionEvent.ACTION_DOWN, x, y, 0L))
        Shadows.shadowOf(Looper.getMainLooper()).idleFor(60, TimeUnit.MILLISECONDS)
        view.dispatchTouchEvent(motion(MotionEvent.ACTION_UP, x, y, 70L))
        assertEquals(listOf("+"), listener.texts)
    }

    @Test
    fun layoutKeyHold_opensChooserAndSlidingSelectsChoiceOnRelease() {
        val listener = RecordingListener()
        val view = measuredKeyboard().apply {
            keypad = SoftwareKeypad.NUMBER
            longPressTimeoutMs = 50L
            pageChoices = chooserChoices()
            this.listener = listener
        }
        val (x, y) = centerOfLabel(view, "ABC")
        view.dispatchTouchEvent(motion(MotionEvent.ACTION_DOWN, x, y, 0L))
        Shadows.shadowOf(Looper.getMainLooper()).idleFor(60, TimeUnit.MILLISECONDS)
        val panel = requireNotNull(field<Any?>(view, "moreKeysPanelState"))
        assertTrue(field<Boolean>(panel, "pageChooser"))
        val rect = field<RectF>(panel, "popupRectInView")
        assertTrue(rect.bottom <= field<RectF>(keyForLabel(view, "ABC"), "visualRect").top)
        val keyWidth = field<Float>(panel, "keyWidth")
        val padding = field<Float>(panel, "padding")
        val targetX = rect.left + padding + keyWidth * 2.5f
        val targetY = rect.centerY()
        view.dispatchTouchEvent(motion(MotionEvent.ACTION_MOVE, targetX, targetY, 70L))
        view.dispatchTouchEvent(motion(MotionEvent.ACTION_UP, targetX, targetY, 80L))
        assertEquals(listOf(SoftwareKeyboardPageChoices.PHONE), listener.pageChoices)
        assertTrue(listener.texts.isEmpty())
    }

    @Test
    fun layoutKeyHold_releasedWithoutSliding_keepsCurrentPage() {
        val listener = RecordingListener()
        val view = measuredKeyboard().apply {
            keypad = SoftwareKeypad.NUMBER
            longPressTimeoutMs = 50L
            pageChoices = chooserChoices()
            this.listener = listener
        }
        val (x, y) = centerOfLabel(view, "ABC")
        view.dispatchTouchEvent(motion(MotionEvent.ACTION_DOWN, x, y, 0L))
        Shadows.shadowOf(Looper.getMainLooper()).idleFor(60, TimeUnit.MILLISECONDS)
        view.dispatchTouchEvent(motion(MotionEvent.ACTION_UP, x, y, 70L))
        assertTrue(listener.pageChoices.isEmpty())
        assertTrue(listener.texts.isEmpty())
    }

    @Test
    fun symPageLayoutKey_tapCyclesAndHoldOpensChooser() {
        val listener = RecordingListener()
        val view = measuredKeyboard().apply {
            symPageActive = true
            symbolsLabel = "ABC"
            longPressTimeoutMs = 50L
            pageChoices = chooserChoices()
            this.listener = listener
        }
        val (x, y) = centerOfLabel(view, "SYM")
        view.dispatchTouchEvent(motion(MotionEvent.ACTION_DOWN, x, y, 0L))
        view.dispatchTouchEvent(motion(MotionEvent.ACTION_UP, x, y, 20L))
        assertEquals(1, listener.symbolCount)
        assertTrue(listener.modifierDownKeyCodes.isEmpty())

        view.dispatchTouchEvent(motion(MotionEvent.ACTION_DOWN, x, y, 30L))
        Shadows.shadowOf(Looper.getMainLooper()).idleFor(60, TimeUnit.MILLISECONDS)
        assertTrue(field<Boolean>(requireNotNull(field<Any?>(view, "moreKeysPanelState")), "pageChooser"))
        view.dispatchTouchEvent(motion(MotionEvent.ACTION_UP, x, y, 100L))
        assertEquals(1, listener.symbolCount)
    }

    @Test
    fun lettersPageSymKeyHold_opensChooserAfterHoldThresholdAndSelectsOnRelease() {
        val listener = RecordingListener()
        val view = measuredKeyboard().apply {
            longPressTimeoutMs = 50L
            pageChoices = chooserChoices()
            this.listener = listener
        }
        val (x, y) = centerOfLabel(view, "SYM")
        view.dispatchTouchEvent(motion(MotionEvent.ACTION_DOWN, x, y, 0L))
        assertEquals(listOf(KeyEvent.KEYCODE_SYM), listener.modifierDownKeyCodes)
        // A short long-press setting must not turn a SYM tap into a chooser.
        Shadows.shadowOf(Looper.getMainLooper()).idleFor(AospKeyboardView.SYM_HOLD_MIN_MS - 10, TimeUnit.MILLISECONDS)
        assertEquals(null, field<Any?>(view, "moreKeysPanelState"))

        Shadows.shadowOf(Looper.getMainLooper()).idleFor(20, TimeUnit.MILLISECONDS)
        val panel = requireNotNull(field<Any?>(view, "moreKeysPanelState"))
        assertTrue(field<Boolean>(panel, "pageChooser"))
        // The SYM preview ends when the chooser opens.
        assertEquals(listOf(KeyEvent.KEYCODE_SYM), listener.modifierUpKeyCodes)
        val rect = field<RectF>(panel, "popupRectInView")
        assertTrue(rect.bottom <= field<RectF>(keyForLabel(view, "SYM"), "visualRect").top)
        val targetX = rect.left + field<Float>(panel, "padding") + field<Float>(panel, "keyWidth") * 1.5f
        view.dispatchTouchEvent(motion(MotionEvent.ACTION_MOVE, targetX, rect.centerY(), 400L))
        view.dispatchTouchEvent(motion(MotionEvent.ACTION_UP, targetX, rect.centerY(), 410L))
        assertEquals(listOf(SoftwareKeyboardPageChoices.NUMBER), listener.pageChoices)
        assertEquals(listOf(KeyEvent.KEYCODE_SYM), listener.modifierUpKeyCodes)
        assertEquals(0, listener.symbolCount)
        assertTrue(listener.texts.isEmpty())
    }

    @Test
    fun lettersPageSymChordBeforeHoldThreshold_keepsChordAndOpensNoChooser() {
        val listener = RecordingListener()
        val view = measuredKeyboard().apply {
            symPreviewLabels = mapOf(KeyEvent.KEYCODE_CTRL_LEFT to "0")
            pageChoices = chooserChoices()
            this.listener = listener
        }
        val (symX, symY) = centerOfLabel(view, "SYM")
        val (ctrlX, ctrlY) = centerOfLabel(view, "CTRL")
        view.dispatchTouchEvent(motion(MotionEvent.ACTION_DOWN, symX, symY, 0L))
        view.dispatchTouchEvent(
            multiPointerMotion(MotionEvent.ACTION_POINTER_DOWN, 1, listOf(symX to symY, ctrlX to ctrlY), 100L)
        )
        Shadows.shadowOf(Looper.getMainLooper()).idleFor(1000, TimeUnit.MILLISECONDS)
        assertEquals(null, field<Any?>(view, "moreKeysPanelState"))
        view.dispatchTouchEvent(
            multiPointerMotion(MotionEvent.ACTION_POINTER_UP, 1, listOf(symX to symY, ctrlX to ctrlY), 1100L)
        )
        view.dispatchTouchEvent(motion(MotionEvent.ACTION_UP, symX, symY, 1200L))
        assertEquals(listOf("0"), listener.symbolTexts)
        assertTrue(listener.pageChoices.isEmpty())
        assertEquals(listOf(KeyEvent.KEYCODE_SYM), listener.modifierUpKeyCodes)
    }

    @Test
    fun lettersPageSymSlideBeforeHoldThreshold_opensNoChooser() {
        val listener = RecordingListener()
        val view = measuredKeyboard().apply {
            pageChoices = chooserChoices()
            this.listener = listener
        }
        val (symX, symY) = centerOfLabel(view, "SYM")
        val (ctrlX, ctrlY) = centerOfLabel(view, "CTRL")
        view.dispatchTouchEvent(motion(MotionEvent.ACTION_DOWN, symX, symY, 0L))
        view.dispatchTouchEvent(motion(MotionEvent.ACTION_MOVE, ctrlX, ctrlY, 100L))
        Shadows.shadowOf(Looper.getMainLooper()).idleFor(AospKeyboardView.SYM_HOLD_MIN_MS + 50, TimeUnit.MILLISECONDS)
        val panel = field<Any?>(view, "moreKeysPanelState")
        assertTrue(panel == null || !field<Boolean>(panel, "pageChooser"))
    }

    @Test
    fun lettersPageSymKeyHoldWithoutChoices_staysSymModifier() {
        val listener = RecordingListener()
        val view = measuredKeyboard().apply { this.listener = listener }
        val (x, y) = centerOfLabel(view, "SYM")
        view.dispatchTouchEvent(motion(MotionEvent.ACTION_DOWN, x, y, 0L))
        Shadows.shadowOf(Looper.getMainLooper()).idleFor(1000, TimeUnit.MILLISECONDS)
        assertEquals(null, field<Any?>(view, "moreKeysPanelState"))
        view.dispatchTouchEvent(motion(MotionEvent.ACTION_UP, x, y, 1000L))
        assertEquals(listOf(KeyEvent.KEYCODE_SYM), listener.modifierUpKeyCodes)
    }

    @Test
    fun lettersPageSymKeyTapStaysSymModifier() {
        val listener = RecordingListener()
        val view = measuredKeyboard().apply {
            pageChoices = chooserChoices()
            this.listener = listener
        }
        val (x, y) = centerOfLabel(view, "SYM")
        view.dispatchTouchEvent(motion(MotionEvent.ACTION_DOWN, x, y, 0L))
        view.dispatchTouchEvent(motion(MotionEvent.ACTION_UP, x, y, 20L))
        assertEquals(listOf(KeyEvent.KEYCODE_SYM), listener.modifierDownKeyCodes)
        assertEquals(listOf(KeyEvent.KEYCODE_SYM), listener.modifierUpKeyCodes)
    }

    private fun chooserChoices() = listOf(
        SoftwareKeyboardPageChoices.Choice(SoftwareKeyboardPageChoices.LETTERS, "ABC"),
        SoftwareKeyboardPageChoices.Choice(SoftwareKeyboardPageChoices.NUMBER, "123"),
        SoftwareKeyboardPageChoices.Choice(SoftwareKeyboardPageChoices.PHONE, "+*#"),
        SoftwareKeyboardPageChoices.Choice(SoftwareKeyboardPageChoices.pageId(2), "#+=")
    )

    @Test
    fun phonePlusHoldWithoutMovementCommitsTheHighlightedAlternative() {
        val listener = RecordingListener()
        val view = measuredKeyboard().apply {
            keypad = SoftwareKeypad.PHONE
            longPressTimeoutMs = 50L
            this.listener = listener
        }
        val rect = field<RectF>(keyForLabel(view, "+"), "visualRect")
        val x = rect.centerX()
        val y = rect.top + 1f
        view.dispatchTouchEvent(motion(MotionEvent.ACTION_DOWN, x, y, 0L))
        Shadows.shadowOf(Looper.getMainLooper()).idleFor(60, TimeUnit.MILLISECONDS)
        val panel = field<Any>(view, "moreKeysPanelState")
        assertEquals(0, field<Int>(panel, "selectedIndex"))
        view.dispatchTouchEvent(motion(MotionEvent.ACTION_UP, x, y, 70L))
        assertEquals(listOf("-"), listener.texts)
    }

    @Test
    fun phonePlusSlideCommitsTheLastHighlightedAlternativeOnRelease() {
        val listener = RecordingListener()
        val view = measuredKeyboard().apply {
            keypad = SoftwareKeypad.PHONE
            longPressTimeoutMs = 50L
            this.listener = listener
        }
        val (x, y) = centerOfLabel(view, "+")
        view.dispatchTouchEvent(motion(MotionEvent.ACTION_DOWN, x, y, 0L))
        Shadows.shadowOf(Looper.getMainLooper()).idleFor(60, TimeUnit.MILLISECONDS)
        val panel = field<Any>(view, "moreKeysPanelState")
        val rect = field<RectF>(panel, "popupRectInView")
        val padding = field<Float>(panel, "padding")
        val targetX = rect.left + padding + field<Float>(panel, "keyWidth") * 1.5f
        view.dispatchTouchEvent(motion(MotionEvent.ACTION_MOVE, targetX, rect.centerY(), 65L))
        assertEquals(1, field<Int>(panel, "selectedIndex"))
        view.dispatchTouchEvent(motion(MotionEvent.ACTION_UP, rect.right - padding, rect.centerY(), 70L))
        assertEquals(listOf("("), listener.texts)
    }

    private fun measuredKeyboard(width: Int = 1000): AospKeyboardView {
        val context = RuntimeEnvironment.getApplication()
        val parent = FrameLayout(context)
        val view = AospKeyboardView(context)
        parent.addView(view, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        parent.measure(
            View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(240, View.MeasureSpec.EXACTLY)
        )
        parent.layout(0, 0, width, 240)
        view.measure(
            View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(240, View.MeasureSpec.EXACTLY)
        )
        view.layout(0, 0, width, 240)
        return view
    }

    private fun accessibilityVirtualId(view: AospKeyboardView, resourceName: String): Int =
        requireNotNull(view.accessibilityVirtualIdForResourceName(resourceName))

    private fun accessibilitySnapshot(view: AospKeyboardView, resourceName: String) =
        requireNotNull(view.accessibilitySnapshotForResourceName(resourceName))

    private fun motion(action: Int, x: Float, y: Float, offsetMs: Long): MotionEvent =
        MotionEvent.obtain(0L, offsetMs, action, x, y, 0)

    private fun multiPointerMotion(
        actionMasked: Int,
        actionIndex: Int,
        coordinates: List<Pair<Float, Float>>,
        offsetMs: Long
    ): MotionEvent {
        val properties = coordinates.indices.map { index ->
            PointerProperties().apply {
                id = index
                toolType = MotionEvent.TOOL_TYPE_FINGER
            }
        }.toTypedArray()
        val coords = coordinates.map { (x, y) ->
            PointerCoords().apply {
                this.x = x
                this.y = y
                pressure = 1f
                size = 1f
            }
        }.toTypedArray()
        val action = actionMasked or (actionIndex shl MotionEvent.ACTION_POINTER_INDEX_SHIFT)
        return MotionEvent.obtain(
            0L,
            offsetMs,
            action,
            coordinates.size,
            properties,
            coords,
            0,
            0,
            1f,
            1f,
            0,
            0,
            0,
            0
        )
    }

    private fun labels(view: AospKeyboardView): List<String> = keys(view).map { key ->
        field<Any>(key, "spec").let { spec -> field<String>(spec, "label") }
    }

    private fun centerOfLabel(view: AospKeyboardView, label: String): Pair<Float, Float> {
        val hitRect = field<RectF>(keyForLabel(view, label), "hitRect")
        return hitRect.centerX() to hitRect.centerY()
    }

    private fun leftOfLabel(view: AospKeyboardView, label: String): Float =
        field<RectF>(keyForLabel(view, label), "hitRect").left

    private fun keyForLabel(view: AospKeyboardView, label: String): Any = keys(view).first { key ->
        val spec = field<Any>(key, "spec")
        field<String>(spec, "label") == label
    }

    private fun keys(view: AospKeyboardView): List<Any> = field(view, "keys")

    private fun drawnTexts(view: AospKeyboardView): List<String> {
        val texts = mutableListOf<String>()
        view.draw(object : android.graphics.Canvas(android.graphics.Bitmap.createBitmap(1000, 240, android.graphics.Bitmap.Config.ARGB_8888)) {
            override fun drawText(text: String, x: Float, y: Float, paint: android.graphics.Paint) {
                texts += text
            }
        })
        return texts
    }

    private fun displayHint(view: AospKeyboardView, key: Any): String {
        val method = AospKeyboardView::class.java.getDeclaredMethod("displayHint", key.javaClass)
        method.isAccessible = true
        return method.invoke(view, key) as String
    }

    private fun symPageLabel(view: AospKeyboardView, key: Any): String? {
        val method = AospKeyboardView::class.java.getDeclaredMethod("symPageLabelFor", key.javaClass)
        method.isAccessible = true
        return method.invoke(view, key) as String?
    }

    private fun previewLabel(view: AospKeyboardView, key: Any): String? {
        val method = AospKeyboardView::class.java.getDeclaredMethod("previewLabelFor", key.javaClass)
        method.isAccessible = true
        return method.invoke(view, key) as String?
    }

    @Suppress("UNCHECKED_CAST")
    private fun <T> field(target: Any, name: String): T {
        val declaredField = target.javaClass.getDeclaredField(name)
        declaredField.isAccessible = true
        return declaredField.get(target) as T
    }
}
