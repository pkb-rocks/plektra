package rocks.pkb.plektra.core.suggestions

import android.view.KeyEvent
import android.view.inputmethod.BaseInputConnection
import android.view.inputmethod.ExtractedText
import android.view.inputmethod.ExtractedTextRequest
import android.view.inputmethod.SurroundingText
import rocks.pkb.plektra.SettingsManager
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import rocks.pkb.plektra.inputmethod.AutoCorrector
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.util.Locale

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class AutoReplaceControllerLogicTest {

    @Test
    fun testSplitApostropheWord() {
        // Italienische Elisionen
        // "l'amico" -> prefix="l'", root="amico"
        val split1 = AutoReplaceController.splitApostropheWord("l'amico")
        assertNotNull("l'amico sollte gesplittet werden", split1)
        assertEquals("l'", split1!!.prefix)
        assertEquals("amico", split1.root)

        // Zu kurz (root < 3)
        val split2 = AutoReplaceController.splitApostropheWord("l'a")
        assertNull("Root zu kurz, sollte null sein", split2)

        // Kein Apostroph
        val split3 = AutoReplaceController.splitApostropheWord("hallo")
        assertNull(split3)
        
        // Typographischer Apostroph
        val split4 = AutoReplaceController.splitApostropheWord("l’amico")
        assertNotNull("l’amico sollte gesplittet werden", split4)
        assertEquals("l'", split4!!.prefix)

        val split5 = AutoReplaceController.splitApostropheWord("dell'amico")
        assertNotNull("dell'amico sollte gesplittet werden", split5)
        assertEquals("dell'", split5!!.prefix)
        assertEquals("amico", split5.root)

        val split6 = AutoReplaceController.splitApostropheWord("nell'amico")
        assertNotNull("nell'amico sollte gesplittet werden", split6)
        assertEquals("nell'", split6!!.prefix)
        assertEquals("amico", split6.root)

        val split7 = AutoReplaceController.splitApostropheWord("rock'nroll")
        assertNull("Beliebige längere Präfixe sollten nicht als Elision behandelt werden", split7)
    }

    @Test
    fun testIsAccentOnlyVariant() {
        // "perche" vs "perché" -> true
        val res1 = AutoReplaceController.isAccentOnlyVariant("perche", "perché")
        assertEquals(true, res1)

        // Ligature variant should also be considered equivalent ("oeil" vs "œil")
        val resLigature = AutoReplaceController.isAccentOnlyVariant("oeil", "œil")
        assertEquals(true, resLigature)

        // "hallo" vs "halle" -> false (anderer Buchstabe)
        val res2 = AutoReplaceController.isAccentOnlyVariant("hallo", "halle")
        assertEquals(false, res2)
        
        // Identisch -> false (laut Implementierung)
        val res3 = AutoReplaceController.isAccentOnlyVariant("hallo", "hallo")
        assertEquals(false, res3)
    }

    @Test
    fun testStripAccents() {
        assertEquals("perche", AutoReplaceController.stripAccents("perché"))
        assertEquals("a", AutoReplaceController.stripAccents("á"))
        assertEquals("hallo", AutoReplaceController.stripAccents("hallo"))
    }

    @Test
    fun safeAutoReplaceRequiresCurrentWordEditDistanceCandidate() {
        val settings = SuggestionSettings(maxAutoReplaceDistance = 1)

        assertEquals(
            false,
            AutoReplaceController.isSafeAutoReplaceCandidate(
                input = "ich",
                lookupWord = "ich",
                candidate = SuggestionResult("bin", 0, 1.0, SuggestionSource.USER, SuggestionKind.NEXT_WORD),
                settings = settings,
                isOrthographicVariant = false
            )
        )

        assertEquals(
            false,
            AutoReplaceController.isSafeAutoReplaceCandidate(
                input = "hal",
                lookupWord = "hal",
                candidate = SuggestionResult("hallo", 0, 1.0, SuggestionSource.MAIN, SuggestionKind.CURRENT_WORD),
                settings = settings,
                isOrthographicVariant = false
            )
        )
    }

    @Test
    fun safeAutoReplaceAllowsRepeatedLetterInsertionButRejectsMorphology() {
        val settings = SuggestionSettings(maxAutoReplaceDistance = 1)

        assertEquals(
            true,
            AutoReplaceController.isSafeAutoReplaceCandidate(
                input = "wil",
                lookupWord = "wil",
                candidate = SuggestionResult("will", 1, 1.0, SuggestionSource.MAIN),
                settings = settings,
                isOrthographicVariant = false
            )
        )

        assertEquals(
            false,
            AutoReplaceController.isSafeAutoReplaceCandidate(
                input = "kaputte",
                lookupWord = "kaputte",
                candidate = SuggestionResult("kaputt", 1, 1.0, SuggestionSource.MAIN),
                settings = settings,
                isOrthographicVariant = false
            )
        )
    }

    @Test
    fun safeAutoReplaceRejectsAcronymCandidateForLowercaseInput() {
        val settings = SuggestionSettings(maxAutoReplaceDistance = 1)

        assertEquals(
            false,
            AutoReplaceController.isSafeAutoReplaceCandidate(
                input = "idk",
                lookupWord = "idk",
                candidate = SuggestionResult("IFK", 1, 1.0, SuggestionSource.MAIN),
                settings = settings,
                isOrthographicVariant = false
            )
        )
    }

    @Test
    fun safeAutoReplaceRejectsProperNounTypoForLowercaseInput() {
        val settings = SuggestionSettings(maxAutoReplaceDistance = 1)

        assertEquals(
            false,
            AutoReplaceController.isSafeAutoReplaceCandidate(
                input = "hallo",
                lookupWord = "hallo",
                candidate = SuggestionResult("Halle", 1, 1.0, SuggestionSource.MAIN),
                settings = settings,
                isOrthographicVariant = false
            )
        )
    }

    @Test
    fun safeAutoReplaceRejectsSameLengthFirstLetterSubstitution() {
        val settings = SuggestionSettings(maxAutoReplaceDistance = 1)

        assertEquals(
            false,
            AutoReplaceController.isSafeAutoReplaceCandidate(
                input = "ding",
                lookupWord = "ding",
                candidate = SuggestionResult("fing", 1, 1.0, SuggestionSource.MAIN),
                settings = settings,
                isOrthographicVariant = false
            )
        )

        assertEquals(
            true,
            AutoReplaceController.isSafeAutoReplaceCandidate(
                input = "fihg",
                lookupWord = "fihg",
                candidate = SuggestionResult("fing", 1, 1.0, SuggestionSource.MAIN),
                settings = settings,
                isOrthographicVariant = false
            )
        )
    }

    @Test
    fun safeAutoReplaceAllowsCaseOnlyVariant() {
        val settings = SuggestionSettings(maxAutoReplaceDistance = 1)

        assertEquals(true, AutoReplaceController.isCaseOnlyVariant("problem", "Problem"))
        assertEquals(
            true,
            AutoReplaceController.isSafeAutoReplaceCandidate(
                input = "problem",
                lookupWord = "problem",
                candidate = SuggestionResult("Problem", 0, 1.0, SuggestionSource.MAIN),
                settings = settings,
                isOrthographicVariant = false
            )
        )
    }

    @Test
    fun autoSubstitutionSkipsKnownWords() {
        AutoCorrector.loadCustomCorrections("de", """{"agree":"are"}""")

        val correction = AutoCorrector.processText(
            textBeforeCursor = "agree ",
            locale = "de",
            isKnownWord = { it.equals("agree", ignoreCase = true) }
        )

        assertNull(correction)
    }

    @Test
    fun customAutoSubstitutionOverridesKnownWordGuardAndPreservesCapitalization() {
        val context = RuntimeEnvironment.getApplication()
        SettingsManager.saveCustomAutoCorrections(context, "fr", mapOf("ca" to "ça"))
        SettingsManager.setAutoCorrectEnabledLanguages(context, setOf("fr"))
        AutoCorrector.loadCorrections(context.assets, context)

        val correction = AutoCorrector.processText(
            textBeforeCursor = "Ca ",
            locale = "fr",
            context = context,
            isKnownWord = { it.equals("ca", ignoreCase = true) }
        )

        assertNotNull(correction)
        assertEquals("Ca", correction!!.first)
        assertEquals("Ça", correction.second)
    }

    @Test
    fun customStandardLanguageCorrectionDoesNotRemoveBundledDefaults() {
        val context = RuntimeEnvironment.getApplication()
        SettingsManager.saveCustomAutoCorrections(context, "en", mapOf("teh" to "the"))
        SettingsManager.setAutoCorrectEnabledLanguages(context, setOf("en"))
        AutoCorrector.loadCorrections(context.assets, context)

        val correction = AutoCorrector.processText(
            textBeforeCursor = "Dont ",
            locale = "en",
            context = context,
            isKnownWord = { false }
        )

        assertNotNull(correction)
        assertEquals("Dont", correction!!.first)
        assertEquals("Don't", correction.second)
    }

    @Test
    fun explicitBundledSubstitutionsApplyAcrossLanguagesButRespectKnownWordGuard() {
        val context = RuntimeEnvironment.getApplication()
        SettingsManager.setAutoCorrectEnabledLanguages(context, setOf("en", "fr"))
        AutoCorrector.loadCorrections(context.assets, context)

        val germanKnownWords: (String) -> Boolean = { it.equals("im", ignoreCase = true) }

        val dontCorrection = AutoCorrector.processText(
            textBeforeCursor = "Dont ",
            locale = "de",
            context = context,
            isKnownWord = germanKnownWords
        )
        val caCorrection = AutoCorrector.processText(
            textBeforeCursor = "ca ",
            locale = "de",
            context = context,
            isKnownWord = germanKnownWords
        )
        val imCorrection = AutoCorrector.processText(
            textBeforeCursor = "im ",
            locale = "de",
            context = context,
            isKnownWord = germanKnownWords
        )

        assertNotNull(dontCorrection)
        assertEquals("Dont", dontCorrection!!.first)
        assertEquals("Don't", dontCorrection.second)
        assertNotNull(caCorrection)
        assertEquals("ca", caCorrection!!.first)
        assertEquals("ça", caCorrection.second)
        assertNull("Exact known German word 'im' must not be replaced", imCorrection)
    }

    @Test
    fun bundledFrenchAccentSubstitutionsCoverApostropheKnownWordsAndCommonAccents() {
        val context = RuntimeEnvironment.getApplication()
        SettingsManager.setAutoCorrectEnabledLanguages(context, setOf("fr"))
        AutoCorrector.loadCorrections(context.assets, context)

        val examples = mapOf(
            "jespere" to "j'espère",
            "paraitre" to "paraître",
            "epee" to "épée",
            "etre" to "être",
            "tres" to "très",
            "francais" to "français",
            "ecole" to "école",
            "probleme" to "problème",
            "Noel" to "Noël",
            "jai" to "j'ai",
            "daccord" to "d'accord",
            "quon" to "qu'on",
            "quelquun" to "quelqu'un",
            "aujourdhui" to "aujourd'hui",
            "quil" to "qu'il",
            "jusqua" to "jusqu'à",
            "lequipe" to "l'équipe",
            "premiere" to "première",
            "pres" to "près",
            "lhistoire" to "l'histoire",
            "detre" to "d'être",
            "sagit" to "s'agit",
            "cestadire" to "c'est-à-dire",
            "luimeme" to "lui-même",
            "recoit" to "reçoit",
            "theatre" to "théâtre",
            "leau" to "l'eau"
        )

        examples.forEach { (input, expected) ->
            val correction = AutoCorrector.processText(
                textBeforeCursor = "$input ",
                locale = "fr",
                context = context,
                isKnownWord = { it.equals(input, ignoreCase = true) }
            )

            assertNotNull("$input should be corrected", correction)
            assertEquals(input, correction!!.first)
            assertEquals(expected, correction.second)
        }
    }

    @Test
    fun rejectedReplacementNeverDeletesOrRetriesWithBarePunctuation() {
        for ((typed, corrected) in listOf("teh" to "the", "problem" to "Problem", "hellp" to "hello")) {
            for (acceptSecond in listOf(false, true)) {
                val used = mutableListOf<String>()
                val dictionary = FakeDictionaryRepository().apply {
                    isReady = true
                    addTestEntry(corrected, 240)
                }
                val repository = object : DictionaryRepository by dictionary {
                    override fun markUsed(word: String) { used.add(word) }
                }
                val controller = AutoReplaceController(
                    repository, SuggestionEngine(repository),
                    settingsProvider = { SuggestionSettings(autoReplaceOnSpaceEnter = true) },
                    exactReplacementProvider = { word, _ -> if (word == "teh") "the" else null }
                )
                val attempts = mutableListOf<String>()
                val editor = object : ReplacementEditor(RuntimeEnvironment.getApplication(), "Ask $typed") {
                    var deletes = 0
                    override fun deleteSurroundingText(beforeLength: Int, afterLength: Int): Boolean {
                        deletes++
                        return super.deleteSurroundingText(beforeLength, afterLength)
                    }
                    override fun commitText(text: CharSequence?, newCursorPosition: Int): Boolean {
                        attempts.add(text.toString())
                        return acceptSecond && attempts.size > 1 && super.commitText(text, newCursorPosition)
                    }
                }
                val tracker = CurrentWordTracker({}, {}).apply { setWord(typed) }
                val result = controller.handleBoundary(KeyEvent.KEYCODE_UNKNOWN, null, tracker, editor, '?')

                assertEquals("Ask $typed", editor.text)
                assertEquals(0, editor.deletes)
                assertEquals(listOf("$corrected?"), attempts)
                assertFalse(result.committed)
                assertFalse(result.replaced)
                assertNull(result.replacement)
                assertTrue(used.isEmpty())
                assertEquals(-1, BaseInputConnection.getComposingSpanStart(editor.field.text))
                editor.field.setText("Ask $corrected ")
                editor.field.setSelection(editor.field.length())
                assertFalse(controller.handleBackspaceUndo(KeyEvent.KEYCODE_DEL, editor))
            }
        }
    }

    @Test
    fun undoRequiresOriginalPositionAndNeverDeletesOnRejectedCommit() {
        val repository = FakeDictionaryRepository().apply { isReady = true }
        val controller = AutoReplaceController(
            repository, SuggestionEngine(repository),
            settingsProvider = { SuggestionSettings(autoReplaceOnSpaceEnter = true) },
            exactReplacementProvider = { _, _ -> "the" }
        )
        for (moved in listOf(false, true)) {
            val attempts = mutableListOf<String>()
            val editor = object : ReplacementEditor(RuntimeEnvironment.getApplication(), "the Ask teh") {
                override fun commitText(text: CharSequence?, newCursorPosition: Int): Boolean {
                    attempts.add(text.toString())
                    return attempts.size == 1 && super.commitText(text, newCursorPosition)
                }
            }
            val tracker = CurrentWordTracker({}, {}).apply { setWord("teh") }
            assertTrue(controller.handleBoundary(KeyEvent.KEYCODE_SPACE, null, tracker, editor).replaced)
            if (moved) editor.field.setSelection(4)
            assertFalse(controller.handleBackspaceUndo(KeyEvent.KEYCODE_DEL, editor))
            assertEquals("the Ask the ", editor.text)
            assertEquals(if (moved) listOf("the ") else listOf("the ", "teh"), attempts)
            assertNull(controller.consumeLastUndoOriginalWord())
            assertFalse(controller.handleBackspaceUndo(KeyEvent.KEYCODE_DEL, editor))
        }
    }

    @Test
    fun replacementUsesAbsoluteWindowOffsetAndRejectsUnsafeRanges() {
        val repository = FakeDictionaryRepository().apply { isReady = true }
        val controller = AutoReplaceController(
            repository, SuggestionEngine(repository),
            settingsProvider = { SuggestionSettings(autoReplaceOnSpaceEnter = true) },
            exactReplacementProvider = { _, _ -> "the" }
        )
        for (mode in listOf("window", "extracted", "unknown", "selected", "stale", "refused")) {
            val editor = object : ReplacementEditor(RuntimeEnvironment.getApplication(), "Ask teh now") {
                val regions = mutableListOf<Pair<Int, Int>>()
                var commits = 0
                override fun getSurroundingText(beforeLength: Int, afterLength: Int, flags: Int): SurroundingText {
                    val offset = if (mode == "extracted" || mode == "unknown") -1 else 4
                    return SurroundingText(if (mode == "stale") "ten" else "teh", if (mode == "selected") 1 else 3, 3, offset)
                }
                override fun getExtractedText(request: ExtractedTextRequest?, flags: Int): ExtractedText? {
                    if (mode == "unknown") return null
                    check(mode == "extracted")
                    return ExtractedText().apply {
                        text = " teh now"
                        startOffset = 3
                        selectionStart = 4
                        selectionEnd = 4
                    }
                }
                override fun setComposingRegion(start: Int, end: Int): Boolean {
                    regions.add(start to end)
                    return mode != "refused" && super.setComposingRegion(start, end)
                }
                override fun commitText(text: CharSequence?, newCursorPosition: Int): Boolean {
                    commits++
                    return super.commitText(text, newCursorPosition)
                }
            }
            editor.field.setSelection(7)
            val tracker = CurrentWordTracker({}, {}).apply { setWord("teh") }
            val result = controller.handleBoundary(KeyEvent.KEYCODE_UNKNOWN, null, tracker, editor, '?')
            val accepted = mode == "window" || mode == "extracted"
            assertEquals(mode, accepted, result.replaced)
            assertEquals(mode, accepted, result.committed)
            assertEquals(mode, if (accepted) "Ask the? now" else "Ask teh now", editor.text)
            assertEquals(mode, if (accepted) 1 else 0, editor.commits)
            assertEquals(mode, if (accepted || mode == "refused") listOf(4 to 7) else emptyList(), editor.regions)
        }
    }

    @Test
    fun formattedBoundaryIsPartOfTheSingleReplacementCommit() {
        val repository = FakeDictionaryRepository().apply { isReady = true }
        val controller = AutoReplaceController(
            repository, SuggestionEngine(repository),
            settingsProvider = {
                SuggestionSettings(autoReplaceOnSpaceEnter = true, frenchPunctuationSpacing = true, commaSpace = true)
            },
            exactReplacementProvider = { _, _ -> "été" }
        )
        for ((boundary, expected) in listOf('?' to "été\u202F?", ',' to "été, ", '\n' to "été\n")) {
            val editor = object : ReplacementEditor(RuntimeEnvironment.getApplication(), "cet ete") {
                val attempts = mutableListOf<String>()
                override fun commitText(text: CharSequence?, newCursorPosition: Int): Boolean {
                    attempts.add(text.toString())
                    return super.commitText(text, newCursorPosition)
                }
            }
            val tracker = CurrentWordTracker({}, {}).apply { setWord("ete") }
            val result = controller.handleBoundary(KeyEvent.KEYCODE_UNKNOWN, null, tracker, editor, boundary)
            assertTrue(result.replaced)
            assertEquals(listOf(expected), editor.attempts)
            assertEquals("cet $expected", editor.text)
            if (boundary == '\n') {
                assertTrue(controller.handleBackspaceUndo(KeyEvent.KEYCODE_DEL, editor))
                assertEquals("cet ete", editor.text)
            } else {
                assertFalse(controller.handleBackspaceUndo(KeyEvent.KEYCODE_DEL, editor))
                assertEquals("cet $expected", editor.text)
            }
        }
    }

    @Test
    fun exactReplacementRunsBeforeSuggestionSafetyChecks() {
        val context = RuntimeEnvironment.getApplication()
        val repository = FakeDictionaryRepository().apply {
            isReady = true
            addTestEntry("da", 255)
            addTestEntry("ca", 50)
        }
        val controller = AutoReplaceController(
            repository = repository,
            suggestionEngine = SuggestionEngine(repository),
            settingsProvider = {
                SuggestionSettings(
                    autoReplaceOnSpaceEnter = true,
                    maxAutoReplaceDistance = 1
                )
            },
            exactReplacementProvider = { word, _ ->
                if (word == "Ca") "Ça" else null
            }
        )
        val tracker = CurrentWordTracker(onWordChanged = {}, onWordReset = {})
        tracker.setWord("Ca")
        val inputConnection = ReplacementEditor(context, "Ca")

        val result = controller.handleBoundary(
            keyCode = KeyEvent.KEYCODE_SPACE,
            event = KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_SPACE),
            tracker = tracker,
            inputConnection = inputConnection
        )

        assertTrue(result.replaced)
        assertEquals("Ça ", inputConnection.text)
        assertEquals("Ça", result.replacement)
    }

    @Test
    fun exactReplacementRunsEvenWhenFuzzyAutoReplaceIsDisabled() {
        val context = RuntimeEnvironment.getApplication()
        val repository = FakeDictionaryRepository().apply {
            isReady = true
        }
        val controller = AutoReplaceController(
            repository = repository,
            suggestionEngine = SuggestionEngine(repository),
            settingsProvider = {
                SuggestionSettings(
                    autoReplaceOnSpaceEnter = false,
                    maxAutoReplaceDistance = 1
                )
            },
            exactReplacementProvider = { word, _ ->
                if (word == "tssst") "totallynewsubstitution" else null
            }
        )
        val tracker = CurrentWordTracker(onWordChanged = {}, onWordReset = {})
        tracker.setWord("tssst")
        val inputConnection = ReplacementEditor(context, "tssst")

        val result = controller.handleBoundary(
            keyCode = KeyEvent.KEYCODE_SPACE,
            event = KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_SPACE),
            tracker = tracker,
            inputConnection = inputConnection
        )

        assertTrue(result.replaced)
        assertEquals("totallynewsubstitution ", inputConnection.text)
        assertEquals("totallynewsubstitution", result.replacement)
    }

    @Test
    fun exactReplacementSupportsApostropheWords() {
        val context = RuntimeEnvironment.getApplication()
        val repository = FakeDictionaryRepository().apply {
            isReady = true
        }
        val controller = AutoReplaceController(
            repository = repository,
            suggestionEngine = SuggestionEngine(repository),
            settingsProvider = {
                SuggestionSettings(
                    autoReplaceOnSpaceEnter = false,
                    maxAutoReplaceDistance = 1
                )
            },
            exactReplacementProvider = { word, _ ->
                if (word == "qu'on") "qu'on" else null
            }
        )
        val tracker = CurrentWordTracker(onWordChanged = {}, onWordReset = {})
        tracker.setWord("qu'on")
        val inputConnection = ReplacementEditor(context, "qu'on")

        val result = controller.handleBoundary(
            keyCode = KeyEvent.KEYCODE_SPACE,
            event = KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_SPACE),
            tracker = tracker,
            inputConnection = inputConnection
        )

        assertTrue(result.replaced)
        assertEquals("qu'on ", inputConnection.text)
        assertEquals("qu'on", result.replacement)
    }

    @Test
    fun autoReplaceOnSpaceAppliesAccentOnlyDictionaryVariant() {
        val context = RuntimeEnvironment.getApplication()
        val repository = FakeDictionaryRepository().apply {
            isReady = true
            addTestEntry("derrière", 200)
        }
        val controller = AutoReplaceController(
            repository = repository,
            suggestionEngine = SuggestionEngine(repository, locale = Locale.FRENCH),
            settingsProvider = {
                SuggestionSettings(
                    autoReplaceOnSpaceEnter = true,
                    accentMatching = true,
                    maxAutoReplaceDistance = 1
                )
            }
        )
        val tracker = CurrentWordTracker(onWordChanged = {}, onWordReset = {})
        tracker.setWord("derriere")
        val inputConnection = ReplacementEditor(context, "derriere")

        val result = controller.handleBoundary(
            keyCode = KeyEvent.KEYCODE_SPACE,
            event = KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_SPACE),
            tracker = tracker,
            inputConnection = inputConnection
        )

        assertTrue(result.replaced)
        assertEquals("derrière ", inputConnection.text)
        assertEquals("derrière", result.replacement)
    }

    @Test
    fun apostropheAccentVariantsWinOverHigherRankedCompletions() {
        val context = RuntimeEnvironment.getApplication()
        for ((input, target, completion) in listOf(
            Triple("l'etat", "l'état", "états"),
            Triple("l’etat", "l’état", "états"),
            Triple("j'ecris", "j'écris", "écrits"),
            Triple("l’état", "l’état", "états")
        )) {
            val root = target.substringAfterLast('\'').substringAfterLast('’')
            val repository = FakeDictionaryRepository().apply {
                isReady = true
                addTestEntry(root, 200)
                addTestEntry(completion, 255)
            }
            val controller = AutoReplaceController(repository,
                SuggestionEngine(repository, locale = Locale.FRENCH),
                settingsProvider = { SuggestionSettings(autoReplaceOnSpaceEnter = true,
                    accentMatching = true, maxAutoReplaceDistance = 1) })
            val tracker = CurrentWordTracker(onWordChanged = {}, onWordReset = {})
            tracker.setWord(input)
            val connection = ReplacementEditor(context, input)
            controller.handleBoundary(KeyEvent.KEYCODE_SPACE,
                KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_SPACE), tracker, connection)
            assertEquals("$target ", connection.text)
        }
    }

    @Test
    fun knownElisionAndValidCompoundVetoNearbyLegacyReplacements() {
        val context = RuntimeEnvironment.getApplication()
        for ((word, nearby) in listOf("s’amuse" to "abuse", "gartenhaus" to "gartenmaus")) {
            val repository = FakeDictionaryRepository().apply {
                isReady = true
                addTestEntry(nearby, 220)
                addTestEntry("s’amuse", 150)
                addTestEntry("Garten", 150)
                addTestEntry("Haus", 150)
            }
            val controller = AutoReplaceController(
                repository, SuggestionEngine(repository),
                settingsProvider = { SuggestionSettings(autoReplaceOnSpaceEnter = true, compoundAutocorrectEnabled = true) },
                wordAnalyzer = GermanCompoundAnalyzer({ repository })
            )
            val tracker = CurrentWordTracker(onWordChanged = {}, onWordReset = {})
            tracker.setWord(word)
            val connection = ReplacementEditor(context, word)
            val result = controller.handleBoundary(KeyEvent.KEYCODE_SPACE,
                KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_SPACE), tracker, connection)
            assertFalse(word, result.replaced)
            assertEquals("$word ", connection.text)
        }
    }

    @Test
    fun actualDistanceDoesNotTreatPrefixCompletionAsZeroEdits() {
        val repository = FakeDictionaryRepository()
        val engine = SuggestionEngine(repository, locale = Locale.FRENCH)
        assertEquals(0, engine.editDistance("etat", "état", 1))
        assertEquals(1, engine.editDistance("etat", "états", 1))
        assertEquals(-1, engine.editDistance("etat", "états", 0))
    }

    @Test
    fun replacementUsesActualDistanceForZeroRankedCandidates() {
        val context = RuntimeEnvironment.getApplication()
        for (maxDistance in listOf(0, 1)) {
            val repository = FakeDictionaryRepository().apply {
                isReady = true
                addTestEntry("call", 255)
            }
            val engine = SuggestionEngine(repository, locale = Locale.ENGLISH)
            assertEquals(0, engine.suggest("cal", limit = 1).first().distance)
            val controller = AutoReplaceController(repository, engine, settingsProvider = {
                SuggestionSettings(autoReplaceOnSpaceEnter = true, maxAutoReplaceDistance = maxDistance)
            })
            val tracker = CurrentWordTracker(onWordChanged = {}, onWordReset = {})
            tracker.setWord("cal")
            val connection = ReplacementEditor(context, "cal")
            val result = controller.handleBoundary(KeyEvent.KEYCODE_SPACE,
                KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_SPACE), tracker, connection)
            assertEquals(maxDistance == 1, result.replaced)
            assertEquals(if (maxDistance == 1) "call " else "cal ", connection.text)
        }
    }

    @Test
    fun boundaryCharOverrideAutoReplacesBeforeEveryRequestedPunctuation() {
        val context = RuntimeEnvironment.getApplication()
        val punctuation = listOf('?', '!', ':', ',', '.', ';')

        punctuation.forEach { boundary ->
            val repository = FakeDictionaryRepository().apply {
                isReady = true
                addTestEntry("hello", 200)
            }
            val controller = AutoReplaceController(
                repository = repository,
                suggestionEngine = SuggestionEngine(repository),
                settingsProvider = {
                    SuggestionSettings(
                        autoReplaceOnSpaceEnter = true,
                        maxAutoReplaceDistance = 1
                    )
                }
            )
            val tracker = CurrentWordTracker(onWordChanged = {}, onWordReset = {})
            tracker.setWord("hellp")
            val inputConnection = ReplacementEditor(context, "hellp")

            val result = controller.handleBoundary(
                keyCode = KeyEvent.KEYCODE_UNKNOWN,
                event = null,
                tracker = tracker,
                inputConnection = inputConnection,
                boundaryCharOverride = boundary
            )

            assertTrue("Expected replacement before '$boundary'", result.replaced)
            assertEquals("hello$boundary", inputConnection.text)
            assertEquals("hello", result.replacement)
        }
    }

    @Test
    fun boundaryCommitAddsFrenchSpacingWhenNoReplacementHappens() {
        val context = RuntimeEnvironment.getApplication()
        val repository = FakeDictionaryRepository().apply {
            isReady = true
            addTestEntry("bonjour", 100)
        }
        val controller = AutoReplaceController(
            repository = repository,
            suggestionEngine = SuggestionEngine(repository),
            settingsProvider = {
                SuggestionSettings(
                    autoReplaceOnSpaceEnter = false,
                    frenchPunctuationSpacing = true
                )
            }
        )
        val tracker = CurrentWordTracker(onWordChanged = {}, onWordReset = {})
        tracker.setWord("bonjour")
        val inputConnection = ReplacementEditor(context, "bonjour")

        val result = controller.handleBoundary(
            keyCode = KeyEvent.KEYCODE_SEMICOLON,
            event = KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_SEMICOLON),
            tracker = tracker,
            inputConnection = inputConnection
        )

        assertFalse(result.replaced)
        assertTrue(result.committed)
        assertEquals("bonjour ;", inputConnection.text)
    }

    @Test
    fun boundaryCommitAddsCommaSpaceWhenNoReplacementHappens() {
        val context = RuntimeEnvironment.getApplication()
        val repository = FakeDictionaryRepository().apply {
            isReady = true
            addTestEntry("hello", 100)
        }
        val controller = AutoReplaceController(
            repository = repository,
            suggestionEngine = SuggestionEngine(repository),
            settingsProvider = {
                SuggestionSettings(
                    autoReplaceOnSpaceEnter = false,
                    commaSpace = true
                )
            }
        )
        val tracker = CurrentWordTracker(onWordChanged = {}, onWordReset = {})
        tracker.setWord("hello")
        val inputConnection = ReplacementEditor(context, "hello")

        val result = controller.handleBoundary(
            keyCode = KeyEvent.KEYCODE_COMMA,
            event = KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_COMMA),
            tracker = tracker,
            inputConnection = inputConnection
        )

        assertFalse(result.replaced)
        assertTrue(result.committed)
        assertEquals("hello, ", inputConnection.text)
    }

    @Test
    fun exactKnownSpellingDoesNotRankCandidatesWhileTyposStillDo() {
        val dictionary = FakeDictionaryRepository().apply {
            isReady = true
            addTestEntry("water", 800)
            addTestEntry("waterfall", 300)
        }
        var lookups = 0
        val repository = object : DictionaryRepository by dictionary {
            override fun lookupByPrefixMerged(
                prefix: String, maxSize: Int, usePersonalization: Boolean
            ): List<DictionaryEntry> {
                lookups++
                return dictionary.lookupByPrefixMerged(prefix, maxSize, usePersonalization)
            }
        }
        val controller = AutoReplaceController(
            repository, SuggestionEngine(repository),
            settingsProvider = { SuggestionSettings(autoReplaceOnSpaceEnter = true) }
        )
        val tracker = CurrentWordTracker(onWordChanged = {}, onWordReset = {})
        fun typeSpace(word: String): String {
            val editor = ReplacementEditor(RuntimeEnvironment.getApplication(), word)
            tracker.setWord(word)
            controller.handleBoundary(KeyEvent.KEYCODE_SPACE, null, tracker, editor)
            return editor.text
        }
        assertEquals("water ", typeSpace("water"))
        assertEquals(0, lookups)
        typeSpace("watr")
        assertTrue(lookups > 0)
    }

    @Test
    fun softwareSpaceBoundaryReportsCommittedWhenNoReplacementHappens() {
        val context = RuntimeEnvironment.getApplication()
        val repository = FakeDictionaryRepository().apply {
            isReady = true
        }
        val controller = AutoReplaceController(
            repository = repository,
            suggestionEngine = SuggestionEngine(repository),
            settingsProvider = {
                SuggestionSettings(
                    autoReplaceOnSpaceEnter = false,
                    maxAutoReplaceDistance = 1
                )
            }
        )
        val tracker = CurrentWordTracker(onWordChanged = {}, onWordReset = {})
        tracker.setWord("hello")
        val inputConnection = ReplacementEditor(context, "hello")

        val result = controller.handleBoundary(
            keyCode = KeyEvent.KEYCODE_SPACE,
            event = null,
            tracker = tracker,
            inputConnection = inputConnection
        )

        assertEquals(false, result.replaced)
        assertTrue(result.committed)
        assertEquals("hello ", inputConnection.text)
    }

    @Test
    fun exactReplacementAllowsTwoLetterCustomSubstitutionWithApostropheBeforeDictionaryCaseCandidate() {
        val context = RuntimeEnvironment.getApplication()
        SettingsManager.saveCustomAutoCorrections(context, "fr", mapOf("ct" to "c'était"))
        SettingsManager.setAutoCorrectEnabledLanguages(context, setOf("fr"))
        AutoCorrector.loadCorrections(context.assets, context)
        val repository = FakeDictionaryRepository().apply {
            isReady = true
            addTestEntry("CT", 255)
        }
        val controller = AutoReplaceController(
            repository = repository,
            suggestionEngine = SuggestionEngine(repository),
            settingsProvider = {
                SuggestionSettings(
                    autoReplaceOnSpaceEnter = true,
                    maxAutoReplaceDistance = 1
                )
            },
            knownWordProvider = { word -> word.equals("ct", ignoreCase = true) },
            exactReplacementProvider = { word, boundaryChar ->
                AutoCorrector.processText(
                    textBeforeCursor = word + (boundaryChar ?: ' '),
                    locale = "fr",
                    context = context,
                    isKnownWord = { candidate -> candidate.equals("ct", ignoreCase = true) }
                )?.takeIf { (original, replacement) ->
                    original == word && replacement != word
                }?.second
            }
        )
        val tracker = CurrentWordTracker(onWordChanged = {}, onWordReset = {})
        tracker.setWord("Ct")
        val inputConnection = ReplacementEditor(context, "Ct")

        val result = controller.handleBoundary(
            keyCode = KeyEvent.KEYCODE_SPACE,
            event = KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_SPACE),
            tracker = tracker,
            inputConnection = inputConnection
        )

        assertTrue(result.replaced)
        assertEquals("C'était ", inputConnection.text)
        assertEquals("C'était", result.replacement)
    }

    @Test
    fun activeDictionaryKnownWordProviderPreventsFuzzyReplacement() {
        val context = RuntimeEnvironment.getApplication()
        val repository = FakeDictionaryRepository().apply {
            isReady = true
            addTestEntry("trat", 255)
        }
        val controller = AutoReplaceController(
            repository = repository,
            suggestionEngine = SuggestionEngine(repository),
            settingsProvider = {
                SuggestionSettings(
                    autoReplaceOnSpaceEnter = true,
                    maxAutoReplaceDistance = 1
                )
            },
            knownWordProvider = { word -> word.equals("that", ignoreCase = true) }
        )
        val tracker = CurrentWordTracker(onWordChanged = {}, onWordReset = {})
        tracker.setWord("that")
        val inputConnection = ReplacementEditor(context, "that")

        val result = controller.handleBoundary(
            keyCode = KeyEvent.KEYCODE_SPACE,
            event = KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_SPACE),
            tracker = tracker,
            inputConnection = inputConnection
        )

        assertEquals(false, result.replaced)
        assertEquals("that ", inputConnection.text)
    }

    @Test
    fun autoReplaceDoesNotCommitWhenFinalReplacementEqualsOriginalWord() {
        val context = RuntimeEnvironment.getApplication()
        val repository = FakeDictionaryRepository().apply {
            isReady = true
            addTestEntry("und", 255)
        }
        val controller = AutoReplaceController(
            repository = repository,
            suggestionEngine = SuggestionEngine(repository),
            settingsProvider = {
                SuggestionSettings(
                    autoReplaceOnSpaceEnter = true,
                    maxAutoReplaceDistance = 1
                )
            }
        )
        val tracker = CurrentWordTracker(onWordChanged = {}, onWordReset = {})
        tracker.setWord("Und")
        val inputConnection = ReplacementEditor(context, "Und")

        val result = controller.handleBoundary(
            keyCode = KeyEvent.KEYCODE_SPACE,
            event = KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_SPACE),
            tracker = tracker,
            inputConnection = inputConnection
        )

        assertEquals(false, result.replaced)
        assertEquals("Und ", inputConnection.text)
    }

    @Test
    fun rejectingOnePairDoesNotSuppressAnotherReplacementOrAnotherSpelling() {
        val repo = FakeDictionaryRepository().apply { isReady = true }
        var target = "the"
        val controller = AutoReplaceController(
            repo, SuggestionEngine(repo), { SuggestionSettings(autoReplaceOnSpaceEnter = true) },
            exactReplacementProvider = { _, _ -> target }
        )
        fun complete(word: String, expected: String): ReplacementEditor {
            val editor = ReplacementEditor(RuntimeEnvironment.getApplication(), word)
            val tracker = CurrentWordTracker({}, {}).apply { setWord(word) }
            controller.handleBoundary(KeyEvent.KEYCODE_SPACE, null, tracker, editor)
            assertEquals("$expected ", editor.text)
            return editor
        }
        val first = complete("teh", "the")
        assertTrue(controller.handleBackspaceUndo(KeyEvent.KEYCODE_DEL, first))
        complete("teh", "teh")
        complete("Teh", "the")
        target = "ten"
        complete("teh", "ten")
    }

    @Test
    fun primaryCaseStillAppliesWhenOnlyCaseInsensitiveMatchIsKnown() {
        val context = RuntimeEnvironment.getApplication()
        val repository = FakeDictionaryRepository().apply {
            isReady = true
            addTestEntry("Problem", 220)
            addTestEntry("problemlos", 255)
        }
        val controller = AutoReplaceController(
            repository = repository,
            suggestionEngine = SuggestionEngine(repository),
            settingsProvider = {
                SuggestionSettings(
                    autoReplaceOnSpaceEnter = true,
                    maxAutoReplaceDistance = 1
                )
            },
            knownWordProvider = { word -> word.equals("problem", ignoreCase = true) }
        )
        val tracker = CurrentWordTracker(onWordChanged = {}, onWordReset = {})
        tracker.setWord("problem")
        val inputConnection = ReplacementEditor(context, "problem")

        val result = controller.handleBoundary(
            keyCode = KeyEvent.KEYCODE_SPACE,
            event = KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_SPACE),
            tracker = tracker,
            inputConnection = inputConnection
        )

        assertTrue(result.replaced)
        assertEquals("Problem ", inputConnection.text)
        assertEquals("Problem", result.replacement)
    }

    @Test
    fun primaryDictionaryCaseVariantDoesNotReplaceWhenExactLowercaseExists() {
        val context = RuntimeEnvironment.getApplication()
        val repository = FakeDictionaryRepository().apply {
            isReady = true
            addTestEntry("und", 255)
            addTestEntry("Und", 200)
        }
        val controller = AutoReplaceController(
            repository = repository,
            suggestionEngine = SuggestionEngine(repository),
            settingsProvider = {
                SuggestionSettings(
                    autoReplaceOnSpaceEnter = true,
                    maxAutoReplaceDistance = 1
                )
            }
        )
        val tracker = CurrentWordTracker(onWordChanged = {}, onWordReset = {})
        tracker.setWord("und")
        val inputConnection = ReplacementEditor(context, "und")

        val result = controller.handleBoundary(
            keyCode = KeyEvent.KEYCODE_SPACE,
            event = KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_SPACE),
            tracker = tracker,
            inputConnection = inputConnection
        )

        assertEquals(false, result.replaced)
        assertEquals("und ", inputConnection.text)
    }

    @Test
    fun suggestionsOnlyMode_leavesLowercaseNamesAbbreviationsAndTyposUnchanged() {
        val context = RuntimeEnvironment.getApplication()
        val repository = FakeDictionaryRepository().apply {
            isReady = true
            addTestEntry("John", frequency = 200, source = SuggestionSource.MAIN)
            addTestEntry("BC", frequency = 180, source = SuggestionSource.MAIN)
            addTestEntry("BlackBerry", frequency = 160, source = SuggestionSource.MAIN)
            addTestEntry("the", frequency = 250, source = SuggestionSource.MAIN)
        }
        val controller = AutoReplaceController(
            repository = repository,
            suggestionEngine = SuggestionEngine(repository),
            settingsProvider = {
                SuggestionSettings(
                    suggestionsEnabled = true,
                    textReplacementsEnabled = false,
                    autoReplaceOnSpaceEnter = false,
                    maxAutoReplaceDistance = 1
                )
            }
        )

        for (typed in listOf("john", "bc", "gdf", "blackberry", "teh")) {
            val tracker = CurrentWordTracker(onWordChanged = {}, onWordReset = {})
            tracker.setWord(typed)
            val inputConnection = ReplacementEditor(context, typed)
            val result = controller.handleBoundary(
                keyCode = KeyEvent.KEYCODE_SPACE,
                event = KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_SPACE),
                tracker = tracker,
                inputConnection = inputConnection
            )
            assertFalse("Expected no replacement for '$typed'", result.replaced)
            assertEquals("$typed ", inputConnection.text)
        }
    }

    @Test
    fun cachedNeuralCandidateReplacesOnSpaceOnlyWhenEnabledAndConfident() {
        val context = RuntimeEnvironment.getApplication()
        for ((enabled, confidence) in listOf(true to 0.95, false to 0.95, true to 0.30)) {
            val repository = FakeDictionaryRepository().apply { isReady = true }
            var cacheReads = 0
            val controller = AutoReplaceController(
                repository = repository,
                suggestionEngine = SuggestionEngine(repository),
                settingsProvider = {
                    SuggestionSettings(
                        textReplacementsEnabled = false,
                        autoReplaceOnSpaceEnter = true,
                        compoundAutocorrectEnabled = enabled,
                        neuralLmRerankEnabled = true,
                        maxAutoReplaceDistance = 1
                    )
                },
                wordAnalyzer = object : WordAnalyzer {
                    override fun analyzeWord(word: String, session: AnalysisSessionContext, maxCandidates: Int): WordAnalysisResult =
                        error("A cached neural result must not trigger synchronous inference")
                },
                cachedCompoundAnalysisProvider = { typed ->
                    cacheReads++
                    WordAnalysisResult(
                        typed = typed,
                        verdict = WordVerdict.LIKELY_TYPO,
                        candidates = listOf(
                            WordCorrectionCandidate("arbeitsplatz", 1, 1.0, confidence, CandidateOrigin.LM_RERANKED)
                        )
                    )
                }
            )
            val tracker = CurrentWordTracker(onWordChanged = {}, onWordReset = {})
            tracker.setWord("arbeitsplatx")
            val inputConnection = ReplacementEditor(context, "arbeitsplatx")
            val result = controller.handleBoundary(
                keyCode = KeyEvent.KEYCODE_SPACE,
                event = KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_SPACE),
                tracker = tracker,
                inputConnection = inputConnection
            )
            val shouldReplace = enabled && confidence >= ConsumerDecisionThresholds.DEFAULT.autoReplaceMinConfidence
            assertEquals(shouldReplace, result.replaced)
            assertEquals(if (shouldReplace) "arbeitsplatz " else "arbeitsplatx ", inputConnection.text)
            assertEquals(if (enabled) 1 else 0, cacheReads)
        }
    }

    @Test
    fun secondaryGermanVetoHonorsWorkerBlockAndRechecksInconclusiveCache() {
        val english = FakeDictionaryRepository().apply {
            isReady = true
            addTestEntry("handbell", 240)
        }
        val german = FakeDictionaryRepository().apply {
            isReady = true
            addTestEntry("Hand", 180)
            addTestEntry("Ball", 180)
        }
        val context = RuntimeEnvironment.getApplication()
        for ((word, blocked) in listOf("Handbxll" to true, "Handball" to false)) {
            val controller = AutoReplaceController(
                english, SuggestionEngine(english, Locale.ENGLISH),
                settingsProvider = { SuggestionSettings(autoReplaceOnSpaceEnter = true) },
                localeProvider = { Locale.ENGLISH },
                secondaryGermanRepositoryProvider = { german },
                wordAnalyzer = GermanCompoundAnalyzer({ english }),
                cachedCompoundAnalysisProvider = {
                    WordAnalysisResult(it, WordVerdict.AMBIGUOUS, autoReplaceBlocked = blocked)
                }
            )
            val tracker = CurrentWordTracker({}, {}).apply { setWord(word) }
            val connection = ReplacementEditor(context, word)
            val result = controller.handleBoundary(KeyEvent.KEYCODE_SPACE, null, tracker, connection)
            assertFalse(word, result.replaced)
            assertEquals("$word ", connection.text)
        }
    }

    @Test
    fun dutchExactCompoundsVetoNearMatchesAtSpaceEvenWhenCompoundRepairIsDisabled() {
        val context = RuntimeEnvironment.getApplication()
        val locale = Locale.forLanguageTag("nl-NL")
        val repo = FakeDictionaryRepository().apply {
            isReady = true
            for (word in listOf("ziekenhuis", "bezoek", "arbeid", "markt", "ziekenhuisbezoet", "arbeidsmarkz")) {
                addTestEntry(word, 180)
            }
        }
        val engine = SuggestionEngine(repo, locale)
        for (enabled in listOf(false, true)) {
            val controller = AutoReplaceController(
                repo, engine,
                settingsProvider = { SuggestionSettings(autoReplaceOnSpaceEnter = true, compoundAutocorrectEnabled = enabled) },
                wordAnalyzer = GermanCompoundAnalyzer({ repo }), localeProvider = { locale }
            )
            for (word in listOf("ziekenhuisbezoek", "arbeidsmarkt")) {
                assertEquals(1, engine.suggest(word, useKeyboardProximity = false).first().distance)
                val tracker = CurrentWordTracker({}, {}).apply { setWord(word) }
                val connection = ReplacementEditor(context, word)
                val result = controller.handleBoundary(KeyEvent.KEYCODE_SPACE, null, tracker, connection)
                assertFalse(word, result.replaced)
                assertEquals("$word ", connection.text)
            }
        }
    }

    @Test
    fun firstUnknownWordAtSpaceNeverBuildsASuffixIndexForEnglishFrenchOrDutch() {
        val context = RuntimeEnvironment.getApplication()
        for (locale in listOf(Locale.ENGLISH, Locale.FRENCH, Locale.forLanguageTag("nl"))) {
            val repo = AndroidDictionaryRepository(context, context.assets, UserDictionaryStore(), locale)
            repo.index(listOf(DictionaryEntry("documentation", 160)))
            repo.buildSymSpell()
            repo.isReady = true
            val analyzer = GermanCompoundAnalyzer({ repo })
            var analyzed = false
            val controller = AutoReplaceController(
                repo, SuggestionEngine(repo, locale),
                settingsProvider = { SuggestionSettings(autoReplaceOnSpaceEnter = true, compoundAutocorrectEnabled = true) },
                wordAnalyzer = object : WordAnalyzer {
                    override fun analyzeWord(word: String, session: AnalysisSessionContext, maxCandidates: Int): WordAnalysisResult {
                        analyzed = true
                        assertFalse(session.allowNeuralRerank)
                        return analyzer.analyzeWord(word, session, maxCandidates)
                    }
                },
                localeProvider = { locale }
            )
            val word = "transcontinental"
            val tracker = CurrentWordTracker({}, {}).apply { setWord(word) }
            val connection = ReplacementEditor(context, word)
            assertFalse(repo.hasLongWordIndex)
            controller.handleBoundary(KeyEvent.KEYCODE_SPACE, null, tracker, connection)
            assertTrue(locale.language, analyzed)
            assertFalse(locale.language, repo.hasLongWordIndex)
            assertEquals("$word ", connection.text)
        }
    }

    @Test
    fun primaryGermanProtectsExactCompoundIndependentlyOfRepairSetting() {
        val dictionary = FakeDictionaryRepository().apply {
            isReady = true
            addTestEntry("Bundes", 111)
            addTestEntry("Stadt", 158)
            addTestEntry("Bundesstaat", 116)
        }
        val engine = SuggestionEngine(dictionary, Locale.GERMAN)
        for (repairs in listOf(false, true)) {
            val controller = AutoReplaceController(
                dictionary, engine,
                settingsProvider = {
                    SuggestionSettings(
                        autoReplaceOnSpaceEnter = true, maxAutoReplaceDistance = 1,
                        useKeyboardProximity = false, compoundSuggestionsEnabled = true,
                        compoundAutocorrectEnabled = repairs
                    )
                },
                wordAnalyzer = GermanCompoundAnalyzer({ dictionary }),
                localeProvider = { Locale.GERMAN }
            )
            for ((typed, expected) in listOf("Bundesstadt" to "Bundesstadt", "Bundesstaxt" to "Bundesstaat")) {
                val legacy = engine.suggest(typed, limit = 1, useKeyboardProximity = false, useEditTypeRanking = false)
                assertEquals("Bundesstaat", legacy.single().candidate)
                assertEquals(1, legacy.single().distance)
                val tracker = CurrentWordTracker({}, {}).apply { setWord(typed) }
                val editor = ReplacementEditor(RuntimeEnvironment.getApplication(), typed)
                val result = controller.handleBoundary(KeyEvent.KEYCODE_SPACE, null, tracker, editor)
                assertTrue(result.committed)
                assertEquals("repairs=$repairs, typed=$typed", "$expected ", editor.text)
                assertEquals(typed != expected, result.replaced)
            }
        }
    }

    @Test
    fun immediateSpaceHonorsLeadingDeepRepairWithoutRunningFullAnalysis() {
        val english = FakeDictionaryRepository().apply {
            isReady = true
            addTestEntry("meeting", 140)
        }
        val french = FakeDictionaryRepository().apply {
            isReady = true
            addTestEntry("réunion", 140)
        }
        for (wholeFrequency in listOf(1, 255)) {
            val dictionary = FakeDictionaryRepository().apply {
                isReady = true
                for (part in listOf("Hand", "Ball", "Spiel", "Zeit")) addTestEntry(part, 255)
                addTestEntry("Handballspielzelt", wholeFrequency)
                addTestEntry("Schulzeit", 185)
                addTestEntry("Schulzelt", 5)
            }
            val lookups = mutableListOf<String>()
            val german = object : DictionaryRepository by dictionary {
                override fun symSpellLookupExtended(
                    term: String, maxSuggestions: Int, usePersonalization: Boolean,
                    includeSuffixIndex: Boolean, maxEditDistance: Int
                ): List<SymSpell.SuggestItem> {
                    assertEquals(1, maxEditDistance)
                    lookups.add(term)
                    return dictionary.symSpellLookup(term, maxSuggestions, usePersonalization)
                        .filter { it.distance <= maxEditDistance }
                }
            }
            val analyzer = GermanCompoundAnalyzer(
                { german }, { listOf(english, french) },
                lmRerankerProvider = { error("No model access at the word boundary") }
            )
            val engine = SuggestionEngine(german, Locale.GERMAN)
            val controller = AutoReplaceController(
                german, engine,
                settingsProvider = {
                    SuggestionSettings(
                        textReplacementsEnabled = false, autoReplaceOnSpaceEnter = true,
                        compoundAutocorrectEnabled = true, neuralLmRerankEnabled = true
                    )
                },
                wordAnalyzer = analyzer,
                localeProvider = { Locale.GERMAN },
                contextSnapshotProvider = { "ime" to "meeting " },
                cachedCompoundAnalysisProvider = { null }
            )
            fun checkSpace(typed: String, expected: String) {
                val tracker = CurrentWordTracker({}, {}).apply { setWord(typed) }
                val editor = ReplacementEditor(RuntimeEnvironment.getApplication(), "meeting $typed")
                val result = controller.handleBoundary(KeyEvent.KEYCODE_SPACE, null, tracker, editor)
                assertTrue(result.committed)
                assertEquals("meeting $expected ", editor.text)
                assertEquals(typed != expected, result.replaced)
            }

            checkSpace("Schulzeot", "Schulzeit")
            assertTrue(lookups.isEmpty())
            val typed = "Handballspielzeut"
            val legacy = engine.suggest(typed, limit = 1, useKeyboardProximity = false, useEditTypeRanking = false)
            assertEquals("Handballspielzelt", legacy.single().candidate)
            checkSpace(typed, if (wholeFrequency == 1) typed else "Handballspielzelt")
            assertTrue("Unexpected boundary searches: $lookups", lookups.size <= 3 && "zeut" in lookups)
        }
    }

    @Test
    fun immediateSpaceChecksUnlinkedHeadAndBoundsUnsearchedLinkingVariants() {
        fun checkHead(tail: String, whole: String, frequency: Int, expected: String, head: String? = null) {
            val prefix = "Handballspiel"
            val dictionary = FakeDictionaryRepository().apply {
                isReady = true
                for (part in listOf("Hand", "Ball", "Spiel")) addTestEntry(part, 255)
                if (head != null) addTestEntry(head, 255)
                addTestEntry(prefix + whole, frequency)
            }
            val lookups = mutableListOf<String>()
            val repo = object : DictionaryRepository by dictionary {
                override fun symSpellLookupExtended(
                    term: String, maxSuggestions: Int, usePersonalization: Boolean,
                    includeSuffixIndex: Boolean, maxEditDistance: Int
                ): List<SymSpell.SuggestItem> {
                    assertEquals(1, maxEditDistance)
                    lookups.add(term)
                    return dictionary.symSpellLookup(term, maxSuggestions, usePersonalization)
                        .filter { it.distance <= maxEditDistance }
                }
            }
            val engine = SuggestionEngine(repo, Locale.GERMAN)
            val typed = prefix + tail
            assertEquals(prefix + whole, engine.suggest(typed, limit = 1, useKeyboardProximity = false).single().candidate)
            val controller = AutoReplaceController(
                repo, engine,
                settingsProvider = { SuggestionSettings(autoReplaceOnSpaceEnter = true, compoundAutocorrectEnabled = true) },
                wordAnalyzer = GermanCompoundAnalyzer({ repo }, lmRerankerProvider = { error("No model on space") }),
                localeProvider = { Locale.GERMAN }
            )
            val tracker = CurrentWordTracker({}, {}).apply { setWord(typed) }
            val editor = ReplacementEditor(RuntimeEnvironment.getApplication(), typed)
            val result = controller.handleBoundary(KeyEvent.KEYCODE_SPACE, null, tracker, editor)
            assertTrue(result.committed)
            assertEquals("tail=$tail, frequency=$frequency", "$prefix$expected ", editor.text)
            assertEquals(tail != expected, result.replaced)
            assertTrue("Missing unlinked head: $lookups", tail in lookups)
            assertTrue("Too many searches: $lookups", lookups.size <= 3)
        }

        // -e/-er must not displace Ersatz. With -e/-en and -e/-es a weak whole
        // word cannot settle a truncated search, but a clear winner still can.
        checkHead("ersstz", "ersitz", 1, "ersstz", "Ersatz")
        checkHead("endspuel", "endspiel", 1, "endspuel")
        checkHead("endspuel", "endspiel", 255, "endspiel")
        checkHead("essxn", "essen", 1, "essxn")
        // A single -s competes with the unlinked start, so both fit the budget.
        checkHead("sueg", "sieg", 1, "sieg")
    }

    @Test
    fun secondaryGermanUsesActiveKeyboardLayoutForImmediateVeto() {
        val english = FakeDictionaryRepository().apply {
            isReady = true
            addTestEntry("handballspielwelt", 180)
        }
        val german = FakeDictionaryRepository().apply {
            isReady = true
            for (part in listOf("Hand", "Ball", "Spiel", "Zelt")) addTestEntry(part, 255)
            addTestEntry("Handballspielwelt", 1)
        }
        val typed = "Handballspielxelt"
        for (layout in listOf("qwerty", "qwertz")) {
            val controller = AutoReplaceController(
                english, SuggestionEngine(english, Locale.ENGLISH),
                settingsProvider = { SuggestionSettings(autoReplaceOnSpaceEnter = true, useKeyboardProximity = false) },
                wordAnalyzer = GermanCompoundAnalyzer({ english }, { listOf(german) }),
                localeProvider = { Locale.ENGLISH },
                keyboardLayoutProvider = { layout },
                secondaryGermanRepositoryProvider = { german }
            )
            val tracker = CurrentWordTracker({}, {}).apply { setWord(typed) }
            val editor = ReplacementEditor(RuntimeEnvironment.getApplication(), typed)
            val result = controller.handleBoundary(KeyEvent.KEYCODE_SPACE, null, tracker, editor)
            assertTrue(result.committed)
            assertEquals(layout, layout == "qwertz", result.replaced)
            assertEquals(layout, if (layout == "qwerty") "$typed " else "Handballspielwelt ", editor.text)
        }
    }

    @Test
    fun immediateSpaceProtectsUnfinishedCompoundBeforeWholeWordCorrection() {
        val dictionary = FakeDictionaryRepository().apply {
            isReady = true
            addTestEntry("Bundes", 111)
            addTestEntry("Stadtplan", 180)
            addTestEntry("Bundesstaat", 116)
        }
        val repo = object : DictionaryRepository by dictionary {
            override fun symSpellLookupExtended(
                term: String, maxSuggestions: Int, usePersonalization: Boolean,
                includeSuffixIndex: Boolean, maxEditDistance: Int
            ): List<SymSpell.SuggestItem> = error("No fuzzy repair needed for a shallow prefix")
        }
        for (repairs in listOf(false, true)) {
            val controller = AutoReplaceController(
                repo, SuggestionEngine(repo, Locale.GERMAN),
                settingsProvider = {
                    SuggestionSettings(autoReplaceOnSpaceEnter = true, compoundAutocorrectEnabled = repairs)
                },
                wordAnalyzer = GermanCompoundAnalyzer({ repo }),
                localeProvider = { Locale.GERMAN }
            )
            for ((typed, expected) in listOf("Bundesstadt" to "Bundesstadt", "Bundesstaxt" to "Bundesstaat")) {
                val tracker = CurrentWordTracker({}, {}).apply { setWord(typed) }
                val editor = ReplacementEditor(RuntimeEnvironment.getApplication(), typed)
                val result = controller.handleBoundary(KeyEvent.KEYCODE_SPACE, null, tracker, editor)
                assertTrue(result.committed)
                assertEquals(typed != expected, result.replaced)
                assertEquals("$expected ", editor.text)
            }
        }
    }

    @Test
    fun aggressiveRerankingCannotCommitUnfinishedOrDeepCompoundRepairs() {
        val context = RuntimeEnvironment.getApplication()
        val repo = FakeDictionaryRepository().apply {
            isReady = true
            for (term in listOf("Fahrrad", "Reifen", "Wechsel", "Termin", "sechs")) addTestEntry(term, 180)
        }
        val model = object : ContextLanguageModelReranker {
            override val isReady = true
            override fun rerankCandidates(
                session: AnalysisSessionContext, typed: String, candidates: List<WordCorrectionCandidate>, deadlineMs: Long
            ) = candidates.map {
                // Simulate an aggressive model that even loses the candidate metadata.
                it.copy(confidence = 1.0, keyboardPlausible = true, origin = CandidateOrigin.LM_RERANKED,
                    autoReplaceBlocked = false)
            }
        }
        val analyzer = GermanCompoundAnalyzer({ repo }, lmRerankerProvider = { model })
        for (word in listOf("Fahrradreifenwechs", "Fahrradreifenwechselterimn")) {
            val session = AnalysisSessionContext("strip", Locale.GERMAN, includeCompoundCompletion = true)
            val analysis = analyzer.analyzeWord(word, session)
            assertEquals(1.0, analysis.candidates.first().confidence, 0.0)
            assertTrue(word, analysis.autoReplaceBlocked)
            assertNull(analysis.safeAutoReplaceCandidate())
            val controller = AutoReplaceController(
                repo, SuggestionEngine(repo, Locale.GERMAN),
                settingsProvider = { SuggestionSettings(autoReplaceOnSpaceEnter = true, compoundAutocorrectEnabled = true) },
                wordAnalyzer = analyzer, cachedCompoundAnalysisProvider = { analysis }
            )
            val tracker = CurrentWordTracker({}, {}).apply { setWord(word) }
            val connection = ReplacementEditor(context, word)
            val result = controller.handleBoundary(KeyEvent.KEYCODE_SPACE, null, tracker, connection)
            assertFalse(word, result.replaced)
            assertEquals("$word ", connection.text)
        }
    }

    @Test
    fun frenchElisionDisambiguatesGermanNounsWithoutChangingBareWordCasing() {
        val context = RuntimeEnvironment.getApplication()
        val de = FakeDictionaryRepository().apply {
            isReady = true
            addTestEntry("Etat", 200)
            addTestEntry("Ecole", 200)
        }
        val fr = FakeDictionaryRepository().apply {
            isReady = true
            addTestEntry("état", 170)
            addTestEntry("école", 170)
            addTestEntry("amuse", 150)
            addTestEntry("amusé", 190)
        }
        for (primary in listOf(de, fr)) {
            val controller = AutoReplaceController(
                primary, SuggestionEngine(primary),
                settingsProvider = { SuggestionSettings(autoReplaceOnSpaceEnter = true) },
                knownWordProvider = { de.isKnownWord(it) || fr.isKnownWord(it) },
                accentPromotionAllowed = { word, personal -> listOf(de, fr).allowsAccentPromotion(word, personal) },
                frenchRepositoryProvider = { fr }
            )
            val cases = listOf("l’etat" to "l’état", "l'ecole" to "l'école", "s’amuse" to "s’amuse")
            for ((word, expected) in if (primary == de) cases + ("etat" to "Etat") else cases) {
                val tracker = CurrentWordTracker({}, {}).apply { setWord(word) }
                val connection = ReplacementEditor(context, word)
                controller.handleBoundary(KeyEvent.KEYCODE_SPACE, null, tracker, connection)
                assertEquals(word, "$expected ", connection.text)
            }
        }
    }
}
