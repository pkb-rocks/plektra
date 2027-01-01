package rocks.pkb.plektra.core.suggestions

import android.content.Context
import android.os.Looper
import android.view.KeyEvent
import android.view.inputmethod.ExtractedTextRequest
import java.util.Locale
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import rocks.pkb.plektra.SettingsManager
import rocks.pkb.plektra.core.AutoSpaceTracker
import rocks.pkb.plektra.core.DeferredPunctuationSpaceTracker
import rocks.pkb.plektra.inputmethod.AutoCorrector

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class SuggestionControllerAutoLearnTest {

    private lateinit var context: Context
    private lateinit var store: UnknownWordStore
    private lateinit var ngrams: UserNGramStore
    private lateinit var repository: LearningDictionaryRepository
    private val controllers = mutableListOf<SuggestionController>()

    private var enabled = true
    private var suggestionsEnabled = true
    private var personalizationEnabled = true
    private var threshold = 3
    private var autoReplace = false
    private var locale: Locale = Locale.US

    @Before
    fun setUp() {
        context = RuntimeEnvironment.getApplication()
        SettingsManager.getPreferences(context).edit().clear().commit()
        SettingsManager.setAutoCorrectEnabledLanguages(context, setOf("en"))
        AutoCorrector.loadCorrections(context.assets, context)
        store = UnknownWordStore.shared(context).apply { clearUnknownWordCounts() }
        ngrams = UserNGramStore(context).apply { clearAll() }
        repository = LearningDictionaryRepository().apply {
            isReady = true
            addTestEntry("hello", 220)
            addTestEntry("next", 200)
            addTestEntry("the", 250)
        }
    }

    @After
    fun tearDown() {
        AutoSpaceTracker.clear()
        settle()
        controllers.forEach(SuggestionController::destroy)
        store.clearUnknownWordCounts()
        store.close()
        ngrams.clearAll()
        ngrams.close()
        SettingsManager.getPreferences(context).edit().clear().commit()
    }

    @Test
    fun wordIsLearnedAtTheThirdConfirmedUseWithTheDefaultThreshold() {
        assertEquals(3, SettingsManager.getSuggestionsAutoLearnThreshold(context))
        val controller = newController()
        val input = TextBuffer()

        input.type(controller, "zorblax zorblax ")
        input.type(controller, "n")
        assertNoLearnedWord()
        assertEquals(2, count("zorblax"))

        input.type(controller, "ext zorblax ")
        settle()
        // The third use is only held until the next word starts.
        assertNoLearnedWord()
        assertEquals("zorblax", controller.pendingUnknownWordForTests)

        input.type(controller, "n")
        assertEquals(listOf("zorblax" to true), repository.addedWords)
        assertTrue(controller.isKnownWordInActiveDictionaries("zorblax"))
        assertNull("counts are dropped once the word is learned", count("zorblax"))
    }

    @Test
    fun thresholdFiveNeedsFiveUsesAndOffNeverCounts() {
        threshold = 5
        val controller = newController()
        val input = TextBuffer()
        input.type(controller, "zorblax ".repeat(4) + "n")
        assertNoLearnedWord()
        assertEquals(4, count("zorblax"))
        input.type(controller, "ext zorblax n")
        assertEquals(listOf("zorblax" to true), repository.addedWords)

        threshold = 0
        input.type(controller, "ext quintax quintax quintax quintax n")
        assertEquals(listOf("zorblax" to true), repository.addedWords)
        assertNull(count("quintax"))
    }

    @Test
    fun lastWordWithoutAFollowingWordIsNotCounted() {
        val controller = newController()
        val input = TextBuffer()
        input.type(controller, "zorblax ")
        controller.onInputFinished()
        input.type(controller, "n")
        assertNull(count("zorblax"))
    }

    @Test
    fun deletingTheWordAfterItsBoundaryTakesTheUseBack() {
        val controller = newController()
        val input = TextBuffer()

        // Backspace into the word: the use is dropped at once.
        input.type(controller, "zorblax ")
        input.backspace(controller)
        assertNull(controller.pendingUnknownWordForTests)
        input.type(controller, "e ")
        // "zorblaxe" is a new word; it counts once the next word starts.
        input.type(controller, "n")
        assertNull(count("zorblax"))
        assertEquals(1, count("zorblaxe"))

        // Deleting the word through any other path leaves text that no longer shows it.
        input.type(controller, "ext zorblax ")
        input.replaceTail("zorblax ".length, "")
        input.type(controller, "n")
        assertNull(count("zorblax"))
    }

    @Test
    fun backspaceInsideTheNextWordStillCountsTheWordBeforeIt() {
        val controller = newController()
        val input = TextBuffer()
        input.type(controller, "zorblax ne")
        input.backspace(controller)
        assertEquals(1, count("zorblax"))
    }

    @Test
    fun cursorUpdateReportsTheNextWordOfHardwareKeys() {
        val controller = newController()
        val input = TextBuffer()
        input.type(controller, "zorblax ")
        // Hardware letters reach the editor directly; the controller learns of them on the
        // selection update.
        input.commitText("n", 1)
        controller.onCursorMoved(input)
        shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(200))
        assertEquals(1, count("zorblax"))
    }

    @Test
    fun nextBoundaryConfirmsWhenNoKeyOrCursorUpdateReportedTheNextWord() {
        val controller = newController()
        val input = TextBuffer()
        input.type(controller, "zorblax ")
        // Fast hardware typing: the letters reach the editor and the debounced cursor update has
        // not run yet when the next boundary arrives.
        input.commitText("ist", 1)
        input.type(controller, " ")
        assertEquals(1, count("zorblax"))
    }

    @Test
    fun wordReplacedAfterItsBoundaryIsNotCounted() {
        val controller = newController()
        val input = TextBuffer()
        input.type(controller, "zorblax ")
        // A suggestion or edit puts another word in its place.
        input.replaceTail("zorblax ".length, "hello ")
        input.type(controller, "n")
        assertNull(count("zorblax"))
    }

    @Test
    fun punctuationReplacesOnlyTheSelectionWithoutLearningThePrecedingWord() {
        SettingsManager.saveCustomAutoCorrections(context, "en", mapOf("brb" to "be right back"))
        AutoCorrector.loadCorrections(context.assets, context)
        autoReplace = true
        for ((prefix, mark) in listOf("brb" to ".", "zorblax" to ".", "brb" to ",", "zorblax, " to ", ")) {
            for (accept in listOf(true, false)) {
                val controller = newController(commaSpace = mark.endsWith(' '))
                val attempts = mutableListOf<String>()
                val editor = object : ReplacementEditor(context, prefix + "XYZ") {
                    override fun commitText(text: CharSequence?, newCursorPosition: Int): Boolean {
                        attempts.add(text.toString())
                        return (accept || attempts.size > 1) && super.commitText(text, newCursorPosition)
                    }
                }
                editor.field.setSelection(prefix.length, editor.field.length())
                AutoSpaceTracker.clear()
                val result = if (mark == ".") {
                    controller.onBoundaryKey(KeyEvent.KEYCODE_UNKNOWN, null, editor, '.')
                } else {
                    controller.onBoundaryKey(KeyEvent.KEYCODE_COMMA, null, editor)
                }
                assertEquals(listOf(mark), attempts)
                assertEquals(if (accept) prefix + mark else prefix + "XYZ", editor.text)
                assertEquals(accept && mark.endsWith(' '), AutoSpaceTracker.isPending())
                assertEquals(accept, result.committed)
                assertFalse(result.replaced)
                assertNull(result.replacement)
                assertFalse(controller.handleBackspaceUndo(KeyEvent.KEYCODE_DEL, editor))
                assertNull(controller.pendingUnknownWordForTests)
                assertNull(controller.pendingAddWord())
            }
        }
        assertTrue(NextWordPredictor(ngrams, asyncLearning = false).predictSentenceStart(locale).isEmpty())
        assertNull(count("zorblax"))
        assertNull(count("brb"))
        assertNoLearnedWord()
    }

    @Test
    fun onlyAConfirmedCursorAllowsExpansionBeforePunctuation() {
        SettingsManager.saveCustomAutoCorrections(context, "en", mapOf("brb" to "be right back"))
        AutoCorrector.loadCorrections(context.assets, context)
        for (known in listOf(false, true)) {
            val controller = newController()
            val attempts = mutableListOf<String>()
            val editor = object : ReplacementEditor(context, "brbXYZ") {
                override fun getSurroundingText(beforeLength: Int, afterLength: Int, flags: Int) = null
                override fun getSelectedText(flags: Int): CharSequence? = null
                override fun getExtractedText(request: ExtractedTextRequest?, flags: Int) =
                    if (known) super.getExtractedText(request, flags) else null
                override fun commitText(text: CharSequence?, newCursorPosition: Int): Boolean {
                    attempts.add(text.toString())
                    return super.commitText(text, newCursorPosition)
                }
            }
            editor.field.setSelection(3)
            val result = controller.onBoundaryKey(KeyEvent.KEYCODE_PERIOD, null, editor)
            assertTrue(result.committed)
            assertEquals(known, result.replaced)
            assertEquals(listOf(if (known) "be right back." else "."), attempts)
            assertEquals(if (known) "be right back.XYZ" else "brb.XYZ", editor.text)
            assertNull(controller.pendingUnknownWordForTests)
        }
    }

    @Test
    fun declinedCorrectionDoesNotLeaveSpaceAfterMissingPunctuation() {
        autoReplace = true
        SettingsManager.setSpaceAfterPunctuation(context, "!")
        val controller = newController()
        val editor = object : ReplacementEditor(context, "didnt") {
            val attempts = mutableListOf<String>()
            override fun commitText(text: CharSequence?, newCursorPosition: Int): Boolean {
                attempts.add(text.toString())
                return attempts.size > 1 && super.commitText(text, newCursorPosition)
            }
        }
        DeferredPunctuationSpaceTracker.startField(null)
        DeferredPunctuationSpaceTracker.prepareForTextCommit(context, editor, "!")
        assertTrue(DeferredPunctuationSpaceTracker.isPending())
        assertFalse(controller.onBoundaryKey(KeyEvent.KEYCODE_UNKNOWN, null, editor, '!').committed)
        assertFalse(DeferredPunctuationSpaceTracker.prepareForTextCommit(context, editor, "x"))
        assertTrue(editor.commitText("x", 1))
        assertEquals(listOf("didn't!", "x"), editor.attempts)
        assertEquals("didntx", editor.text)
    }

    @Test
    fun declinedCorrectionDoesNotTeachTheUnfinishedWord() {
        autoReplace = true
        val controller = newController()
        val editor = object : ReplacementEditor(context, "didnt") {
            var attempts = 0
            override fun commitText(text: CharSequence?, newCursorPosition: Int): Boolean {
                attempts++
                return false
            }
        }
        val result = controller.onBoundaryKey(KeyEvent.KEYCODE_SPACE, null, editor)
        assertFalse(result.committed)
        assertFalse(result.replaced)
        assertEquals(1, editor.attempts)
        assertEquals("didnt", editor.text)
        assertNull(controller.pendingUnknownWordForTests)
        assertFalse(controller.handleBackspaceUndo(KeyEvent.KEYCODE_DEL, editor))
        settle()
        assertNull(count("didnt"))
        assertNoLearnedWord()
    }

    @Test
    fun keptAutoCorrectionCountsNothingButUndoneOneCountsTheOriginal() {
        autoReplace = true
        val controller = newController()
        val input = TextBuffer()

        // Kept replacement: "didnt" became "didn't" three times and stays so.
        repeat(3) {
            input.type(controller, "didnt ")
            assertTrue(input.text.endsWith("didn't "))
            input.type(controller, "n")
            input.type(controller, "ext ")
        }
        assertNull(count("didnt"))
        assertNoLearnedWord()

        // Restoring the original is one use. The next two instances must remain
        // untouched in this session and count only once the next word begins.
        input.type(controller, "didnt ")
        assertTrue(controller.handleBackspaceUndo(KeyEvent.KEYCODE_DEL, input))
        assertTrue(input.text.endsWith("didnt"))
        input.type(controller, " next ")
        assertEquals(1, count("didnt"))
        repeat(2) {
            input.type(controller, "didnt ")
            assertTrue(input.text.endsWith("didnt "))
            assertFalse(controller.handleBackspaceUndo(KeyEvent.KEYCODE_DEL, input))
            input.type(controller, "next ")
        }
        assertEquals(listOf("didnt" to true), repository.addedWords)
    }

    @Test
    fun privateFieldsAndDisabledLearningNeverCount() {
        val input = TextBuffer()

        // Password and other fields without suggestions disable the controller.
        enabled = false
        input.type(newController(), "zorblax zorblax zorblax zorblax n")
        enabled = true

        // IME_FLAG_NO_PERSONALIZED_LEARNING and the personalization switch both arrive as
        // personalizationEnabled = false.
        personalizationEnabled = false
        input.type(newController(), "zorblax zorblax zorblax zorblax n")
        personalizationEnabled = true

        suggestionsEnabled = false
        input.type(newController(), "zorblax zorblax zorblax zorblax n")
        suggestionsEnabled = true

        assertNull(count("zorblax"))
        assertNoLearnedWord()
    }

    @Test
    fun personalizationTurnedOffBeforeTheNextWordDropsTheHeldUse() {
        val controller = newController()
        val input = TextBuffer()
        input.type(controller, "zorblax ")
        personalizationEnabled = false
        input.type(controller, "n")
        assertNull(count("zorblax"))
    }

    @Test
    fun addressesDigitsShortAndKnownWordsAreNeverCounted() {
        val controller = newController()
        val input = TextBuffer()
        repeat(3) {
            input.type(controller, "see www.zorblax.com and mail user@quintax.org or abc1 or xq or hello now ")
        }
        input.type(controller, "n")
        settle()
        listOf("www", "zorblax", "com", "user", "quintax", "org", "abc1", "xq", "hello").forEach { word ->
            assertNull(word, count(word))
        }
        // Ordinary words around them still count and are learned at their third use.
        assertEquals(listOf("see" to true, "and" to true, "mail" to true, "now" to true), repository.addedWords)
    }

    @Test
    fun countsAreKeptPerLanguageAndCaseInsensitively() {
        locale = Locale.GERMANY
        val german = newController()
        val input = TextBuffer()
        input.type(german, "Zorblax. zorblax n")
        assertEquals(UnknownWordCount("zorblax", 2), store.unknownWordCount("de-DE", "zorblax"))

        locale = Locale.US
        val english = newController()
        input.type(english, "ext ZORBLAX n")
        assertEquals(UnknownWordCount("ZORBLAX", 1), store.unknownWordCount("en-US", "zorblax"))
        assertNoLearnedWord()

        // A third German use reaches the threshold there; its capital comes from the sentence
        // start, so the spelling typed mid-sentence is learned.
        input.type(german, "ext. Zorblax n")
        assertEquals(listOf("zorblax" to true), repository.addedWords)
    }

    @Test
    fun removedWordIsNotLearnedAgainUntilAddedByHand() {
        val controller = newController()
        val input = TextBuffer()
        input.type(controller, "zorblax zorblax zorblax n")
        assertEquals(listOf("zorblax" to true), repository.addedWords)

        // Removal from the dictionary page.
        UserDictionaryStore().removeWord(context, "Zorblax")
        repository.removeUserEntry("zorblax")
        settle()
        assertTrue(store.isUnknownWordBlocked("zorblax"))

        input.type(controller, "ext zorblax zorblax zorblax zorblax n")
        assertEquals(listOf("zorblax" to true), repository.addedWords)
        assertNull(count("zorblax"))

        // Adding it by hand lifts the block; once removed again it stays blocked.
        UserDictionaryStore().addWord(context, "zorblax")
        settle()
        assertFalse(store.isUnknownWordBlocked("zorblax"))
        UserDictionaryStore().removeWord(context, "zorblax")
        settle()
        assertTrue(store.isUnknownWordBlocked("zorblax"))
    }

    @Test
    fun switchingLearningOffDeletesCountsButKeepsLearnedWordsAndBlocks() {
        val controller = newController()
        val input = TextBuffer()
        input.type(controller, "zorblax zorblax n")
        UserDictionaryStore().addWord(context, "Quintax", autoLearned = true)
        store.blockUnknownWord("removedword", 1L)

        // Changing the threshold while learning stays on keeps the counts.
        SettingsManager.setSuggestionsAutoLearnThreshold(context, 5)
        assertEquals(2, count("zorblax"))

        SettingsManager.setSuggestionsAutoLearnThreshold(context, 0)
        assertNull(count("zorblax"))
        assertTrue(store.isUnknownWordBlocked("removedword"))
        assertTrue(UserDictionaryStore().getSnapshot().any { it.word == "Quintax" && it.autoLearned })

        SettingsManager.setSuggestionsAutoLearnThreshold(context, 3)
        input.type(controller, "ext zorblax n")
        assertEquals(1, count("zorblax"))

        SettingsManager.setSuggestionsPersonalizationEnabled(context, false)
        assertNull(count("zorblax"))
        assertTrue(store.isUnknownWordBlocked("removedword"))
        assertTrue(UserDictionaryStore().getSnapshot().any { it.word == "Quintax" && it.autoLearned })

        UserDictionaryStore().removeWord(context, "Quintax")
    }

    @Test
    fun clearingLearnedDataAlsoClearsUnknownWordCounts() {
        val controller = newController()
        val input = TextBuffer()
        input.type(controller, "zorblax zorblax n")
        assertEquals(2, count("zorblax"))

        controller.clearLearnedNextWordsForTests()

        assertNull(count("zorblax"))
        input.type(controller, "ext zorblax n")
        assertEquals(1, count("zorblax"))
        assertNoLearnedWord()
    }

    @Test
    fun countingDoesNotTouchTheDatabaseOnTheMainThread() {
        val recording = RecordingStats(store)
        val controller = newController(stats = recording)
        TextBuffer().type(controller, "zorblax zorblax zorblax n")
        assertTrue(recording.threads.isNotEmpty())
        assertTrue(recording.threads.none { it == Looper.getMainLooper().thread })
        assertEquals(listOf("zorblax" to true), repository.addedWords)
    }

    private fun newController(
        stats: UnknownWordStatsRepository? = null,
        commaSpace: Boolean = false
    ): SuggestionController {
        val controllerLocale = locale
        return SuggestionController(
            context = context,
            assets = context.assets,
            settingsProvider = {
                SuggestionSettings(
                    suggestionsEnabled = suggestionsEnabled,
                    personalizationEnabled = personalizationEnabled,
                    autoLearnThreshold = threshold,
                    commaSpace = commaSpace,
                    autoReplaceOnSpaceEnter = autoReplace
                )
            },
            isEnabled = { enabled },
            onSuggestionsUpdated = {},
            currentLocale = controllerLocale,
            dictionaryRepositoryFactory = { _, _, _, _, _ -> repository },
            nextWordPredictorOverride = NextWordPredictor(ngrams, asyncLearning = false),
            unknownWordStatsOverride = stats
        ).also { controllers.add(it) }
    }

    private fun count(word: String): Int? {
        settle()
        return store.unknownWordCount(locale.toLanguageTag(), UnknownWordPolicy.keyFor(word))?.count
    }

    private fun assertNoLearnedWord() {
        settle()
        assertTrue(repository.addedWords.toString(), repository.addedWords.isEmpty())
    }

    /** Waits for the storage thread, then runs what it handed back to the main thread. */
    private fun settle() {
        repeat(3) {
            UnknownWordLearningStorage.flushForTests()
            shadowOf(Looper.getMainLooper()).idle()
        }
    }

    private inner class TextBuffer : ReplacementEditor(context) {
        /** Types like the keyboard: letters are committed first, boundaries go to the controller. */
        fun type(controller: SuggestionController, text: String) {
            text.forEach { ch ->
                when (ch) {
                    ' ' -> controller.onBoundaryKey(KeyEvent.KEYCODE_SPACE, null, this)
                    '.', ',', '!', '?' ->
                        controller.onBoundaryKey(KeyEvent.KEYCODE_UNKNOWN, null, this, boundaryCharOverride = ch)
                    else -> {
                        commitText(ch.toString(), 1)
                        controller.onCharacterCommitted(ch.toString(), this)
                    }
                }
            }
            settle()
        }

        fun backspace(controller: SuggestionController) {
            deleteSurroundingText(1, 0)
            controller.refreshFromInputConnection(this)
        }

        fun replaceTail(length: Int, replacement: String) {
            deleteSurroundingText(length, 0)
            commitText(replacement, 1)
        }
    }

    /** Records which threads reach the database. */
    private class RecordingStats(private val delegate: UnknownWordStatsRepository) :
        UnknownWordStatsRepository by delegate {
        val threads = mutableListOf<Thread>()

        override fun recordUnknownWord(
            locale: String,
            key: String,
            spelling: String,
            keepStoredSpelling: Boolean,
            nowMs: Long
        ): UnknownWordCount? {
            synchronized(threads) { threads.add(Thread.currentThread()) }
            return delegate.recordUnknownWord(locale, key, spelling, keepStoredSpelling, nowMs)
        }

        override fun forgetUnknownWord(key: String) {
            synchronized(threads) { threads.add(Thread.currentThread()) }
            delegate.forgetUnknownWord(key)
        }
    }

    /** Fake dictionary that remembers words added through the "+" path. */
    private class LearningDictionaryRepository private constructor(
        private val delegate: FakeDictionaryRepository
    ) : DictionaryRepository by delegate {
        constructor() : this(FakeDictionaryRepository())

        val addedWords = mutableListOf<Pair<String, Boolean>>()

        override var isReady: Boolean
            get() = delegate.isReady
            set(value) { delegate.isReady = value }

        override var isLoadStarted: Boolean
            get() = delegate.isLoadStarted
            set(value) { delegate.isLoadStarted = value }

        fun addTestEntry(word: String, frequency: Int) = delegate.addTestEntry(word, frequency)

        override fun addUserEntryQuick(word: String, autoLearned: Boolean) {
            addedWords.add(word to autoLearned)
            delegate.addUserEntryQuick(word)
        }
    }
}
