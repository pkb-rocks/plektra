package rocks.pkb.plektra.inputmethod

import android.os.Handler
import android.os.Looper
import android.view.KeyEvent
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection
import android.view.inputmethod.InputConnectionWrapper
import android.widget.EditText
import rocks.pkb.plektra.data.layout.LayoutMapping
import rocks.pkb.plektra.data.layout.TapMapping
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.RuntimeEnvironment
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class MultiTapControllerTest {

    private lateinit var controller: MultiTapController
    private lateinit var recorder: RecordingInputConnection
    private lateinit var inputConnection: InputConnection

    private val multiTapMapping = LayoutMapping(
        lowercase = "a",
        uppercase = "A",
        multiTapEnabled = true,
        taps = listOf(
            TapMapping(lowercase = "a", uppercase = "A"),
            TapMapping(lowercase = "ä", uppercase = "Ä")
        )
    )

    @Before
    fun setUp() {
        controller = MultiTapController(
            handler = Handler(Looper.getMainLooper()),
            timeoutMs = 400L
        )
        recorder = RecordingInputConnection()
        inputConnection = recorder
    }

    @Test
    fun `first tap commits first variant and starts cycle`() {
        val result = controller.handleTap(
            keyCode = KeyEvent.KEYCODE_A,
            mapping = multiTapMapping,
            useUppercase = false,
            inputConnection = inputConnection
        )

        assertTrue(result.handled)
        assertEquals("a", result.committedText)
        assertFalse(result.replacedInWindow)
        assertEquals(listOf("a"), recorder.committedTexts)
        assertTrue(controller.state.active)
        assertEquals(KeyEvent.KEYCODE_A, controller.state.lastKeyCode)
        assertEquals(0, controller.state.tapIndex)
    }

    @Test
    @Config(sdk = [29, 33])
    fun `second tap within timeout replaces previous character and cycles variant`() {
        controller.handleTap(
            keyCode = KeyEvent.KEYCODE_A,
            mapping = multiTapMapping,
            useUppercase = false,
            inputConnection = inputConnection
        )

        val result = controller.handleTap(
            keyCode = KeyEvent.KEYCODE_A,
            mapping = multiTapMapping,
            useUppercase = false,
            inputConnection = inputConnection
        )

        assertTrue(result.handled)
        assertEquals("ä", result.committedText)
        assertTrue(result.replacedInWindow)
        assertEquals(0, recorder.deleteSurroundingTextCalls)
        assertEquals("ä", recorder.field.text.toString())
        assertEquals(listOf(0 to 1), recorder.regions)
        assertEquals(listOf("a", "ä"), recorder.committedTexts)
        assertEquals(1, controller.state.tapIndex)
    }

    @Test
    fun `tap after timeout starts new cycle instead of replacing`() {
        controller.handleTap(
            keyCode = KeyEvent.KEYCODE_A,
            mapping = multiTapMapping,
            useUppercase = false,
            inputConnection = inputConnection
        )

        shadowOf(Looper.getMainLooper()).idleFor(450, TimeUnit.MILLISECONDS)

        val result = controller.handleTap(
            keyCode = KeyEvent.KEYCODE_A,
            mapping = multiTapMapping,
            useUppercase = false,
            inputConnection = inputConnection
        )

        assertTrue(result.handled)
        assertEquals("a", result.committedText)
        assertFalse(result.replacedInWindow)
        assertEquals(0, recorder.deleteSurroundingTextCalls)
        assertEquals(listOf("a", "a"), recorder.committedTexts)
        assertEquals(0, controller.state.tapIndex)
    }

    @Test
    fun `non multitap mapping is ignored`() {
        val plainMapping = LayoutMapping(lowercase = "x", uppercase = "X")

        val result = controller.handleTap(
            keyCode = KeyEvent.KEYCODE_X,
            mapping = plainMapping,
            useUppercase = false,
            inputConnection = inputConnection
        )

        assertFalse(result.handled)
        assertEquals(null, result.committedText)
        assertFalse(controller.state.active)
        assertTrue(recorder.committedTexts.isEmpty())
    }

    private fun tap() = controller.handleTap(KeyEvent.KEYCODE_A, multiTapMapping, false, inputConnection)

    @Test
    @Config(sdk = [29, 33])
    fun replacingSelectedTextThenPickingVariationRetainsThePrefix() {
        recorder.commitText("Tx", 1)
        recorder.field.setSelection(1, 2)
        assertEquals("a", tap().committedText)
        assertEquals("Ta", recorder.field.text.toString())
        VariationButtonHandler.createVariationClickListener(
            "ä", recorder, recorder.field.context
        ).onClick(recorder.field)
        assertEquals("Tä", recorder.field.text.toString())
    }

    @Test
    @Config(sdk = [29, 33])
    fun pickingVariationAfterSelectionReplacementOnlyReportsAnAcceptedCommit() {
        for (reject in listOf(true, false)) {
            recorder = RecordingInputConnection()
            inputConnection = recorder
            recorder.commitText("Tx", 1)
            recorder.field.setSelection(1, 2)
            assertEquals("a", tap().committedText)
            assertEquals("Ta", recorder.field.text.toString())
            assertTrue(controller.state.active)
            recorder.rejectCommit = reject
            val events = mutableListOf<String>()
            val listener = object : VariationButtonHandler.OnVariationSelectedListener {
                override fun beforeVariationEdit() {
                    assertEquals("Ta", recorder.field.text.toString())
                    events.add("before")
                    controller.finalizeCycle()
                }

                override fun onVariationSelected(variation: String) {
                    assertEquals("Tä", recorder.field.text.toString())
                    events.add(variation)
                }
            }
            VariationButtonHandler.createVariationClickListener(
                "ä", recorder, recorder.field.context, listener
            ).onClick(recorder.field)
            assertFalse(controller.state.active)
            assertEquals(if (reject) listOf("before") else listOf("before", "ä"), events)
            assertEquals(listOf(1 to 2), recorder.regions)
            assertEquals(0, recorder.deleteSurroundingTextCalls)
            assertEquals(0, recorder.batchDepth)
            val expected = if (reject) "Ta" else "Tä"
            assertEquals(expected, recorder.field.text.toString())
            recorder.rejectCommit = false
            recorder.commitText("!", 1)
            assertEquals("$expected!", recorder.field.text.toString())
        }
    }

    @Test
    fun pickingVariationWithoutPositionsAfterFinalizingCompositionPreservesTheLetter() {
        inputConnection = object : InputConnectionWrapper(recorder, false) {
            override fun getSurroundingText(beforeLength: Int, afterLength: Int, flags: Int) = null
            override fun getExtractedText(request: android.view.inputmethod.ExtractedTextRequest?, flags: Int) = null
        }
        recorder.commitText("Tx", 1)
        recorder.field.setSelection(1, 2)
        assertEquals("a", tap().committedText)
        assertEquals("Ta", recorder.field.text.toString())
        assertTrue(controller.state.active)
        val listener = object : VariationButtonHandler.OnVariationSelectedListener {
            override fun beforeVariationEdit() = controller.finalizeCycle()
            override fun onVariationSelected(variation: String) = error("No verified replacement")
        }
        VariationButtonHandler.createVariationClickListener(
            "ä", inputConnection, recorder.field.context, listener
        ).onClick(recorder.field)
        assertFalse(controller.state.active)
        assertEquals("Ta", recorder.field.text.toString())
        assertEquals(0, recorder.deleteSurroundingTextCalls)
        recorder.commitText("!", 1)
        assertEquals("Ta!", recorder.field.text.toString())
    }

    @Test
    fun secondTapCyclesAtStartOfReversedSelection() {
        recorder.commitText("Tex!", 1)
        recorder.field.setSelection(3, 1)
        tap()
        assertTrue(tap().replacedInWindow)
        assertEquals(listOf(1 to 2), recorder.regions)
        assertEquals("Tä!", recorder.field.text.toString())
    }

    @Test
    fun rejectedInitialTapDoesNotAdoptAnExistingMatchingSuffix() {
        recorder.commitText("Testa", 1)
        recorder.rejectCommit = true
        val rejected = tap()
        assertTrue(rejected.handled)
        assertEquals(null, rejected.committedText)
        assertFalse(controller.state.active)
        recorder.rejectCommit = false
        assertEquals("a", tap().committedText)
        assertEquals("Testaa", recorder.field.text.toString())
        assertTrue(recorder.regions.isEmpty())
        assertEquals(0, recorder.deleteSurroundingTextCalls)
    }

    @Test
    fun rejectedVariantLeavesTheFirstTapAndReleasesTheComposingRegion() {
        for (refuseRegion in listOf(false, true)) {
            recorder = RecordingInputConnection()
            inputConnection = recorder
            recorder.commitText("Test", 1)
            tap()
            recorder.rejectRegion = refuseRegion
            recorder.rejectCommit = !refuseRegion
            val rejected = tap()
            assertTrue(rejected.handled)
            assertFalse(rejected.replacedInWindow)
            assertEquals(null, rejected.committedText)
            assertFalse(controller.state.active)
            assertEquals("Testa", recorder.field.text.toString())
            assertEquals(0, recorder.batchDepth)
            assertEquals(0, recorder.deleteSurroundingTextCalls)
            recorder.rejectCommit = false
            recorder.commitText("!", 1)
            assertEquals("Testa!", recorder.field.text.toString())
        }
    }

    @Test
    fun movingToAnotherIdenticalLetterOrChangingTheSuffixStartsANewCycle() {
        recorder.commitText("a ", 1)
        tap()
        recorder.field.setSelection(1)
        assertFalse(tap().replacedInWindow)
        assertEquals("aa a", recorder.field.text.toString())
        recorder.field.setText("a☕ a")
        recorder.field.setSelection(2)
        assertFalse(tap().replacedInWindow)
        assertEquals("a☕a a", recorder.field.text.toString())
        assertEquals(0, recorder.deleteSurroundingTextCalls)
    }

    @Test
    fun unreadableEditorCanCycleButRejectingAComposingUpdateKeepsItsText() {
        inputConnection = object : InputConnectionWrapper(recorder, false) {
            override fun getSurroundingText(beforeLength: Int, afterLength: Int, flags: Int) = null
            override fun getExtractedText(request: android.view.inputmethod.ExtractedTextRequest?, flags: Int) = null
            override fun getTextBeforeCursor(n: Int, flags: Int) = null
            override fun setComposingText(text: CharSequence?, newCursorPosition: Int): Boolean =
                !recorder.rejectCommit && super.setComposingText(text, newCursorPosition)
        }
        recorder.commitText("Test", 1)
        tap()
        assertTrue(tap().replacedInWindow)
        assertEquals("Testä", recorder.field.text.toString())
        recorder.rejectCommit = true
        assertEquals(null, tap().committedText)
        assertFalse(controller.state.active)
        recorder.rejectCommit = false
        recorder.commitText("!", 1)
        assertEquals("Testä!", recorder.field.text.toString())
        assertEquals(0, recorder.deleteSurroundingTextCalls)
    }

    private class RecordingInputConnection(
        val field: EditText = EditText(RuntimeEnvironment.getApplication())
    ) : InputConnectionWrapper(checkNotNull(field.onCreateInputConnection(EditorInfo())), false) {
        val committedTexts = mutableListOf<String>()
        val regions = mutableListOf<Pair<Int, Int>>()
        var deleteSurroundingTextCalls = 0
        var rejectCommit = false
        var rejectRegion = false
        var batchDepth = 0

        override fun commitText(text: CharSequence?, newCursorPosition: Int): Boolean {
            if (rejectCommit) return false
            committedTexts.add(text.toString())
            return super.commitText(text, newCursorPosition)
        }

        override fun setComposingRegion(start: Int, end: Int): Boolean {
            regions.add(start to end)
            return !rejectRegion && super.setComposingRegion(start, end)
        }

        override fun deleteSurroundingText(beforeLength: Int, afterLength: Int): Boolean {
            deleteSurroundingTextCalls++
            return super.deleteSurroundingText(beforeLength, afterLength)
        }

        override fun beginBatchEdit(): Boolean {
            batchDepth++
            return super.beginBatchEdit()
        }

        override fun endBatchEdit(): Boolean {
            batchDepth--
            return super.endBatchEdit()
        }
    }
}
