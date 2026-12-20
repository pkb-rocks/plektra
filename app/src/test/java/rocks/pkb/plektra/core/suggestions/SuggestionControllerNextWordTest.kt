package rocks.pkb.plektra.core.suggestions

import android.os.Looper
import android.view.KeyCharacterMap
import android.view.KeyEvent
import android.view.inputmethod.InputConnection
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.lang.reflect.Proxy
import kotlin.system.measureTimeMillis
import org.mockito.Mockito
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class SuggestionControllerNextWordTest {

    private lateinit var store: UserNGramStore
    private lateinit var fakeRepository: FakeDictionaryRepository
    private val snapshots = mutableListOf<List<SuggestionResult>>()
    private val controllers = mutableListOf<SuggestionController>()

    @Before
    fun setUp() {
        val context = RuntimeEnvironment.getApplication()
        store = UserNGramStore(context).apply { clearAll() }
        fakeRepository = FakeDictionaryRepository().apply {
            isReady = true
            addTestEntry("bar", 200)
        }
        snapshots.clear()
        controllers.clear()
    }

    @After
    fun tearDown() {
        controllers.forEach { controller ->
            controller.flushNextWordLearningForTests()
            controller.destroy()
        }
        store.clearAll()
        store.close()
    }

    @Test
    fun learningCandidateUpdatesImmediatelyDuringTypingAndDeletion() {
        val controller = newController()
        typeWord(controller, "unknown")
        assertEquals("unknown", controller.pendingAddWord())
        controller.onCharacterCommitted("x", null)
        assertEquals("unknownx", controller.pendingAddWord())
        controller.refreshFromInputConnection(null)
        assertEquals("unknown", controller.pendingAddWord())
        controller.onCharacterCommitted("x".repeat(100), null)
        assertEquals(null, controller.pendingAddWord())
    }

    @Test
    fun declinedCommaAndSpaceDoNotTeachTheUnfinishedWord() {
        val controller = newController(SuggestionSettings(commaSpace = true, autoReplaceOnSpaceEnter = false))
        typeWord(controller, "hello")
        pressSpace(controller)
        typeWord(controller, "next")
        val attempts = mutableListOf<String>()
        val editor = object : ReplacementEditor(RuntimeEnvironment.getApplication(), "hello next") {
            override fun commitText(text: CharSequence?, newCursorPosition: Int): Boolean {
                attempts.add(text.toString())
                return false
            }
        }
        val result = controller.onBoundaryKey(KeyEvent.KEYCODE_COMMA, null, editor, ',')
        controller.flushNextWordLearningForTests()
        assertTrue(store.predict("de-DE", "hello", 3).isEmpty())
        assertEquals(false, result.committed)
        assertEquals(listOf(", "), attempts)
        assertEquals("hello next", editor.text)
    }

    @Test
    fun learnsBigramAndPredictsAfterSpace() {
        val controller = newController()

        typeWord(controller, "ich")
        pressSpace(controller)
        typeWord(controller, "bin")
        pressSpace(controller)
        typeWord(controller, "ich")
        pressSpace(controller)

        val latest = waitForSuggestionCandidates("bin", "bar")
        assertEquals(listOf("bin", "bar"), latest.map { it.candidate })
        assertEquals(SuggestionKind.NEXT_WORD, latest.first().kind)
        assertEquals(SuggestionKind.STARTER_WORD, latest[1].kind)
    }

    @Test
    fun dictionaryReloadAtWordBoundaryKeepsNextWordPredictions() {
        val controller = newController()
        typeWord(controller, "ich")
        pressSpace(controller)
        typeWord(controller, "bin")
        pressSpace(controller)
        typeWord(controller, "ich")
        pressSpace(controller)
        assertEquals(SuggestionKind.NEXT_WORD, waitForSuggestionCandidates("bin", "bar").first().kind)

        controller.reloadDictionaries()
        assertTrue(snapshots.last().isEmpty())
        val restored = waitForSuggestionCandidates("bin", "bar")
        assertEquals(listOf("bin", "bar"), restored.map { it.candidate })
        assertEquals(SuggestionKind.NEXT_WORD, restored.first().kind)
    }

    @Test
    fun semicolonKeepsContextForLearning() {
        val controller = newController()

        typeWord(controller, "teste")
        pressSemicolon(controller)
        pressSpace(controller)
        typeWord(controller, "das")
        pressSpace(controller)
        controller.flushNextWordLearningForTests()

        val predictions = store.predict("de-DE", "teste", limit = 3)
        assertEquals(listOf("das"), predictions.map { it.word })
    }

    @Test
    fun periodLearnsCurrentPairThenResetsContext() {
        val controller = newController()

        typeWord(controller, "ich")
        pressSpace(controller)
        typeWord(controller, "bin")
        pressPeriod(controller)
        typeWord(controller, "morgen")
        pressSpace(controller)
        controller.flushNextWordLearningForTests()

        assertEquals(listOf("bin"), store.predict("de-DE", "ich", limit = 3).map { it.word })
        assertTrue(store.predict("de-DE", "bin", limit = 3).isEmpty())
        assertEquals(SuggestionKind.STARTER_WORD, waitForSuggestionCandidates("bar").first().kind)
    }

    @Test
    fun typingLetterOverridesNextWordPredictions() {
        val controller = newController()

        typeWord(controller, "ich")
        pressSpace(controller)
        typeWord(controller, "bin")
        pressSpace(controller)
        controller.flushNextWordLearningForTests()
        typeWord(controller, "ich")
        pressSpace(controller)
        typeWord(controller, "b")

        val latest = waitForSuggestionCandidates("bar", expectedFirstKind = SuggestionKind.CURRENT_WORD)
        assertEquals(listOf("bar"), latest.map { it.candidate })
        assertEquals(SuggestionKind.CURRENT_WORD, latest.first().kind)
    }

    @Test
    fun currentWordSuggestionsIncludeAdditionalLocales() {
        val deRepository = FakeDictionaryRepository().apply {
            isReady = true
            addTestEntry("deutsch", 200)
        }
        val enRepository = FakeDictionaryRepository().apply {
            isReady = true
            addTestEntry("english", 200)
        }
        val context = RuntimeEnvironment.getApplication()
        val controller = SuggestionController(
            context = context,
            assets = context.assets,
            settingsProvider = { SuggestionSettings(suggestionsEnabled = true, maxSuggestions = 3) },
            onSuggestionsUpdated = { snapshots.add(it) },
            currentLocale = Locale.GERMANY,
            dictionaryRepositoryFactory = { _, _, _, locale, _ ->
                if (locale.language == "en") enRepository else deRepository
            },
            nextWordPredictorOverride = NextWordPredictor(store),
            activeSuggestionLocalesProvider = { listOf(Locale.ENGLISH) }
        )
        controllers.add(controller)

        typeWord(controller, "eng")

        assertEquals(listOf("english"), waitForSuggestionCandidates("english").map { it.candidate })
    }

    @Test
    fun modelOutOfMemoryKeepsLearnedWordAndNextRequestUsesModelAgain() {
        store.learn("de", "ich", "bin")
        val calls = AtomicInteger()
        val model = object : ContextLanguageModelReranker by NoOpContextLanguageModelReranker {
            override val isReady = true
            override fun predictNextWords(
                session: AnalysisSessionContext,
                maxSuggestions: Int,
                multiWordPolicy: MultiWordSlotPolicy,
                deadlineMs: Long
            ): List<SuggestionResult> {
                if (calls.incrementAndGet() == 1) throw OutOfMemoryError("Simulated inference failure")
                return listOf(SuggestionResult("werde", 0, 1.0, SuggestionSource.MAIN, SuggestionKind.NEXT_WORD))
            }
        }
        val controller = testController(mapOf(Locale.GERMAN to dictionary()), model)

        controller.publishNextWordPredictions("ich")
        val local = waitForSuggestionCandidates("bin").single()
        assertEquals("bin", local.candidate)
        assertEquals(SuggestionSource.USER, local.source)
        assertEquals(SuggestionKind.NEXT_WORD, local.kind)
        assertEquals(1, calls.get())

        controller.publishNextWordPredictions("ich")
        val recovered = waitForSuggestionCandidates("werde", "bin")
        assertEquals(listOf("werde", "bin"), recovered.map { it.candidate })
        assertEquals(2, calls.get())
    }

    @Test
    fun blockedFrenchInferencePublishesLocalSlotsAtDeadlineAndDiscardsLateResult() {
        val context = RuntimeEnvironment.getApplication()
        val entered = CountDownLatch(1)
        val resume = CountDownLatch(1)
        val finished = CountDownLatch(1)
        val french = FakeDictionaryRepository().apply {
            isReady = true
            addTestEntry("bonjour", 100)
        }
        val english = FakeDictionaryRepository().apply { isReady = true }
        var observed: AnalysisSessionContext? = null
        val slow = object : ContextLanguageModelReranker by NoOpContextLanguageModelReranker {
            override val isReady = true
            override fun predictNextWords(
                session: AnalysisSessionContext,
                maxSuggestions: Int,
                multiWordPolicy: MultiWordSlotPolicy,
                deadlineMs: Long
            ): List<SuggestionResult> {
                observed = session
                entered.countDown()
                resume.await(5, TimeUnit.SECONDS)
                finished.countDown()
                return listOf(SuggestionResult("late", 0, 1.0, SuggestionSource.MAIN))
            }
        }
        val controller = SuggestionController(
            context = context,
            assets = context.assets,
            settingsProvider = { SuggestionSettings(neuralLmRerankEnabled = true) },
            onSuggestionsUpdated = { snapshots.add(it) },
            currentLocale = Locale.GERMAN,
            dictionaryRepositoryFactory = { _, _, _, locale, _ ->
                when (locale.language) {
                    "en" -> english
                    "fr" -> french
                    else -> fakeRepository
                }
            },
            nextWordPredictorOverride = NextWordPredictor(store),
            activeSuggestionLocalesProvider = { listOf(Locale.ENGLISH, Locale.FRENCH) },
            contextLmReranker = slow
        )
        controllers.add(controller)
        controller.publishNextWordPredictions("bonjour")
        val main = shadowOf(Looper.getMainLooper())
        try {
            assertTrue(entered.await(2, TimeUnit.SECONDS))
            assertEquals(Locale.FRENCH, observed?.locale)
            main.idleFor(controller.epochCoordinator.computeDeadlineMs, TimeUnit.MILLISECONDS)
            assertEquals(listOf("bar", "bonjour"), snapshots.last().map { it.candidate })
        } finally {
            resume.countDown()
        }
        assertTrue(finished.await(2, TimeUnit.SECONDS))
        main.idle()
        assertTrue(snapshots.flatten().none { it.candidate == "late" })
    }

    @Test
    fun emptyInitialContextShowsStarterSuggestions() {
        fakeRepository.addTestEntry("Plektra", 255, SuggestionSource.DEFAULT_USER)
        fakeRepository.addTestEntry("BlackBerry", 255, SuggestionSource.DEFAULT_USER)
        fakeRepository.addTestEntry("Parenzo", 255, SuggestionSource.DEFAULT_USER)
        fakeRepository.addTestEntry("ich", 220)
        fakeRepository.addTestEntry("dann", 210)
        val controller = newController()

        controller.readInitialContext(emptyInputConnection())

        val latest = waitForSuggestionCandidates("ich", "dann", "bar")
        assertEquals(listOf("ich", "dann", "bar"), latest.map { it.candidate })
        assertEquals(SuggestionKind.STARTER_WORD, latest.first().kind)
    }

    @Test
    fun typingLetterOverridesStarterSuggestions() {
        fakeRepository.addTestEntry("ich", 220)
        fakeRepository.addTestEntry("dann", 210)
        val controller = newController()

        controller.readInitialContext(emptyInputConnection())
        typeWord(controller, "b")

        val latest = waitForSuggestionCandidates("bar")
        assertEquals(listOf("bar"), latest.map { it.candidate })
        assertEquals(SuggestionKind.CURRENT_WORD, latest.first().kind)
    }

    @Test
    fun softBoundaryFallsBackToStarterSuggestionsWhenNoBigramExists() {
        fakeRepository.addTestEntry("ich", 220)
        fakeRepository.addTestEntry("dann", 210)
        val controller = newController()

        typeWord(controller, "neu")
        pressSpace(controller)

        val latest = waitForSuggestionCandidates("ich", "dann", "bar")
        assertEquals(listOf("ich", "dann", "bar"), latest.map { it.candidate })
        assertEquals(SuggestionKind.STARTER_WORD, latest.first().kind)
    }

    @Test
    fun commaWithoutPreviousWordKeepsStarterSuggestions() {
        fakeRepository.addTestEntry("ich", 220)
        fakeRepository.addTestEntry("dann", 210)
        val controller = newController()

        controller.readInitialContext(emptyInputConnection())
        controller.onBoundaryKey(KeyEvent.KEYCODE_UNKNOWN, null, null, ',')

        // The comma may precede the initial dictionary callback on the main looper.
        val latest = waitForSuggestionCandidates("ich", "dann", "bar")
        assertEquals(listOf("ich", "dann", "bar"), latest.map { it.candidate })
        assertEquals(SuggestionKind.STARTER_WORD, latest.first().kind)
    }

    @Test
    fun learnedBigramOverridesSoftBoundaryStarterFallback() {
        fakeRepository.addTestEntry("ich", 220)
        fakeRepository.addTestEntry("dann", 210)
        val controller = newController()

        typeWord(controller, "ich")
        pressSpace(controller)
        typeWord(controller, "bin")
        pressSpace(controller)
        typeWord(controller, "ich")
        pressSpace(controller)

        val latest = waitForSuggestionCandidates("bin", "ich", "dann")
        assertEquals(listOf("bin", "ich", "dann"), latest.map { it.candidate })
        assertEquals(SuggestionKind.NEXT_WORD, latest.first().kind)
        assertEquals(SuggestionKind.STARTER_WORD, latest[1].kind)
    }

    @Test
    fun dismissSuggestionForgetsBigramAndRefillsVisibleSuggestions() {
        fakeRepository.addTestEntry("ich", 220)
        fakeRepository.addTestEntry("dann", 210)
        val controller = newController()

        typeWord(controller, "ich")
        pressSpace(controller)
        typeWord(controller, "bin")
        pressSpace(controller)
        typeWord(controller, "ich")
        pressSpace(controller)

        assertEquals("bin", waitForSuggestionCandidates("bin", "ich", "dann").first().candidate)
        controller.dismissSuggestion("bin")
        controller.flushNextWordLearningForTests()

        val latest = waitForSuggestionCandidates("ich", "dann", "bar")
        assertEquals(listOf("ich", "dann", "bar"), latest.map { it.candidate })
        assertEquals(SuggestionKind.STARTER_WORD, latest.first().kind)
        assertTrue(store.predict("de-DE", "ich", limit = 3).isEmpty())
    }

    @Test
    fun dismissingOldPredictionDoesNotCancelBlockedPrefixLookup() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val delegate = dictionary("heute", "morgen", "weiter")
        val repository = object : DictionaryRepository by delegate {
            override fun lookupByPrefixMerged(
                prefix: String, maxSize: Int, usePersonalization: Boolean
            ): List<DictionaryEntry> {
                if (prefix == "w") {
                    entered.countDown()
                    release.await(3, TimeUnit.SECONDS)
                }
                return delegate.lookupByPrefixMerged(prefix, maxSize, usePersonalization)
            }
        }
        store.learn("de", "ich", "bin")
        val controller = testController(mapOf(Locale.GERMAN to repository))
        typeWord(controller, "ich")
        pressSpace(controller)
        assertEquals("bin", waitForSuggestionCandidates("bin", "heute", "morgen").first().candidate)
        try {
            typeWord(controller, "w")
            assertTrue(entered.await(2, TimeUnit.SECONDS))
            val epoch = controller.epochCoordinator.currentEpoch
            controller.dismissSuggestion("bin")
            assertEquals(epoch, controller.epochCoordinator.currentEpoch)
            assertTrue(controller.currentSuggestions().none { it.candidate == "bin" })
        } finally {
            release.countDown()
        }
        val prefix = waitForSuggestionCandidates("weiter").single()
        assertEquals("weiter", prefix.candidate)
        assertEquals(SuggestionKind.CURRENT_WORD, prefix.kind)
        controller.flushNextWordLearningForTests()
        assertTrue(store.predict("de", "ich", 3).isEmpty())
    }

    @Test
    fun coldAndHardDeleteRefillsSortOffMainAndPublishOnlyRemainingWordsImmediately() {
        for (hardDelete in listOf(false, true)) {
            snapshots.clear()
            val entered = CountDownLatch(1)
            val release = CountDownLatch(1)
            val delegate = dictionary("morgen").apply {
                addTestEntry("hallo", 230, if (hardDelete) SuggestionSource.USER else SuggestionSource.MAIN)
            }
            var sortingThread: Thread? = null
            val repository = object : DictionaryRepository by delegate {
                override fun topCommonEntries(limit: Int, usePersonalization: Boolean): List<DictionaryEntry> {
                    sortingThread = Thread.currentThread()
                    entered.countDown()
                    release.await(3, TimeUnit.SECONDS)
                    return delegate.topCommonEntries(limit)
                }
            }
            val controller = testController(mapOf(Locale.GERMAN to repository))
            typeWord(controller, "h")
            assertEquals("hallo", waitForSuggestionCandidates("hallo").single().candidate)
            try {
                assertTrue(measureTimeMillis { controller.dismissSuggestion("hallo", hardDelete) } < 500)
                assertTrue(controller.currentSuggestions().isEmpty())
                assertTrue(entered.await(2, TimeUnit.SECONDS))
                assertTrue(sortingThread !== Looper.getMainLooper().thread)
                assertEquals(!hardDelete, delegate.isKnownWord("hallo"))
            } finally {
                release.countDown()
            }
            val filler = waitForSuggestionCandidates("morgen").single()
            assertEquals("morgen", filler.candidate)
            assertEquals(SuggestionKind.STARTER_WORD, filler.kind)
        }
    }

    @Test
    fun successorDeletesAfterAcceptedWritesOfDestroyedControllerWithoutBlockingIndependentStore() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val deleted = CountDownLatch(1)
        val independentWrite = CountDownLatch(1)
        val firstStore = Mockito.mock(UserNGramStore::class.java)
        val secondStore = Mockito.mock(UserNGramStore::class.java)
        Mockito.doAnswer { call ->
            val prefix = call.getArgument<String>(1)
            if (prefix == "block") {
                entered.countDown()
                release.await(5, TimeUnit.SECONDS)
            }
            store.learn("de", prefix, call.getArgument<String>(2))
            null
        }.`when`(firstStore).learn(Mockito.anyString(), Mockito.anyString(), Mockito.anyString(), Mockito.anyLong())
        Mockito.doAnswer {
            store.delete("de", "ich", "bin").also { deleted.countDown() }
        }.`when`(secondStore).delete("de", "ich", "bin")
        val first = NextWordPredictor(firstStore)
        val independent = NextWordPredictor(object : UserNGramRepository by store {
            override fun learn(locale: String, prefix: String, nextWord: String, nowMs: Long) {
                independentWrite.countDown()
            }
        })
        var successor: NextWordPredictor? = null
        try {
            first.learn(Locale.GERMAN, "block", "first")
            assertTrue(entered.await(2, TimeUnit.SECONDS))
            first.learn(Locale.GERMAN, "ich", "bin")
            first.destroy()
            successor = NextWordPredictor(secondStore)
            assertTrue(successor.forget(Locale.GERMAN, "ich", "bin"))
            independent.learn(Locale.GERMAN, "other", "work")
            assertTrue(independentWrite.await(2, TimeUnit.SECONDS))
            assertTrue(!deleted.await(100, TimeUnit.MILLISECONDS))
        } finally {
            release.countDown()
            first.destroy()
            first.flushLearningForTests()
            successor?.destroy()
            successor?.flushLearningForTests()
            independent.destroy()
        }
        Mockito.verify(firstStore, Mockito.times(2)).learn(
            Mockito.anyString(), Mockito.anyString(), Mockito.anyString(), Mockito.anyLong()
        )
        assertEquals(0L, deleted.count)
        assertTrue(store.predict("de", "ich", 3).isEmpty())
        assertEquals("first", store.predict("de", "block", 3).single().word)
    }

    @Test
    fun dismissedLocalPhraseStaysHiddenAfterAnotherSpace() {
        val controller = newController(SuggestionSettings(
            starterWordsEnabled = false,
            multiWordSlotPolicy = MultiWordSlotPolicy(enabled = true)
        ))
        repeat(2) {
            store.learn("de-DE", "ich", "bin")
            store.learn("de-DE", "bin", "hier")
        }
        store.learn("de-DE", "ich", "habe")
        typeWord(controller, "ich")
        pressSpace(controller)
        val initial = waitForSuggestionCandidates("bin", "habe", "bin hier")
        assertEquals(listOf("bin", "habe", "bin hier"), initial.map { it.candidate })
        controller.dismissSuggestion("bin hier")
        controller.flushNextWordLearningForTests()
        snapshots.clear()
        pressSpace(controller)
        val refreshed = waitForSuggestionCandidates("bin", "habe")
        assertEquals(listOf("bin", "habe"), refreshed.map { it.candidate })
        assertTrue(snapshots.flatten().none { it.candidate == "bin hier" })
    }

    @Test
    fun dismissalWhileDeleteIsBlockedSurvivesRefreshAndStarterFallback() {
        val deleting = CountDownLatch(1)
        val release = CountDownLatch(1)
        val blocked = object : UserNGramRepository by store {
            override fun delete(locale: String, prefix: String, nextWord: String): Int {
                deleting.countDown()
                release.await(4, TimeUnit.SECONDS)
                return store.delete(locale, prefix, nextWord)
            }
        }
        store.learn("de", "ich", "bin")
        fakeRepository.addTestEntry("bin", 240)
        val controller = testController(mapOf(Locale.GERMAN to fakeRepository), database = blocked)
        typeWord(controller, "ich")
        pressSpace(controller)
        assertEquals(SuggestionKind.NEXT_WORD, waitForSuggestionCandidates("bin", "bar").first().kind)
        try {
            assertTrue(measureTimeMillis { controller.dismissSuggestion("bin") } < 500)
            assertTrue(deleting.await(2, TimeUnit.SECONDS))
            assertEquals(listOf("bar"), controller.currentSuggestions().map { it.candidate })
            snapshots.clear()
            controller.publishNextWordPredictions("ich")
            assertEquals(listOf("bar"), waitForSuggestionCandidates("bar").map { it.candidate })
            assertTrue(snapshots.flatten().none { it.candidate == "bin" })
        } finally {
            release.countDown()
            controller.flushNextWordLearningForTests()
        }
        assertTrue(store.predict("de", "ich", 3).isEmpty())
    }

    @Test
    fun destroyDrainsBothStoreUsersBeforeSingleCloseWithoutPublishing() {
        for (readerFirst in listOf(true, false)) {
            val read = CountDownLatch(1)
            val write = CountDownLatch(1)
            val releaseRead = CountDownLatch(1)
            val releaseWrite = CountDownLatch(1)
            val firstFinished = CountDownLatch(1)
            val closed = CountDownLatch(1)
            Mockito.mockConstruction(UserNGramStore::class.java).use { construction ->
                val context = RuntimeEnvironment.getApplication()
                val controller = SuggestionController(
                    context, context.assets,
                    settingsProvider = { SuggestionSettings() },
                    onSuggestionsUpdated = { snapshots.add(it) },
                    currentLocale = Locale.GERMAN,
                    dictionaryRepositoryFactory = { _, _, _, _, _ -> fakeRepository }
                )
                val owned = construction.constructed().single()
                Mockito.doAnswer {
                    read.countDown()
                    releaseRead.await(5, TimeUnit.SECONDS)
                    if (readerFirst) firstFinished.countDown()
                    listOf(UserNGramStore.Prediction("late", 12, 1))
                }.`when`(owned).predict(Mockito.anyString(), Mockito.anyString(), Mockito.anyInt())
                Mockito.doAnswer {
                    write.countDown()
                    releaseWrite.await(5, TimeUnit.SECONDS)
                    if (!readerFirst) firstFinished.countDown()
                    null
                }.`when`(owned).learn(Mockito.anyString(), Mockito.anyString(), Mockito.anyString(), Mockito.anyLong())
                Mockito.doAnswer { closed.countDown(); null }.`when`(owned).close()
                try {
                    typeWord(controller, "ich")
                    pressSpace(controller)
                    assertTrue(read.await(2, TimeUnit.SECONDS))
                    assertTrue(write.await(2, TimeUnit.SECONDS))
                    snapshots.clear()
                    assertTrue(measureTimeMillis { controller.destroy(); controller.destroy() } < 500)
                    if (readerFirst) releaseRead.countDown() else releaseWrite.countDown()
                    assertTrue(firstFinished.await(2, TimeUnit.SECONDS))
                    assertTrue(!closed.await(100, TimeUnit.MILLISECONDS))
                } finally {
                    releaseRead.countDown()
                    releaseWrite.countDown()
                    controller.destroy()
                }
                assertTrue(closed.await(2, TimeUnit.SECONDS))
                shadowOf(Looper.getMainLooper()).idleFor(300, TimeUnit.MILLISECONDS)
                Mockito.verify(owned, Mockito.times(1)).close()
                assertTrue(snapshots.isEmpty())
            }
        }
    }

    @Test
    fun selectingAndDeselectingCurrentWordKeepsItsSentenceContext() {
        val controller = newController(SuggestionSettings(autoReplaceOnSpaceEnter = false))
        typeWord(controller, "left")
        pressSpace(controller)
        typeWord(controller, "right")
        val editor = ReplacementEditor(RuntimeEnvironment.getApplication(), "left right")
        editor.field.setSelection(5, 10)
        controller.onSelectionChanged(editor, 5, 10, previousRightEdge = 10)
        shadowOf(Looper.getMainLooper()).idleFor(150, TimeUnit.MILLISECONDS)
        editor.field.setSelection(10)
        controller.onSelectionChanged(null, 10, 10, previousRightEdge = 10)
        controller.onCursorMoved(editor)
        shadowOf(Looper.getMainLooper()).idleFor(150, TimeUnit.MILLISECONDS)
        assertTrue(controller.onBoundaryKey(KeyEvent.KEYCODE_SPACE, null, editor).committed)
        controller.flushNextWordLearningForTests()
        assertEquals("left right ", editor.text)
        assertEquals(listOf("right"), store.predict("de-DE", "left", 3).map { it.word })
        assertEquals(listOf("left"), store.predict("de-DE", "__sentence_start__", 3).map { it.word })
    }

    @Test
    fun movingSelectionToAnotherWordDoesNotTeachTheOldContextOrANewSentence() {
        val controller = newController(SuggestionSettings(autoReplaceOnSpaceEnter = false))
        typeWord(controller, "left")
        pressSpace(controller)
        val editor = ReplacementEditor(RuntimeEnvironment.getApplication(), "one two left ")
        editor.field.setSelection(4, 7)
        controller.onSelectionChanged(editor, 4, 7, previousRightEdge = 13)
        editor.field.setSelection(7)
        controller.onSelectionChanged(null, 7, 7, previousRightEdge = 7)
        controller.onCursorMoved(editor)
        assertTrue(controller.onBoundaryKey(KeyEvent.KEYCODE_SPACE, null, editor).committed)
        controller.flushNextWordLearningForTests()
        assertTrue(store.predict("de-DE", "left", 3).isEmpty())
        assertEquals(listOf("left"), store.predict("de-DE", "__sentence_start__", 3).map { it.word })
    }

    @Test
    fun learnsSentenceStartAndPredictsItBeforeStarterFallback() {
        fakeRepository.addTestEntry("ich", 220)
        fakeRepository.addTestEntry("dann", 210)
        val controller = newController()

        typeWord(controller, "Hallo")
        pressPeriod(controller)
        typeWord(controller, "Morgen")
        pressSpace(controller)
        controller.onContextReset()
        controller.readInitialContext(emptyInputConnection())

        val latest = waitForSuggestionCandidates("Hallo", "Morgen", "ich")
        assertEquals(listOf("Hallo", "Morgen", "ich"), latest.map { it.candidate })
        assertEquals(SuggestionKind.NEXT_WORD, latest.first().kind)
        assertEquals(SuggestionKind.STARTER_WORD, latest[2].kind)
    }

    @Test
    fun acceptingSuggestionWithAutoSpaceAdvancesNextWordContext() {
        store.learn("de-DE", "ich", "bin")
        store.learn("de-DE", "bin", "hier")
        store.learn("de-DE", "hier", "weiter")
        val controller = newController()
        typeWord(controller, "ich")
        pressSpace(controller)
        assertEquals("bin", waitForSuggestionCandidates("bin", "bar").first().candidate)
        val text = StringBuilder("ich ")
        val connection = Proxy.newProxyInstance(
            InputConnection::class.java.classLoader,
            arrayOf(InputConnection::class.java)
        ) { _, method, args ->
            when (method.name) {
                "getTextBeforeCursor" -> text.takeLast(args!![0] as Int).toString()
                "getTextAfterCursor" -> ""
                "deleteSurroundingText" -> { text.delete(text.length - (args!![0] as Int), text.length); true }
                "commitText" -> { text.append(args!![0] as CharSequence); true }
                else -> if (method.returnType == Boolean::class.javaPrimitiveType) true else null
            }
        } as InputConnection
        assertTrue(rocks.pkb.plektra.inputmethod.suggestions.SuggestionButtonHandler.replaceCurrentWord(
            connection, "bin", forceLeadingCapital = false, autoSpaceAfterSuggestion = true
        ))
        assertEquals("ich bin ", text.toString())
        // A successful tap updates predictions without waiting for another key event.
        controller.onSuggestionCommitted(connection)
        assertEquals("hier", waitForSuggestionCandidates("hier", "bar").first().candidate)
        assertTrue(rocks.pkb.plektra.inputmethod.suggestions.SuggestionButtonHandler.replaceCurrentWord(
            connection, "hier", forceLeadingCapital = false, autoSpaceAfterSuggestion = true
        ))
        controller.onSuggestionCommitted(connection, "hier")
        assertEquals("ich bin hier ", text.toString())
        assertEquals("weiter", waitForSuggestionCandidates("weiter", "bar").first().candidate)
    }

    @Test
    fun blockedDatabaseLeavesDictionaryFallbackAndCannotReplaceItLater() {
        val entered = CountDownLatch(1)
        val ready = CountDownLatch(1)
        val release = CountDownLatch(1)
        val finished = CountDownLatch(1)
        var databaseThread: Thread? = null
        val blocked = object : UserNGramRepository by store {
            override fun predict(locale: String, prefix: String, limit: Int): List<UserNGramStore.Prediction> {
                databaseThread = Thread.currentThread()
                entered.countDown()
                release.await(3, TimeUnit.SECONDS)
                finished.countDown()
                return listOf(UserNGramStore.Prediction("late", 12, 1))
            }
        }
        val dictionary = object : DictionaryRepository by fakeRepository {
            override fun topCommonEntries(limit: Int, usePersonalization: Boolean): List<DictionaryEntry> {
                ready.countDown()
                return emptyList()
            }
        }
        // The extra lookup starts after the primary fallback has been made available.
        val controller = testController(mapOf(Locale.GERMAN to fakeRepository, Locale.ENGLISH to dictionary), database = blocked)
        try {
            controller.publishNextWordPredictions("ich")
            assertTrue(entered.await(2, TimeUnit.SECONDS))
            assertTrue(databaseThread !== Thread.currentThread())
            assertTrue(ready.await(2, TimeUnit.SECONDS))
            shadowOf(Looper.getMainLooper()).idleFor(controller.epochCoordinator.computeDeadlineMs, TimeUnit.MILLISECONDS)
            assertEquals(listOf("bar"), controller.currentSuggestions().map { it.candidate })
        } finally {
            release.countDown()
        }
        assertTrue(finished.await(2, TimeUnit.SECONDS))
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(snapshots.flatten().none { it.candidate == "late" })
    }

    @Test
    fun blockedStarterSortCannotDelayLearnedPrediction() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val ready = CountDownLatch(1)
        var sortingThread: Thread? = null
        val dictionary = object : DictionaryRepository by fakeRepository {
            override fun topCommonEntries(limit: Int, usePersonalization: Boolean): List<DictionaryEntry> {
                sortingThread = Thread.currentThread()
                entered.countDown()
                release.await(3, TimeUnit.SECONDS)
                return fakeRepository.topCommonEntries(limit)
            }
        }
        val fastStore = object : UserNGramRepository by store {
            override fun predict(locale: String, prefix: String, limit: Int): List<UserNGramStore.Prediction> {
                if (locale == "en") ready.countDown()
                return listOf(UserNGramStore.Prediction("bin", 4, 1))
            }
        }
        val controller = testController(mapOf(Locale.GERMAN to dictionary, Locale.ENGLISH to fakeRepository), database = fastStore)
        try {
            controller.publishNextWordPredictions("ich")
            assertTrue(entered.await(2, TimeUnit.SECONDS))
            assertTrue(sortingThread !== Thread.currentThread())
            assertTrue(ready.await(2, TimeUnit.SECONDS))
            shadowOf(Looper.getMainLooper()).idleFor(controller.epochCoordinator.computeDeadlineMs, TimeUnit.MILLISECONDS)
            assertEquals(listOf("bin"), controller.currentSuggestions().map { it.candidate })
        } finally {
            release.countDown()
        }
    }

    @Test
    fun finishInputWithoutViewDropsBlockedPredictionCursorAndLearningContext() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val finished = CountDownLatch(1)
        val blocked = object : UserNGramRepository by store {
            override fun predict(locale: String, prefix: String, limit: Int): List<UserNGramStore.Prediction> {
                entered.countDown()
                release.await(3, TimeUnit.SECONDS)
                finished.countDown()
                return listOf(UserNGramStore.Prediction("late", 12, 1))
            }
        }
        val controller = testController(mapOf(Locale.GERMAN to fakeRepository), database = blocked)
        typeWord(controller, "alt")
        pressSpace(controller)
        val epoch = controller.epochCoordinator.currentEpoch
        try {
            assertTrue(entered.await(2, TimeUnit.SECONDS))
            controller.onCursorMoved(emptyInputConnection())
            controller.onInputFinished()
            assertTrue(controller.epochCoordinator.currentEpoch > epoch)
            snapshots.clear()
        } finally {
            release.countDown()
        }
        assertTrue(finished.await(2, TimeUnit.SECONDS))
        shadowOf(Looper.getMainLooper()).idleFor(300, TimeUnit.MILLISECONDS)
        assertTrue(controller.currentSuggestions().isEmpty())
        assertTrue(snapshots.isEmpty())
        typeWord(controller, "neu")
        pressSpace(controller)
        controller.flushNextWordLearningForTests()
        assertTrue(store.predict("de", "alt", 3).isEmpty())
    }

    @Test
    fun neuralCorrectionsReorderActiveLanguageCandidatesWithCompoundSuggestionsDisabled() {
        val de = dictionary("heute", "haus", "haut")
        val en = dictionary("today", "work", "word")
        val fr = dictionary("bonjour", "parle", "parla")
        val it = dictionary("oggi", "santo", "santa")
        val sets = listOf(
            Triple(mapOf(Locale.ENGLISH to en, Locale.FRENCH to fr), "today", "worx"),
            Triple(mapOf(Locale.FRENCH to fr, Locale.ENGLISH to en), "bonjour", "parlx"),
            Triple(mapOf(Locale.ITALIAN to it), "oggi", "santx"),
            Triple(mapOf(Locale.GERMAN to de, Locale.ENGLISH to en, Locale.FRENCH to fr), "bonjour", "parlx"),
            Triple(mapOf(Locale.GERMAN to de, Locale.ENGLISH to en, Locale.FRENCH to fr), "today", "worx"),
            Triple(mapOf(Locale.GERMAN to de, Locale.ENGLISH to en, Locale.FRENCH to fr), "heute", "haux")
        )
        for ((repositories, contextWord, typo) in sets) {
            val called = CountDownLatch(1)
            var observed: AnalysisSessionContext? = null
            var expected = emptyList<String>()
            val model = object : ContextLanguageModelReranker by NoOpContextLanguageModelReranker {
                override val isReady = true
                override fun rerankCandidates(
                    session: AnalysisSessionContext, typed: String,
                    candidates: List<WordCorrectionCandidate>, deadlineMs: Long
                ): List<WordCorrectionCandidate> {
                    observed = session
                    expected = candidates.reversed().map { it.word }
                    called.countDown()
                    return candidates.reversed().map { it.copy(confidence = 1.0, keyboardPlausible = true) }
                }
            }
            val controller = testController(repositories, model)
            snapshots.clear()
            typeWord(controller, contextWord)
            pressSpace(controller)
            typeWord(controller, typo)
            assertTrue("No correction for $typo: ${controller.currentSuggestions()}", called.await(2, TimeUnit.SECONDS))
            val language = repositories.entries.single { it.value.isKnownWord(contextWord) }.key
            assertEquals(language, observed?.locale)
            assertEquals(repositories.keys - language, observed?.extraLocales?.toSet())
            assertEquals(contextWord, observed?.precedingText)
            assertEquals(expected, waitForSuggestionCandidates(*expected.toTypedArray()).map { it.candidate })
            controller.onInputFinished()
        }
    }

    @Test
    fun mixedEnglishCorrectionPrefersRecentFrenchPartnerAndRejectsInventedCandidates() {
        val entered = CountDownLatch(1)
        var observed: AnalysisSessionContext? = null
        var originals = emptyList<String>()
        val model = object : ContextLanguageModelReranker by NoOpContextLanguageModelReranker {
            override val isReady = true
            override fun rerankCandidates(
                session: AnalysisSessionContext, typed: String,
                candidates: List<WordCorrectionCandidate>, deadlineMs: Long
            ): List<WordCorrectionCandidate> {
                observed = session
                originals = candidates.map { it.word }
                entered.countDown()
                return candidates.map { it.copy(word = "invented") }
            }
        }
        val controller = testController(
            mapOf(
                Locale.GERMAN to dictionary("heute"),
                Locale.ENGLISH to dictionary("today", "work", "word"),
                Locale.FRENCH to dictionary("bonjour")
            ), model
        )
        typeWord(controller, "bonjour")
        pressSpace(controller)
        typeWord(controller, "today")
        pressSpace(controller)
        typeWord(controller, "worx")
        assertTrue(entered.await(2, TimeUnit.SECONDS))
        assertEquals(Locale.ENGLISH, observed?.locale)
        assertEquals(listOf(Locale.FRENCH, Locale.GERMAN), observed?.extraLocales)
        assertEquals("bonjour today", observed?.precedingText)
        assertEquals(originals, waitForSuggestionCandidates(*originals.toTypedArray()).map { it.candidate })
    }

    @Test
    fun switchingEditorBeforeCorrectionReturnsRejectsIdenticalToken() {
        var editor = 1L
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val finished = CountDownLatch(1)
        val model = object : ContextLanguageModelReranker by NoOpContextLanguageModelReranker {
            override val isReady = true
            override fun rerankCandidates(
                session: AnalysisSessionContext, typed: String,
                candidates: List<WordCorrectionCandidate>, deadlineMs: Long
            ): List<WordCorrectionCandidate> {
                entered.countDown()
                release.await(3, TimeUnit.SECONDS)
                finished.countDown()
                return candidates.reversed()
            }
        }
        val controller = testController(mapOf(Locale.ENGLISH to dictionary("work", "word")), model, editor = { editor })
        typeWord(controller, "worx")
        try {
            assertTrue(entered.await(2, TimeUnit.SECONDS))
            editor++
            snapshots.clear()
        } finally {
            release.countDown()
        }
        assertTrue(finished.await(2, TimeUnit.SECONDS))
        shadowOf(Looper.getMainLooper()).idleFor(200, TimeUnit.MILLISECONDS)
        assertTrue(snapshots.isEmpty())
        assertTrue(controller.currentSuggestions().isEmpty())
    }

    private fun dictionary(vararg words: String) = FakeDictionaryRepository().apply {
        isReady = true
        words.forEachIndexed { index, word -> addTestEntry(word, 240 - index * 10) }
    }

    private fun testController(
        dictionaries: Map<Locale, DictionaryRepository>,
        model: ContextLanguageModelReranker = NoOpContextLanguageModelReranker,
        database: UserNGramRepository = store,
        editor: () -> Long = { 1L }
    ): SuggestionController {
        val context = RuntimeEnvironment.getApplication()
        return SuggestionController(
            context, context.assets,
            settingsProvider = { SuggestionSettings(neuralLmRerankEnabled = true, compoundSuggestionsEnabled = false) },
            onSuggestionsUpdated = { snapshots.add(it) },
            currentLocale = dictionaries.keys.first(),
            dictionaryRepositoryFactory = { _, _, _, language, _ -> dictionaries.getValue(language) },
            activeSuggestionLocalesProvider = { dictionaries.keys.drop(1) },
            nextWordPredictorOverride = NextWordPredictor(database),
            contextLmReranker = model,
            editorSessionGenerationProvider = editor
        ).also { controllers.add(it) }
    }

    private fun newController(settings: SuggestionSettings = SuggestionSettings()): SuggestionController {
        val context = RuntimeEnvironment.getApplication()
        return SuggestionController(
            context = context,
            assets = context.assets,
            settingsProvider = { settings },
            onSuggestionsUpdated = { snapshots.add(it) },
            currentLocale = Locale.GERMANY,
            dictionaryRepositoryFactory = { _, _, _, _, _ -> fakeRepository },
            nextWordPredictorOverride = NextWordPredictor(store)
        ).also { controllers.add(it) }
    }

    private var typedWord = ""

    private fun boundaryEditor(): ReplacementEditor {
        val editor = ReplacementEditor(RuntimeEnvironment.getApplication(), typedWord)
        typedWord = ""
        return editor
    }

    private fun typeWord(controller: SuggestionController, word: String) {
        typedWord = word
        word.forEach { ch ->
            controller.onCharacterCommitted(ch.toString(), null)
        }
    }

    private fun waitForSuggestionCandidates(
        vararg candidates: String,
        expectedFirstKind: SuggestionKind? = null
    ): List<SuggestionResult> {
        val expected = candidates.toList()
        repeat(200) {
            shadowOf(Looper.getMainLooper()).idle()
            snapshots.lastOrNull()?.let { latest ->
                val kindMatches = expectedFirstKind == null || latest.firstOrNull()?.kind == expectedFirstKind
                if (latest.map { it.candidate } == expected && kindMatches) {
                    return latest
                }
            }
            Thread.sleep(10)
        }
        shadowOf(Looper.getMainLooper()).idle()
        return snapshots.last()
    }

    private fun pressSpace(controller: SuggestionController) {
        assertTrue(controller.onBoundaryKey(KeyEvent.KEYCODE_SPACE, null, boundaryEditor()).committed)
    }

    private fun pressSemicolon(controller: SuggestionController) {
        assertTrue(controller.onBoundaryKey(KeyEvent.KEYCODE_SEMICOLON, keyEvent(KeyEvent.KEYCODE_SEMICOLON), boundaryEditor()).committed)
    }

    private fun pressPeriod(controller: SuggestionController) {
        assertTrue(controller.onBoundaryKey(KeyEvent.KEYCODE_PERIOD, keyEvent(KeyEvent.KEYCODE_PERIOD), boundaryEditor()).committed)
    }

    private fun keyEvent(keyCode: Int): KeyEvent {
        val character = when (keyCode) {
            KeyEvent.KEYCODE_SEMICOLON -> ';'
            KeyEvent.KEYCODE_PERIOD -> '.'
            else -> null
        }
        val event = character?.let {
            KeyCharacterMap.load(KeyCharacterMap.VIRTUAL_KEYBOARD)
                .getEvents(charArrayOf(it))
                ?.firstOrNull { generated -> generated.action == KeyEvent.ACTION_DOWN }
        }
        return event ?: KeyEvent(
            0L,
            0L,
            KeyEvent.ACTION_DOWN,
            keyCode,
            0,
            0,
            KeyCharacterMap.VIRTUAL_KEYBOARD,
            0
        )
    }

    private fun emptyInputConnection(): InputConnection {
        return Proxy.newProxyInstance(
            InputConnection::class.java.classLoader,
            arrayOf(InputConnection::class.java)
        ) { _, method, _ ->
            when (method.name) {
                "getTextBeforeCursor", "getTextAfterCursor" -> ""
                else -> null
            }
        } as InputConnection
    }
}
