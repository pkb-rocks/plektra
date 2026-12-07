package rocks.pkb.plektra.inputmethod

import android.text.InputType
import android.view.inputmethod.EditorInfo
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.android.controller.ServiceController
import org.robolectric.annotation.Config
import rocks.pkb.plektra.core.InputContextState
import rocks.pkb.plektra.inputmethod.aospkeyboard.KeyCorrection
import rocks.pkb.plektra.inputmethod.aospkeyboard.TouchTraceHub

/**
 * The IME traces input only for Plektra's own training field: the editor must belong to this
 * package and request [TouchTraceHub.TRAINING_IME_OPTION]. Key correction stays off there.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class TypingTrainingTraceGateTest {
    private lateinit var controller: ServiceController<PhysicalKeyboardInputMethodService>
    private val service get() = controller.get()

    @Before
    fun setUp() {
        controller = Robolectric.buildService(PhysicalKeyboardInputMethodService::class.java).create()
    }

    @After
    fun tearDown() {
        controller.destroy()
        TouchTraceHub.editorAllowsTrace = false
        KeyCorrection.editorAllowsCorrection = true
    }

    private fun start(packageName: String, privateImeOptions: String?) {
        service.onStartInput(EditorInfo().apply {
            inputType = InputType.TYPE_CLASS_TEXT
            this.packageName = packageName
            this.privateImeOptions = privateImeOptions
        }, false)
    }

    private val trainingOptions = "${InputContextState.LITERAL_ENTRY_IME_OPTION},${TouchTraceHub.TRAINING_IME_OPTION}"

    @Test
    fun ownTrainingFieldIsTracedWithoutKeyCorrection() {
        start(service.packageName, trainingOptions)
        assertTrue(TouchTraceHub.editorAllowsTrace)

        // Without the literal-entry option only the training request turns key correction off.
        start(service.packageName, TouchTraceHub.TRAINING_IME_OPTION)
        assertTrue(TouchTraceHub.editorAllowsTrace)
        assertFalse(KeyCorrection.editorAllowsCorrection)

        start("com.example.chat", null)
        assertTrue(KeyCorrection.editorAllowsCorrection)
    }

    @Test
    fun anotherAppRequestingTheTrainingOptionIsNotTraced() {
        start("com.example.chat", trainingOptions)

        assertFalse(TouchTraceHub.editorAllowsTrace)
    }

    @Test
    fun ownFieldWithoutTheTrainingOptionIsNotTraced() {
        start(service.packageName, null)
        assertFalse(TouchTraceHub.editorAllowsTrace)

        start(service.packageName, "rocks.pkb.plektra.typing_training_extra")
        assertFalse(TouchTraceHub.editorAllowsTrace)
    }

    @Test
    fun finishingTheTrainingInputStopsTracing() {
        start(service.packageName, trainingOptions)
        assertTrue(TouchTraceHub.editorAllowsTrace)

        service.onFinishInput()

        assertFalse(TouchTraceHub.editorAllowsTrace)
    }
}
