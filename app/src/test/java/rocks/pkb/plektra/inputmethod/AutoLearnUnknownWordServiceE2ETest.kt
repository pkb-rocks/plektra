package rocks.pkb.plektra.inputmethod

import android.content.Context
import android.os.Binder
import android.os.Looper
import android.text.InputType
import android.view.KeyEvent
import android.view.View
import android.view.inputmethod.BaseInputConnection
import android.view.inputmethod.EditorInfo
import java.time.Duration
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
import rocks.pkb.plektra.SettingsManager
import rocks.pkb.plektra.core.InputContextState
import rocks.pkb.plektra.core.suggestions.DictionaryRepository
import rocks.pkb.plektra.core.suggestions.SuggestionController
import rocks.pkb.plektra.core.suggestions.UnknownWordLearningStorage
import rocks.pkb.plektra.core.suggestions.UserDictionaryStore
import rocks.pkb.plektra.core.suggestions.UnknownWordStore

/** Hardware keys through the real service, dictionary and storage: an unknown word typed three times. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class AutoLearnUnknownWordServiceE2ETest {

    private lateinit var context: Context
    private lateinit var serviceController: ServiceController<PhysicalKeyboardInputMethodService>
    private lateinit var service: PhysicalKeyboardInputMethodService
    private lateinit var editor: EditorBuffer
    private var eventTime = 1_000L

    @Before
    fun setUp() {
        context = RuntimeEnvironment.getApplication()
        // Removing a leftover word blocks it; the cleared preferences drop that block again.
        forgetWord()
        SettingsManager.getPreferences(context).edit().clear().commit()
        DeviceSpecific.clearTestOverrides()
        SettingsManager.setExperimentalSuggestionsEnabled(context, true)
        SettingsManager.setSuggestionsEnabled(context, true)

        serviceController = Robolectric.buildService(PhysicalKeyboardInputMethodService::class.java).create()
        service = serviceController.get()
        editor = EditorBuffer(context)
        val info = EditorInfo().apply {
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE
            packageName = "plektra.test"
        }
        field("mInputConnection", editor)
        field("mStartedInputConnection", editor)
        field("mInputEditorInfo", info)
        field("isInputViewActive", true)
        field("inputContextState", InputContextState.fromEditorInfo(info))
        service.window.window!!.attributes = service.window.window!!.attributes.apply { token = Binder() }
        waitForDictionary()
    }

    @After
    fun tearDown() {
        settle()
        serviceController.destroy()
        forgetWord()
        DeviceSpecific.clearTestOverrides()
        SettingsManager.getPreferences(context).edit().clear().commit()
    }

    @Test
    fun unknownWordTypedThreeTimesWithSpacesBecomesAnAutoLearnedUserWord() {
        assertFalse(controller().isKnownWordInActiveDictionaries(WORD))

        typeKeys("$WORD $WORD ")
        assertFalse(learned())
        typeKeys("$WORD ")
        // The third use is confirmed once the next word starts.
        typeKeys("ok")

        assertTrue(editor.text, editor.text.lowercase().endsWith("$WORD $WORD $WORD ok"))
        assertTrue(controller().isKnownWordInActiveDictionaries(WORD))
        val entry = UserDictionaryStore().getSnapshot().single { it.word.equals(WORD, ignoreCase = true) }
        assertEquals(WORD, entry.word)
        assertTrue(entry.autoLearned)
        assertEquals(
            "the learned word reaches the stored user dictionary",
            true,
            SettingsManager.getPreferences(context).getString("user_dictionary_entries", "")?.contains("\"$WORD\"")
        )
    }

    @Test
    fun fastTypingWithoutPausesBetweenKeysStillCounts() {
        // No pause reaches the cursor debounce, so the next boundary has to confirm each use.
        typeKeys("$WORD $WORD $WORD ist ", msPerKey = 0)

        assertTrue(editor.text, editor.text.lowercase().endsWith("$WORD $WORD $WORD ist "))
        assertTrue(learned())
    }

    @Test
    fun removedAutoLearnedWordIsNotLearnedAgain() {
        typeKeys("$WORD $WORD $WORD ok ")
        assertTrue(learned())

        // Long-press delete on the suggestion removes it from the user dictionary.
        controller().dismissSuggestion(WORD, hardDeleteUserWord = true)
        settle()
        assertFalse(controller().isKnownWordInActiveDictionaries(WORD))

        typeKeys("$WORD $WORD $WORD $WORD ok")
        assertFalse(learned())
        assertFalse(controller().isKnownWordInActiveDictionaries(WORD))
    }

    @Test
    fun keyboardStartDeletesCountsLeftWhileLearningWasOff() {
        val store = UnknownWordStore.shared(context)
        store.recordUnknownWord("it-IT", WORD, WORD, false)
        // Written without the setter, e.g. by Android restoring the preferences.
        SettingsManager.getPreferences(context).edit()
            .putBoolean(SettingsManager.KEY_SUGGESTIONS_PERSONALIZATION_ENABLED, false)
            .commit()

        val second = Robolectric.buildService(PhysicalKeyboardInputMethodService::class.java).create()
        try {
            settle()
            assertEquals(null, store.unknownWordCount("it-IT", WORD))
        } finally {
            second.destroy()
        }
    }

    @Test
    fun noPersonalizedLearningEditorNeverLearns() {
        val info = EditorInfo().apply {
            inputType = InputType.TYPE_CLASS_TEXT
            imeOptions = EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING
            packageName = "plektra.test"
        }
        field("mInputEditorInfo", info)
        field("inputContextState", InputContextState.fromEditorInfo(info))

        typeKeys("$WORD $WORD $WORD $WORD ok")

        assertFalse(learned())
    }

    private fun learned(): Boolean {
        settle()
        return UserDictionaryStore().getSnapshot().any { it.word.equals(WORD, ignoreCase = true) }
    }

    private fun controller(): SuggestionController =
        PhysicalKeyboardInputMethodService::class.java.getDeclaredField("suggestionController")
            .apply { isAccessible = true }
            .get(service) as SuggestionController

    /**
     * Types like a hardware keyboard, [msPerKey] apart; the cursor debounce is 120 ms. With 0 no
     * time passes between keys: idleFor runs the service's delayed tasks, whose clock steps let the
     * debounce fire even for short intervals, so a burst faster than the debounce needs 0.
     */
    private fun typeKeys(text: String, msPerKey: Long = 150) {
        text.forEach { ch ->
            val keyCode = when (ch) {
                ' ' -> KeyEvent.KEYCODE_SPACE
                in 'a'..'z' -> KeyEvent.KEYCODE_A + (ch - 'a')
                else -> error("No key for '$ch'")
            }
            val down = KeyEvent(eventTime, eventTime, KeyEvent.ACTION_DOWN, keyCode, 0)
            val up = KeyEvent(eventTime, eventTime + 30, KeyEvent.ACTION_UP, keyCode, 0)
            eventTime += if (msPerKey > 0) msPerKey else 60
            val cursorBefore = editor.text.length
            if (!service.onKeyDown(keyCode, down)) editor.commitText(ch.toString(), 1)
            service.onKeyUp(keyCode, up)
            // The editor reports each change of its cursor, as a real text field does.
            val cursorAfter = editor.text.length
            if (cursorAfter != cursorBefore) {
                service.onUpdateSelection(cursorBefore, cursorBefore, cursorAfter, cursorAfter, -1, -1)
            }
            if (msPerKey > 0) shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(msPerKey))
            else shadowOf(Looper.getMainLooper()).idle()
        }
        settle()
    }

    private fun settle() {
        repeat(3) {
            UnknownWordLearningStorage.flushForTests()
            shadowOf(Looper.getMainLooper()).idle()
        }
    }

    private fun waitForDictionary() {
        repeat(200) {
            shadowOf(Looper.getMainLooper()).idle()
            controller().isKnownWordInActiveDictionaries(WORD) // schedules the load
            if (primaryDictionary().isReady) return
            Thread.sleep(25)
        }
        error("Dictionary did not load")
    }

    private fun primaryDictionary(): DictionaryRepository =
        SuggestionController::class.java.getDeclaredField("dictionaryRepository")
            .apply { isAccessible = true }
            .get(controller()) as DictionaryRepository

    private fun forgetWord() {
        val userWords = UserDictionaryStore()
        userWords.loadUserEntries(context)
        userWords.getSnapshot().filter { it.word.equals(WORD, ignoreCase = true) }
            .forEach { userWords.removeWord(context, it.word) }
        UnknownWordLearningStorage.flushForTests()
        UnknownWordStore.shared(context).clearUnknownWordCounts()
    }

    private fun field(name: String, value: Any?) {
        var cls: Class<*>? = service.javaClass
        while (cls != null) {
            try {
                cls.getDeclaredField(name).apply { isAccessible = true }.set(service, value)
                return
            } catch (_: NoSuchFieldException) {
                cls = cls.superclass
            }
        }
        error(name)
    }

    private class EditorBuffer(context: Context) : BaseInputConnection(View(context), true) {
        private val buffer = StringBuilder()
        val text: String get() = buffer.toString()

        override fun getTextBeforeCursor(n: Int, flags: Int): CharSequence = buffer.takeLast(n)
        override fun getTextAfterCursor(n: Int, flags: Int): CharSequence = ""
        override fun getSelectedText(flags: Int): CharSequence? = null
        override fun deleteSurroundingText(beforeLength: Int, afterLength: Int): Boolean {
            buffer.setLength((buffer.length - beforeLength).coerceAtLeast(0))
            return true
        }
        override fun commitText(text: CharSequence?, newCursorPosition: Int): Boolean {
            buffer.append(text ?: "")
            return true
        }
        override fun sendKeyEvent(event: KeyEvent): Boolean {
            if (event.action == KeyEvent.ACTION_DOWN) {
                when (event.keyCode) {
                    KeyEvent.KEYCODE_DEL -> deleteSurroundingText(1, 0)
                    KeyEvent.KEYCODE_SPACE -> buffer.append(' ')
                    else -> event.unicodeChar.takeIf { it != 0 }?.let { buffer.append(it.toChar()) }
                }
            }
            return true
        }
        override fun beginBatchEdit(): Boolean = true
        override fun endBatchEdit(): Boolean = true
        override fun finishComposingText(): Boolean = true
    }

    private companion object {
        const val WORD = "zorblax"
    }
}
