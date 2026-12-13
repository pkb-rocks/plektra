package rocks.pkb.plektra.core.suggestions

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import rocks.pkb.plektra.dictionaries.InstalledModel
import rocks.pkb.plektra.dictionaries.ModelDownloadResult
import rocks.pkb.plektra.dictionaries.ModelRepositoryManager
import java.io.File
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit

class MultiLanguageOnnxLmRerankerTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private open class FakeManagedReranker(
        val modelId: String,
        val tag: String
    ) : MultiLanguageOnnxLmReranker.ManagedReranker {
        override var isReady: Boolean = false
        var loadCount: Int = 0
        var closeCount: Int = 0
        var rerankCalls: Int = 0
        var nextWordCalls: Int = 0

        override fun load(): Boolean {
            loadCount++
            isReady = true
            return true
        }

        override fun rerankCandidates(
            session: AnalysisSessionContext,
            typed: String,
            candidates: List<WordCorrectionCandidate>,
            deadlineMs: Long
        ): List<WordCorrectionCandidate> {
            rerankCalls++
            return candidates.map { it.copy(word = "${it.word}_$tag") }
        }

        override fun predictNextWords(
            session: AnalysisSessionContext,
            maxSuggestions: Int,
            multiWordPolicy: MultiWordSlotPolicy,
            deadlineMs: Long
        ): List<SuggestionResult> {
            nextWordCalls++
            return listOf(
                SuggestionResult(
                    candidate = "pred_$tag",
                    distance = 0,
                    score = 100.0,
                    source = SuggestionSource.MAIN
                )
            )
        }

        override fun close() {
            closeCount++
            isReady = false
        }
    }

    private fun installFakeModel(root: File, id: String, languages: List<String>) {
        val dir = File(root, id).apply { mkdirs() }
        File(dir, "tokenizer.json").writeText("{}")
        File(dir, "model_stateless_int8.onnx").writeBytes("onnx-$id".toByteArray())
        val langsJson = languages.joinToString(",") { "\"$it\"" }
        File(dir, "model_meta.json").writeText("""{"model_id":"$id","languages":[$langsJson]}""")
    }

    private fun session(locale: Locale) = AnalysisSessionContext(
        sessionId = "s1",
        locale = locale,
        extraLocales = listOf(if (locale == Locale.ENGLISH) Locale.GERMAN else Locale.ENGLISH),
        precedingText = "test "
    )

    private fun sampleCandidates() = listOf(
        WordCorrectionCandidate(
            word = "hello",
            distance = 1,
            score = 10.0,
            confidence = 0.8,
            origin = CandidateOrigin.FULL_SYMSPELL,
            keyboardPlausible = true
        )
    )

    @Test
    fun onlyActivePartnersEnableBilingualModelsEvenWhenAlreadyLoaded() {
        val root = tempFolder.newFolder("languages")
        installFakeModel(root, "de_en", listOf("de", "en"))
        val de = Locale.GERMAN
        val en = Locale.ENGLISH
        val fr = Locale.FRENCH
        MultiLanguageOnnxLmReranker(root, rerankerFactory = { FakeManagedReranker(it.id, it.id) }).use { router ->
            assertFalse(router.loadForLocale(de))
            assertTrue(router.loadForLocale(de, listOf(en)))
            val single = AnalysisSessionContext("single", de)
            fun next(request: AnalysisSessionContext) = router.predictNextWords(request, 1, MultiWordSlotPolicy(), 65)
            assertTrue(next(single).isEmpty())
            for (id in listOf("de", "en", "fr", "fr_en")) installFakeModel(root, id, id.split('_'))
            router.refreshCatalog()
            assertEquals(listOf("en"), router.modelsForInputStyle(listOf(en)))
            assertEquals(listOf("de", "fr"), router.modelsForInputStyle(listOf(de, fr)))
            assertEquals(listOf("de_en", "fr_en"), router.modelsForInputStyle(listOf(de, en, fr)))
            assertTrue(router.loadForLocale(de))
            assertEquals("pred_de", next(single).single().candidate)
            assertEquals("pred_de_en", next(single.copy(extraLocales = listOf(en))).single().candidate)
            assertEquals("pred_de", next(single).single().candidate)
        }
    }

    @Test
    fun routesByLocaleAndFallsBackCleanlyForUnsupportedLanguages() {
        val root = tempFolder.newFolder("lm_routing")
        installFakeModel(root, "de_en", listOf("de", "en"))
        installFakeModel(root, "fr_en", listOf("fr", "en"))

        val created = mutableMapOf<String, FakeManagedReranker>()
        val requestedAsync = mutableListOf<String>()
        val router = MultiLanguageOnnxLmReranker(
            modelsRootDir = root,
            maxLoadedModels = 2,
            onModelLoadRequested = { requestedAsync.add(it) },
            rerankerFactory = { installed: InstalledModel ->
                FakeManagedReranker(installed.id, installed.id).also { created[installed.id] = it }
            }
        )

        router.refreshCatalog()
        assertTrue(router.isReady)

        // Hot path before load: triggers async load request once and returns Phase-1 untouched
        val preLoad = router.rerankCandidates(session(Locale.FRENCH), "bonjur", sampleCandidates(), 60L)
        assertEquals("hello", preLoad[0].word)
        assertEquals(listOf("fr_en"), requestedAsync)

        // Load French & German
        assertTrue(router.loadForLocale(Locale.FRENCH, listOf(Locale.ENGLISH)))
        assertTrue(router.loadForLocale(Locale.GERMAN, listOf(Locale.ENGLISH)))

        // French routes to fr_en
        val frOut = router.rerankCandidates(session(Locale.FRENCH), "bonjur", sampleCandidates(), 60L)
        assertEquals("hello_fr_en", frOut[0].word)

        // German routes to de_en
        val deOut = router.predictNextWords(session(Locale.GERMAN), 3, MultiWordSlotPolicy(enabled = false), 60L)
        assertEquals("pred_de_en", deOut[0].candidate)

        // English routes to de_en (secondary match)
        val enOut = router.predictNextWords(session(Locale.ENGLISH), 3, MultiWordSlotPolicy(enabled = false), 60L)
        assertEquals("pred_de_en", enOut[0].candidate)

        // Japanese has no installed model -> 0 ms clean fallback
        val jaOut = router.rerankCandidates(session(Locale.JAPANESE), "konnichiwa", sampleCandidates(), 60L)
        assertEquals("hello", jaOut[0].word)
        assertTrue(router.predictNextWords(session(Locale.JAPANESE), 3, MultiWordSlotPolicy(enabled = false), 60L).isEmpty())

        router.close()
        assertFalse(router.isReady)
        assertEquals(1, created["fr_en"]?.closeCount)
        assertEquals(1, created["de_en"]?.closeCount)
    }

    @Test
    fun lruEvictsOldestSessionWhenMaxLoadedExceeded() {
        val root = tempFolder.newFolder("lm_lru")
        installFakeModel(root, "de_en", listOf("de", "en"))
        installFakeModel(root, "fr_en", listOf("fr", "en"))
        installFakeModel(root, "it_en", listOf("it", "en"))

        val created = mutableMapOf<String, FakeManagedReranker>()
        val router = MultiLanguageOnnxLmReranker(
            modelsRootDir = root,
            maxLoadedModels = 2,
            rerankerFactory = { installed ->
                FakeManagedReranker(installed.id, installed.id).also { created[installed.id] = it }
            }
        )

        assertTrue(router.loadForLocale(Locale.GERMAN, listOf(Locale.ENGLISH)))
        assertTrue(router.loadForLocale(Locale.FRENCH, listOf(Locale.ENGLISH)))
        assertEquals(setOf("de_en", "fr_en"), router.loadedModelIds())

        // Touch German so French becomes least-recently-used
        router.predictNextWords(session(Locale.GERMAN), 1, MultiWordSlotPolicy(enabled = false), 60L)

        // Loading Italian should evict French
        assertTrue(router.loadForLocale(Locale.ITALIAN, listOf(Locale.ENGLISH)))
        assertEquals(setOf("de_en", "it_en"), router.loadedModelIds())
        assertEquals(1, created["fr_en"]?.closeCount)
        assertEquals(0, created["de_en"]?.closeCount)

        router.close()
    }

    @Test
    fun reloadAvailableModelsEvictsDeletedModel() {
        val root = tempFolder.newFolder("lm_reload")
        installFakeModel(root, "es_en", listOf("es", "en"))

        val created = mutableMapOf<String, FakeManagedReranker>()
        val router = MultiLanguageOnnxLmReranker(
            modelsRootDir = root,
            rerankerFactory = { installed ->
                FakeManagedReranker(installed.id, installed.id).also { created[installed.id] = it }
            }
        )

        assertTrue(router.loadForLocale(Locale.forLanguageTag("es"), listOf(Locale.ENGLISH)))
        assertEquals(setOf("es_en"), router.loadedModelIds())

        // Delete es_en on disk and reload
        File(root, "es_en").deleteRecursively()
        router.reloadAvailableModels()
        assertTrue(router.loadedModelIds().isEmpty())
        assertFalse(router.isReady)
        assertEquals(1, created["es_en"]?.closeCount)

        router.close()
    }

    @Test
    fun dutchClosedCompoundSplitsCleanlyAsValidCompound() {
        val nlDict = FakeDictionaryRepository().apply {
            isReady = true
            addTestEntry("ziekenhuis", 12000)
            addTestEntry("bezoek", 10000)
            addTestEntry("arbeid", 9000)
            addTestEntry("markt", 11000)
        }
        val analyzer = GermanCompoundAnalyzer(primaryRepositoryProvider = { nlDict })

        val exact = analyzer.analyzeWord(
            word = "ziekenhuisbezoek",
            session = AnalysisSessionContext(sessionId = "nl1", locale = Locale.forLanguageTag("nl-NL"))
        )
        assertEquals(WordVerdict.VALID_COMPOUND, exact.verdict)

        val fugen = analyzer.analyzeWord(
            word = "arbeidsmarkt",
            session = AnalysisSessionContext(sessionId = "nl2", locale = Locale.forLanguageTag("nl-NL"))
        )
        assertEquals(WordVerdict.VALID_COMPOUND, fugen.verdict)
    }

    @Test
    fun cleanWordRegexAcceptsCyrillicAndEuropeanDiacritics() {
        val validWords = listOf(
            "привет", "хорошо", "сегодня",
            "été", "français", "l'homme",
            "perché", "più", "l'amico",
            "mañana", "español",
            "não", "você",
            "dziękuję", "żółć",
            "teşekkür", "straße", "don't"
        )
        for (word in validWords) {
            assertTrue("Expected CLEAN_WORD_REGEX to accept '$word'", OnnxLmReranker.CLEAN_WORD_REGEX.matches(word))
        }
        assertFalse(OnnxLmReranker.CLEAN_WORD_REGEX.matches("123"))
        assertFalse(OnnxLmReranker.CLEAN_WORD_REGEX.matches("hello!"))
    }

    @Test
    fun multilingualContextSelectsActivePartnerAndPreservesAmbiguousStyleOrder() {
        val root = tempFolder.newFolder()
        val active = listOf(Locale.GERMAN, Locale.ENGLISH, Locale.FRENCH)
        val dictionaries = active.zip(listOf("heute", "really", "bonjour")).map { (locale, word) ->
            locale to FakeDictionaryRepository().apply {
                isReady = true
                addTestEntry(word, 100)
                addTestEntry("meeting", 100)
            }
        }
        assertEquals(active, predictionLocales("meeting", dictionaries))
        installFakeModel(root, "de_en", listOf("de", "en"))
        installFakeModel(root, "fr_en", listOf("fr", "en"))
        val router = MultiLanguageOnnxLmReranker(root, rerankerFactory = { FakeManagedReranker(it.id, it.id) })
        router.use {
            assertTrue(it.loadForLocale(Locale.ENGLISH, listOf(Locale.FRENCH)))
            assertEquals(setOf("fr_en"), it.loadedModelIds())
            assertEquals(listOf("fr_en"), it.modelsForInputStyle(listOf(Locale.ENGLISH, Locale.FRENCH)))
            assertEquals(listOf("de_en", "fr_en"), it.modelsForInputStyle(active))
            assertTrue(it.loadForLocale(Locale.GERMAN, listOf(Locale.ENGLISH)))
            val examples = mapOf("heute really" to "de_en", "bonjour" to "fr_en", "bonjour meeting really" to "fr_en")
            for ((text, expected) in examples) {
                val order = predictionLocales(text, dictionaries)
                val request = AnalysisSessionContext("mix", order.first(), order.drop(1), text)
                assertEquals("pred_$expected", it.predictNextWords(request, 3, MultiWordSlotPolicy(), 60).single().candidate)
                assertEquals("hello_$expected", it.rerankCandidates(request, "helo", sampleCandidates(), 60).single().word)
            }
        }
    }

    @Test
    fun failedModelStaysOfflineUntilReplacementAndDoesNotPoisonOtherLanguages() {
        val root = tempFolder.newFolder()
        installFakeModel(root, "de_en", listOf("de", "en"))
        installFakeModel(root, "fr_en", listOf("fr", "en"))
        val requested = mutableListOf<String>()
        var attempts = 0
        val router = MultiLanguageOnnxLmReranker(root, onModelLoadRequested = { requested.add(it) }, rerankerFactory = {
            if (it.id == "fr_en" && ++attempts == 1) error("bad package")
            FakeManagedReranker(it.id, it.id)
        })
        router.use {
            assertFalse(it.loadForLocale(Locale.FRENCH, listOf(Locale.ENGLISH)))
            assertTrue(it.loadForLocale(Locale.GERMAN, listOf(Locale.ENGLISH)))
            repeat(10) { _ ->
                assertTrue(it.predictNextWords(session(Locale.FRENCH), 3, MultiWordSlotPolicy(), 65).isEmpty())
                assertFalse(it.reloadAvailableModels(Locale.FRENCH, listOf(Locale.ENGLISH)))
            }
            assertTrue(requested.isEmpty())
            assertEquals(1, attempts)
            assertTrue(it.predictNextWords(session(Locale.GERMAN), 3, MultiWordSlotPolicy(), 65).isNotEmpty())
            File(root, "fr_en/model_stateless_int8.onnx").appendText("repaired")
            assertTrue(it.reloadAvailableModels(Locale.FRENCH, listOf(Locale.ENGLISH)))
            assertEquals(2, attempts)
        }
    }

    @Test
    fun uninstallDuringLoadDiscardsSessionWithoutHoldingLookupLock() {
        val root = tempFolder.newFolder()
        installFakeModel(root, "fr_en", listOf("fr", "en"))
        val started = CountDownLatch(1)
        val resume = CountDownLatch(1)
        val slow = object : FakeManagedReranker("fr_en", "old") {
            override fun load(): Boolean {
                started.countDown()
                check(resume.await(5, TimeUnit.SECONDS))
                return super.load()
            }
        }
        MultiLanguageOnnxLmReranker(root, rerankerFactory = { slow }).use { router ->
            val loading = FutureTask { router.loadForLocale(Locale.FRENCH, listOf(Locale.ENGLISH)) }
            Thread(loading).start()
            try {
                assertTrue(started.await(2, TimeUnit.SECONDS))
                assertTrue(ModelRepositoryManager.deleteModel(root, "fr_en"))
                assertTrue(router.refreshCatalog().isEmpty())
                assertFalse(router.isReady)
            } finally {
                resume.countDown()
            }
            assertFalse(loading.get(2, TimeUnit.SECONDS))
            assertEquals(1, slow.closeCount)
            assertTrue(router.loadedModelIds().isEmpty())
        }
    }

    @Test
    fun replacingPackageDuringPredictionDiscardsOldResult() {
        val root = tempFolder.newFolder()
        installFakeModel(root, "fr_en", listOf("fr", "en"))
        val started = CountDownLatch(1)
        val resume = CountDownLatch(1)
        val old = object : FakeManagedReranker("fr_en", "old") {
            override fun predictNextWords(
                session: AnalysisSessionContext,
                maxSuggestions: Int,
                multiWordPolicy: MultiWordSlotPolicy,
                deadlineMs: Long
            ): List<SuggestionResult> {
                started.countDown()
                check(resume.await(5, TimeUnit.SECONDS))
                return super.predictNextWords(session, maxSuggestions, multiWordPolicy, deadlineMs)
            }
        }
        MultiLanguageOnnxLmReranker(root, rerankerFactory = { old }).use { router ->
            assertTrue(router.loadForLocale(Locale.FRENCH, listOf(Locale.ENGLISH)))
            val prediction = FutureTask {
                router.predictNextWords(session(Locale.FRENCH), 3, MultiWordSlotPolicy(), 1000)
            }
            Thread(prediction).start()
            try {
                assertTrue(started.await(2, TimeUnit.SECONDS))
                File(root, "fr_en/model_stateless_int8.onnx").appendText("next version")
                router.refreshCatalog()
            } finally {
                resume.countDown()
            }
            assertTrue(prediction.get(2, TimeUnit.SECONDS).isEmpty())
            assertEquals(1, old.closeCount)
        }
    }

    @Test
    fun disableAndBroadcastInvalidatePendingImeLoadsAndCloseExactlyOnce() {
        val root = tempFolder.newFolder()
        installFakeModel(root, "fr_en", listOf("fr", "en"))
        val started = CountDownLatch(1)
        val resume = CountDownLatch(1)
        val closed = CountDownLatch(1)
        val slow = object : FakeManagedReranker("fr_en", "old") {
            override fun load(): Boolean {
                started.countDown()
                check(resume.await(5, TimeUnit.SECONDS))
                return super.load()
            }
            override fun close() {
                super.close()
                closed.countDown()
            }
        }
        var preparations = 0
        val refreshed = CountDownLatch(1)
        val ime = ImeOnnxLmReranker(prepareModels = {
            if (++preparations == 2) refreshed.countDown()
            root
        }, createRouter = { dir, callback ->
            MultiLanguageOnnxLmReranker(dir, onModelLoadRequested = callback, rerankerFactory = { slow })
        })
        ime.use {
            it.update(emptyList(), modelsChanged = true)
            assertEquals(0, preparations)
            it.update(listOf(Locale.FRENCH, Locale.ENGLISH))
            try {
                assertTrue(started.await(2, TimeUnit.SECONDS))
                it.update(emptyList())
                assertFalse(it.isReady)
                assertTrue(it.predictNextWords(session(Locale.FRENCH), 3, MultiWordSlotPolicy(), 65).isEmpty())
                assertTrue(ModelRepositoryManager.deleteModel(root, "fr_en"))
                it.update(listOf(Locale.FRENCH, Locale.ENGLISH), modelsChanged = true)
            } finally {
                resume.countDown()
            }
            assertTrue(closed.await(2, TimeUnit.SECONDS))
            assertTrue(refreshed.await(2, TimeUnit.SECONDS))
            assertEquals(1, slow.closeCount)
            assertFalse(it.isReady)
        }
        ime.update(listOf(Locale.FRENCH))
        assertFalse(ime.isReady)
    }

    private fun realBundle(id: String): File {
        val configured = System.getenv("PLEKTRA_LM_BUNDLES_DIR")?.takeIf { it.isNotBlank() }
        val dir = configured?.let(::File) ?: listOf(
            File(".local-work/multilang-lm/bundles"), File("../.local-work/multilang-lm/bundles")
        ).firstOrNull { it.isDirectory }
        val bundle = File(dir, "plektra_lm_$id.zip")
        if (configured == null) assumeTrue("Local $id bundle not present", bundle.isFile)
        assertTrue("Missing $bundle", bundle.isFile)
        return bundle
    }

    @Test
    fun endToEndRealItalianZipBundleInstallAndOnnxInference() {
        val bundleZip = realBundle("it_en")
        val modelsRoot = tempFolder.newFolder("e2e_it_models")
        val sha = ModelRepositoryManager.calculateSha256(bundleZip)
        val installResult = ModelRepositoryManager.installModelZip(bundleZip, modelsRoot, "it_en", sha)
        assertEquals(ModelDownloadResult.Success("it_en"), installResult)

        val router = MultiLanguageOnnxLmReranker(modelsRootDir = modelsRoot, maxLoadedModels = 2)
        try {
            assertTrue(router.loadForLocale(Locale.ITALIAN, listOf(Locale.ENGLISH)))
            assertTrue(router.isReady)

            val itSession = AnalysisSessionContext(
                sessionId = "e2e-it",
                locale = Locale.ITALIAN,
                extraLocales = listOf(Locale.ENGLISH),
                precedingText = "Ciao, come stai oggi? Io vado a"
            )
            val preds = router.predictNextWords(itSession, 3, MultiWordSlotPolicy(enabled = false), deadlineMs = 250L)
            assertTrue("Expected real Italian ONNX next-word predictions, got empty", preds.isNotEmpty())
        } finally {
            router.close()
        }
    }

    @Test
    fun endToEndRealRussianCyrillicZipBundleInstallAndOnnxInference() {
        val bundleZip = realBundle("ru_en")
        val modelsRoot = tempFolder.newFolder("e2e_ru_models")
        val sha = ModelRepositoryManager.calculateSha256(bundleZip)
        val installResult = ModelRepositoryManager.installModelZip(bundleZip, modelsRoot, "ru_en", sha)
        assertEquals(ModelDownloadResult.Success("ru_en"), installResult)

        val router = MultiLanguageOnnxLmReranker(modelsRootDir = modelsRoot, maxLoadedModels = 2)
        try {
            assertTrue(router.loadForLocale(Locale.forLanguageTag("ru-RU"), listOf(Locale.ENGLISH)))
            assertTrue(router.isReady)

            val ruSession = AnalysisSessionContext(
                sessionId = "e2e-ru",
                locale = Locale.forLanguageTag("ru-RU"),
                extraLocales = listOf(Locale.ENGLISH),
                precedingText = "Привет, как у тебя сегодня"
            )
            val preds = router.predictNextWords(ruSession, 3, MultiWordSlotPolicy(enabled = false), deadlineMs = 250L)
            assertTrue("Expected real Russian Cyrillic ONNX predictions, got empty", preds.isNotEmpty())
            assertTrue(
                "Expected at least one Cyrillic prediction, got: ${preds.map { it.candidate }}",
                preds.any { pred -> pred.candidate.any { ch -> Character.UnicodeBlock.of(ch) == Character.UnicodeBlock.CYRILLIC } }
            )
        } finally {
            router.close()
        }
    }
}
