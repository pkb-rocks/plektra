package rocks.pkb.plektra.inputmethod

import android.content.Context
import android.os.Binder
import android.text.InputType
import android.view.KeyEvent
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.ExtractedText
import android.view.inputmethod.InputConnection
import android.view.inputmethod.InputMethodInfo
import android.view.inputmethod.InputMethodManager
import android.view.inputmethod.InputMethodSubtype
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ServiceController
import org.robolectric.annotation.Config
import kotlinx.coroutines.Job
import kotlinx.coroutines.runBlocking
import rocks.pkb.plektra.AutoCorrectionSubstitutionStore
import rocks.pkb.plektra.SettingsManager
import rocks.pkb.plektra.core.AutoSpaceTracker
import rocks.pkb.plektra.core.InputContextState
import rocks.pkb.plektra.core.suggestions.DictionaryRepository
import rocks.pkb.plektra.core.suggestions.SuggestionController
import java.lang.reflect.Proxy

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class TextReplacementActiveLanguageServiceTest {

    private lateinit var context: Context
    private lateinit var serviceController: ServiceController<PhysicalKeyboardInputMethodService>
    private lateinit var service: PhysicalKeyboardInputMethodService
    private lateinit var imm: InputMethodManager
    private lateinit var editor: BufferInputConnection
    private lateinit var inputConnection: InputConnection
    private var eventTime = 1_000L

    @Before
    fun setUp() {
        context = RuntimeEnvironment.getApplication()
        SettingsManager.getPreferences(context).edit().clear().commit()
        DeviceSpecific.clearTestOverrides()
        AutoSpaceTracker.clear()
        AutoCorrector.acceptLastCorrection()
        AutoCorrector.clearRejectedWords()

        SettingsManager.setAutoCapitalizeFirstLetter(context, false)
        SettingsManager.setAutoCapitalizeAfterPeriod(context, false)
        SettingsManager.setAutoCorrectEnabled(context, true)
        SettingsManager.setKeyboardLayoutAutoByLocale(context, false)
        SettingsManager.setKeyboardLayout(context, "qwertz")
        SettingsManager.setKeyboardLayoutList(context, listOf("qwertz"))
        SettingsManager.setToastOnLayoutSwitchEnabled(context, false)

        imm = context.getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
        val shadowImm = shadowOf(imm)
        shadowImm.setInputMethodInfoList(
            listOf(
                InputMethodInfo(
                    context.packageName,
                    PhysicalKeyboardInputMethodService::class.java.name,
                    "Plektra",
                    null
                )
            )
        )
        val germanSubtype = subtype("de_DE", "qwertz")
        shadowImm.setCurrentInputMethodSubtype(germanSubtype)

        serviceController = Robolectric.buildService(PhysicalKeyboardInputMethodService::class.java).create()
        service = serviceController.get()
        service.window.window?.let { window ->
            window.attributes = window.attributes.apply { token = Binder() }
        }

        editor = BufferInputConnection()
        inputConnection = editor.asProxy()
        val editorInfo = EditorInfo().apply {
            inputType = InputType.TYPE_CLASS_TEXT
            packageName = "rocks.pkb.plektra.test"
        }
        setField("mInputConnection", inputConnection)
        setField("mStartedInputConnection", inputConnection)
        setField("mInputEditorInfo", editorInfo)
        setField("isInputViewActive", true)
        setField("inputContextState", InputContextState.fromEditorInfo(editorInfo))
    }

    @After
    fun tearDown() {
        try {
            if (::serviceController.isInitialized) {
                serviceController.destroy()
            }
        } finally {
            DeviceSpecific.clearTestOverrides()
            AutoSpaceTracker.clear()
            AutoCorrector.acceptLastCorrection()
            AutoCorrector.clearRejectedWords()
        }
    }

    @Test
    fun hardwareKeysGermanActive_imPlusSpaceStaysImWithDefaultEnglishSystemLocale() {
        AutoCorrector.loadCorrections(context.assets, context)

        pressHardwareKey(KeyEvent.KEYCODE_I)
        pressHardwareKey(KeyEvent.KEYCODE_M)
        pressHardwareKey(KeyEvent.KEYCODE_SPACE)

        assertEquals("im ", editor.text)
    }

    @Test
    fun hardwareKeysGermanActive_imPlusSpaceStaysImEvenWhenEnglishEnabledInSettings() {
        SettingsManager.setAutoCorrectEnabledLanguages(context, setOf("de", "en", "x-plektra"))
        AutoCorrector.loadCorrections(context.assets, context)

        val suggestionController = getField<SuggestionController>(service, "suggestionController")
        val primaryRepository = getField<DictionaryRepository>(suggestionController, "dictionaryRepository")
        runBlocking {
            getField<Job?>(suggestionController, "currentLoadJob")?.join()
            primaryRepository.loadIfNeeded()
        }
        assertTrue(primaryRepository.isReady)

        pressHardwareKey(KeyEvent.KEYCODE_I)
        pressHardwareKey(KeyEvent.KEYCODE_M)
        pressHardwareKey(KeyEvent.KEYCODE_SPACE)

        assertEquals("im ", editor.text)

        pressHardwareKey(KeyEvent.KEYCODE_D)
        pressHardwareKey(KeyEvent.KEYCODE_O)
        pressHardwareKey(KeyEvent.KEYCODE_N)
        pressHardwareKey(KeyEvent.KEYCODE_T)
        pressHardwareKey(KeyEvent.KEYCODE_SPACE)

        assertEquals("im don't ", editor.text)
    }

    @Test
    fun hardwareKeysEnglishActive_imPlusSpaceStillReplacesWithImContraction() {
        val englishSubtype = subtype("en_US", "qwerty")
        shadowOf(imm).setCurrentInputMethodSubtype(englishSubtype)
        invokeSubtypeChanged(englishSubtype)
        SettingsManager.setAutoCorrectEnabledLanguages(context, setOf("en", "x-plektra"))
        AutoCorrector.loadCorrections(context.assets, context)

        pressHardwareKey(KeyEvent.KEYCODE_I)
        pressHardwareKey(KeyEvent.KEYCODE_M)
        pressHardwareKey(KeyEvent.KEYCODE_SPACE)

        assertEquals("I'm ", editor.text)
    }

    @Test
    fun hardwareKeysGermanActive_userDefinedSubstitutionStillApplies() {
        assertFalse(SettingsManager.hasExplicitAutoCorrectEnabledLanguages(context))

        AutoCorrectionSubstitutionStore.addCustomSubstitution(
            context = context,
            languageCode = "de",
            trigger = "mfg",
            replacement = "Mit freundlichen Grüßen"
        )

        assertFalse(SettingsManager.hasExplicitAutoCorrectEnabledLanguages(context))

        pressHardwareKey(KeyEvent.KEYCODE_M)
        pressHardwareKey(KeyEvent.KEYCODE_F)
        pressHardwareKey(KeyEvent.KEYCODE_G)
        pressHardwareKey(KeyEvent.KEYCODE_SPACE)

        assertEquals("Mit freundlichen Grüßen ", editor.text)

        // Switching to Italian must still apply Italian bundled replacements when no explicit list existed.
        val italianSubtype = subtype("it_IT", "qwerty")
        shadowOf(imm).setCurrentInputMethodSubtype(italianSubtype)
        invokeSubtypeChanged(italianSubtype)

        pressHardwareKey(KeyEvent.KEYCODE_P)
        pressHardwareKey(KeyEvent.KEYCODE_E)
        pressHardwareKey(KeyEvent.KEYCODE_R)
        pressHardwareKey(KeyEvent.KEYCODE_C)
        pressHardwareKey(KeyEvent.KEYCODE_H)
        pressHardwareKey(KeyEvent.KEYCODE_E)
        pressHardwareKey(KeyEvent.KEYCODE_SPACE)

        assertEquals("Mit freundlichen Grüßen perché ", editor.text)
    }

    @Test
    fun hardwareKeysGermanAndEnglishWithRealLoadedGermanDictionary_protectsImAndAllowsEnglishContraction() {
        SettingsManager.setAutoCorrectEnabledLanguages(context, setOf("de", "en", "x-plektra"))
        SettingsManager.setAdditionalSuggestionLocalesForInputStyle(context, "de_DE", "qwertz", listOf("en"))
        AutoCorrector.loadCorrections(context.assets, context)

        val suggestionController = getField<SuggestionController>(service, "suggestionController")
        val primaryRepository = getField<DictionaryRepository>(suggestionController, "dictionaryRepository")
        runBlocking {
            getField<Job?>(suggestionController, "currentLoadJob")?.join()
            primaryRepository.loadIfNeeded()
        }
        assertTrue("Real German dictionary must be loaded", primaryRepository.isReady)
        assertTrue(
            "Real German dictionary must contain exact word 'im'",
            primaryRepository.getExactWordFrequency("im") > 0
        )
        assertEquals(
            "Real German dictionary must not contain exact word 'dont'",
            0,
            primaryRepository.getExactWordFrequency("dont")
        )

        pressHardwareKey(KeyEvent.KEYCODE_I)
        pressHardwareKey(KeyEvent.KEYCODE_M)
        pressHardwareKey(KeyEvent.KEYCODE_SPACE)

        assertEquals("im ", editor.text)

        pressHardwareKey(KeyEvent.KEYCODE_D)
        pressHardwareKey(KeyEvent.KEYCODE_O)
        pressHardwareKey(KeyEvent.KEYCODE_N)
        pressHardwareKey(KeyEvent.KEYCODE_T)
        pressHardwareKey(KeyEvent.KEYCODE_SPACE)

        assertEquals("im don't ", editor.text)
    }

    private fun subtype(locale: String, layout: String): InputMethodSubtype =
        InputMethodSubtype.InputMethodSubtypeBuilder()
            .setSubtypeLocale(locale)
            .setSubtypeMode("keyboard")
            .setSubtypeExtraValue("KeyboardLayoutSet=$layout")
            .build()

    private fun pressHardwareKey(keyCode: Int) {
        val downTime = eventTime
        val down = KeyEvent(downTime, downTime, KeyEvent.ACTION_DOWN, keyCode, 0)
        val up = KeyEvent(downTime, downTime + 20L, KeyEvent.ACTION_UP, keyCode, 0)
        eventTime += 60L
        service.onKeyDown(keyCode, down)
        service.onKeyUp(keyCode, up)
    }

    private fun invokeSubtypeChanged(newSubtype: InputMethodSubtype) {
        val method = PhysicalKeyboardInputMethodService::class.java.getDeclaredMethod(
            "onCurrentInputMethodSubtypeChanged",
            InputMethodSubtype::class.java
        )
        method.isAccessible = true
        method.invoke(service, newSubtype)
    }

    @Suppress("UNCHECKED_CAST")
    private fun <T> getField(target: Any, name: String): T {
        var cls: Class<*>? = target.javaClass
        while (cls != null) {
            try {
                return cls.getDeclaredField(name).apply { isAccessible = true }.get(target) as T
            } catch (_: NoSuchFieldException) {
                cls = cls.superclass
            }
        }
        error("Field not found: $name on ${target.javaClass.name}")
    }

    private fun setField(name: String, value: Any?) {
        var cls: Class<*>? = service.javaClass
        while (cls != null) {
            try {
                cls.getDeclaredField(name).apply { isAccessible = true }.set(service, value)
                return
            } catch (_: NoSuchFieldException) {
                cls = cls.superclass
            }
        }
        error("Field not found: $name")
    }

    private class BufferInputConnection {
        private val buffer = StringBuilder()

        val text: String
            get() = buffer.toString()

        fun asProxy(): InputConnection {
            return Proxy.newProxyInstance(
                InputConnection::class.java.classLoader,
                arrayOf(InputConnection::class.java)
            ) { _, method, args ->
                when (method.name) {
                    "commitText" -> {
                        val committed = args?.getOrNull(0)?.toString().orEmpty()
                        buffer.append(committed)
                        true
                    }
                    "deleteSurroundingText" -> {
                        val before = (args?.getOrNull(0) as? Int) ?: 0
                        if (before > 0 && buffer.isNotEmpty()) {
                            val start = (buffer.length - before).coerceAtLeast(0)
                            buffer.delete(start, buffer.length)
                        }
                        true
                    }
                    "getTextBeforeCursor" -> {
                        val count = (args?.getOrNull(0) as? Int) ?: buffer.length
                        buffer.takeLast(count)
                    }
                    "getTextAfterCursor" -> ""
                    "getExtractedText" -> ExtractedText().apply {
                        text = buffer.toString()
                        startOffset = 0
                        selectionStart = buffer.length
                        selectionEnd = buffer.length
                    }
                    "sendKeyEvent" -> {
                        val event = args?.getOrNull(0) as? KeyEvent
                        if (event?.action == KeyEvent.ACTION_DOWN && event.keyCode == KeyEvent.KEYCODE_SPACE) {
                            buffer.append(' ')
                        }
                        true
                    }
                    "beginBatchEdit", "endBatchEdit", "finishComposingText" -> true
                    else -> when (method.returnType) {
                        Boolean::class.javaPrimitiveType -> false
                        Int::class.javaPrimitiveType -> 0
                        else -> null
                    }
                }
            } as InputConnection
        }
    }
}
