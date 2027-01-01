package rocks.pkb.plektra.core.suggestions

import android.view.KeyEvent
import android.view.inputmethod.InputConnection
import rocks.pkb.plektra.core.AutoSpaceTracker
import rocks.pkb.plektra.core.CursorEdit
import rocks.pkb.plektra.core.Punctuation
import rocks.pkb.plektra.core.tryReplaceBeforeCursor
import rocks.pkb.plektra.core.replaceBeforeCursor
import rocks.pkb.plektra.core.replacementStart
import android.util.Log
import java.text.Normalizer
import java.util.Locale
import rocks.pkb.plektra.inputmethod.DebugCaptureStore

class AutoReplaceController(
    private val repository: DictionaryRepository,
    private val suggestionEngine: SuggestionEngine,
    private val settingsProvider: () -> SuggestionSettings,
    private val languageProvider: () -> String = { "" },
    private val knownWordProvider: ((String) -> Boolean)? = null,
    private val exactReplacementProvider: ((String, Char?) -> String?)? = null,
    private val accentPromotionAllowed: (String, Boolean) -> Boolean = { word, personalized ->
        repository.getExactWordFrequency(word, personalized) == 0
    },
    private val wordAnalyzer: WordAnalyzer? = null,
    private val localeProvider: () -> Locale = { Locale.GERMAN },
    private val keyboardLayoutProvider: () -> String = { "qwertz" },
    private val contextSnapshotProvider: () -> Pair<String, String> = { "ime-autoreplace" to "" },
    private val cachedCompoundAnalysisProvider: (String) -> WordAnalysisResult? = { null },
    private val frenchRepositoryProvider: () -> DictionaryRepository? = { null },
    private val secondaryGermanRepositoryProvider: () -> DictionaryRepository? = { null },
    private val otherSpellingProtected: (String) -> Boolean = { false },
    private val exceptions: AutoReplaceExceptions = AutoReplaceExceptions()
) {
    private fun triggerFromBoundaryChar(boundaryChar: Char?): DebugCaptureStore.AutoCorrectionTrigger {
        return when (boundaryChar) {
            ' ' -> DebugCaptureStore.AutoCorrectionTrigger.SPACE
            '\n' -> DebugCaptureStore.AutoCorrectionTrigger.ENTER
            else -> DebugCaptureStore.AutoCorrectionTrigger.OTHER
        }
    }

    private fun punctuationBoundaryForKeyCode(keyCode: Int): Char? {
        return when (keyCode) {
            KeyEvent.KEYCODE_COMMA -> ','
            KeyEvent.KEYCODE_PERIOD -> '.'
            KeyEvent.KEYCODE_SEMICOLON -> ';'
            KeyEvent.KEYCODE_SLASH -> '/'
            else -> null
        }
    }
    public data class ReplaceResult(
        val replaced: Boolean,
        val committed: Boolean,
        val replacement: String? = null,
        /** No commit was attempted because the editor could not delimit the original word. */
        val replacementUnavailable: Boolean = false
    )

    companion object {
        private val FRENCH_ELISIONS = setOf("l'", "d'", "j'", "qu'", "c'", "s'", "n'", "m'", "t'")
        internal data class ApostropheSplit(val prefix: String, val root: String, val originalPrefix: String)

        internal fun normalizeApostrophes(input: String): String {
            return WordNormalization.normalizeApostrophes(input)
        }

        internal fun stripAccents(input: String): String {
            return Normalizer.normalize(input, Normalizer.Form.NFD)
                .replace("\\p{Mn}".toRegex(), "")
        }

        /**
         * Split a word with a single apostrophe into prefix (with apostrophe) and root.
         * Language-agnostic: only checks structure/length, not locale.
         */
        internal fun splitApostropheWord(word: String): ApostropheSplit? {
            val normalized = normalizeApostrophes(word)
            val apostropheCount = normalized.count { it == '\'' }
            if (apostropheCount != 1) return null
            val idx = normalized.indexOf('\'')
            if (idx <= 0 || idx >= normalized.lastIndex) return null

            val prefix = normalized.substring(0, idx + 1)
            val root = normalized.substring(idx + 1)
            val prefixRaw = prefix.dropLast(1)

            val isPrefixOk = prefixRaw.isNotEmpty() &&
                    isSupportedApostrophePrefix(prefixRaw) &&
                    prefixRaw.all { it.isLetter() }
            val isRootOk = root.length >= 3 && root.all { it.isLetter() }
            return if (isPrefixOk && isRootOk) ApostropheSplit(prefix, root, word.substring(0, idx + 1)) else null
        }

        private fun isSupportedApostrophePrefix(prefix: String): Boolean {
            if (prefix.length <= 3) return true
            return prefix.lowercase(Locale.ROOT) in setOf(
                "dall",
                "dell",
                "nell",
                "sull",
                "coll",
                "quell",
                "quest"
            )
        }

        internal fun isAccentOnlyVariant(input: String, candidate: String): Boolean {
            if (input.equals(candidate, ignoreCase = true)) return false
            val normalizedInput = WordNormalization.normalizeForDictionary(input, Locale.ROOT)
            val normalizedCandidate = WordNormalization.normalizeForDictionary(candidate, Locale.ROOT)
            return normalizedInput == normalizedCandidate
        }

        /**
         * The most frequent dictionary word that differs from [word] only in accents and has its
         * length ("tres" → "très"). Auto-correction commits it for unknown words, and the
         * suggestion ranking puts it first, so both agree.
         */
        internal fun orthographicVariant(
            repository: DictionaryRepository,
            word: String,
            usePersonalization: Boolean
        ): DictionaryEntry? = repository.topByNormalized(
            WordNormalization.normalizeForDictionary(word, Locale.ROOT),
            limit = 8,
            usePersonalization = usePersonalization
        ).firstOrNull { entry -> entry.word.length == word.length && isAccentOnlyVariant(word, entry.word) }

        internal fun isCaseOnlyVariant(input: String, candidate: String): Boolean {
            if (input.isEmpty() || candidate.isEmpty()) return false
            return input != candidate && input.equals(candidate, ignoreCase = true)
        }

        internal fun isAcronymLike(candidate: String): Boolean {
            val letters = candidate.filter { it.isLetter() }
            return letters.length >= 2 && letters.all { it.isUpperCase() }
        }

        internal fun hasSingleRepeatedCharInsertion(input: String, candidate: String): Boolean {
            if (candidate.length != input.length + 1) return false
            var i = 0
            var j = 0
            var insertedIndex = -1
            while (i < input.length && j < candidate.length) {
                if (input[i].equals(candidate[j], ignoreCase = true)) {
                    i++
                    j++
                } else {
                    if (insertedIndex != -1) return false
                    insertedIndex = j
                    j++
                }
            }
            if (insertedIndex == -1) insertedIndex = candidate.lastIndex
            val inserted = candidate.getOrNull(insertedIndex) ?: return false
            val prev = candidate.getOrNull(insertedIndex - 1)
            val next = candidate.getOrNull(insertedIndex + 1)
            return prev?.equals(inserted, ignoreCase = true) == true ||
                next?.equals(inserted, ignoreCase = true) == true
        }

        private fun changesFirstLetter(input: String, candidate: String): Boolean {
            val inputIndex = input.indexOfFirst { it.isLetter() }
            val candidateIndex = candidate.indexOfFirst { it.isLetter() }
            if (inputIndex < 0 || candidateIndex < 0) return false
            return !input[inputIndex].equals(candidate[candidateIndex], ignoreCase = true)
        }

        /**
         * Picks the candidate auto-replace should judge.
         *
         * Normally that is the engine's top result. The exception is a typed word that is not a
         * known word whose top result is a distance-0 prefix completion (`teh` -> `tehran`,
         * `wich` -> `wichita`): that is a completion, not an edit, so the shape gate refuses it
         * and the real typo fix ranked below it is never tried. In that case [fetch] is asked
         * for a few more results and the best one that is an actual edit (distance 1 or more)
         * is taken instead. When there is none, the completion is returned and refused as before.
         *
         * The fallback needs the completion to be at least [MIN_COMPLETION_EXTRA_LETTERS] longer
         * than [typedLength]. A completion one or two letters longer is usually the typed word
         * itself or an inflection of it (`untie` -> `untied`, `loathe` -> `loathed`), and
         * rewriting that to a neighbour is a false correction. `teh` -> `tehran` and
         * `wich` -> `wichita` are 3 and 4 letters longer.
         *
         * [fetch] takes the number of results wanted. The first call asks for one, exactly as
         * before, so nothing changes unless this situation arises.
         */
        internal fun pickReplacementCandidate(
            isKnownWord: Boolean,
            typedLength: Int,
            fetch: (limit: Int) -> List<SuggestionResult>
        ): SuggestionResult? {
            val top = fetch(1).firstOrNull() ?: return null
            if (isKnownWord || top.distance > 0 || top.kind != SuggestionKind.CURRENT_WORD) return top
            if (top.candidate.length - typedLength < MIN_COMPLETION_EXTRA_LETTERS) return top
            return fetch(PREFIX_FALLBACK_LIMIT)
                .firstOrNull { it.kind == SuggestionKind.CURRENT_WORD && it.distance >= 1 }
                ?: top
        }

        private const val PREFIX_FALLBACK_LIMIT = 4

        /** The completion must be this many letters longer than the typed word for the fallback. */
        internal const val MIN_COMPLETION_EXTRA_LETTERS = 3

        /**
         * A dropped or added letter is only corrected towards a candidate of at least this many
         * letters. Short words (`ios` -> `is`) are too easily another real word minus a letter.
         */
        internal const val MIN_LENGTH_CHANGE_CANDIDATE_LENGTH = 4

        internal fun isSafeAutoReplaceCandidate(
            input: String,
            lookupWord: String,
            candidate: SuggestionResult?,
            settings: SuggestionSettings,
            isOrthographicVariant: Boolean,
            languageCode: String = ""
        ): Boolean {
            if (candidate == null) return false
            val isCaseVariant = isCaseOnlyVariant(input, candidate.candidate)
            if (candidate.kind != SuggestionKind.CURRENT_WORD) return false
            if (!isOrthographicVariant && !isCaseVariant && candidate.distance <= 0) return false
            if (candidate.distance > settings.maxAutoReplaceDistance) return false
            if (isAcronymLike(candidate.candidate) && !isAcronymLike(input)) return false
            if (!isCaseVariant &&
                input.firstOrNull()?.isLowerCase() == true &&
                candidate.candidate.firstOrNull()?.isUpperCase() == true
            ) {
                return false
            }
            val lengthDelta = candidate.candidate.length - input.length
            if (lengthDelta == 0) {
                return isOrthographicVariant || isCaseVariant || !changesFirstLetter(input, candidate.candidate)
            }
            if (lengthDelta == 1 && hasSingleRepeatedCharInsertion(input, candidate.candidate)) return true

            // A dropped or added letter inside the word is the most common typo there is. How far
            // a length change may go is a per-language decision (TypoShapeProfile); the distance
            // check above still bounds it by the user's Maximum correction distance.
            val profile = TypoShapeProfile.forLanguage(languageCode)
            if (
                profile.maxLengthDelta > 0 &&
                candidate.candidate.length >= MIN_LENGTH_CHANGE_CANDIDATE_LENGTH &&
                kotlin.math.abs(lengthDelta) <= profile.maxLengthDelta &&
                !TypoShapeProfile.isPureAffixChange(input, candidate.candidate) &&
                !changesFirstLetter(input, candidate.candidate)
            ) {
                return true
            }

            // Pure suffix/prefix growth or shortening is usually morphology/completion, not a typo.
            return isOrthographicVariant && lookupWord.length == candidate.candidate.length
        }

        internal fun recomposeApostropheCandidate(
            split: ApostropheSplit,
            candidate: String
        ): String? {
            val prefix = split.prefix
            val normalizedCandidate = normalizeApostrophes(candidate)
            val hasApostrophe = normalizedCandidate.contains('\'')
            val matchesPrefix = normalizedCandidate.length >= prefix.length &&
                    normalizedCandidate.substring(0, prefix.length).equals(prefix, ignoreCase = true)

            val rootPart = when {
                matchesPrefix -> candidate.substring(prefix.length)
                hasApostrophe -> return null // don't mix different apostrophe prefixes
                else -> candidate
            }
            val recasedRoot = CasingHelper.applyCasing(rootPart, split.root, forceLeadingCapital = false)
            return split.originalPrefix + recasedRoot
        }
    }
    
    // Track last replacement for undo
    private data class LastReplacement(
        val editor: InputConnection,
        val originalWord: String,
        val replacement: String,
        val committedText: String,
        val start: Int,
        val canLearn: Boolean
    )
    private var lastReplacement: LastReplacement? = null
    private var lastUndoOriginalWord: String? = null
    
    // An ordinary character or selection cancels immediate undo, but the user may
    // still be editing the just-corrected word manually until the next boundary.
    private var pendingRetype: LastReplacement? = null

    private fun canLearnPair(word: String, replacement: String, before: String?, start: Int): Boolean {
        fun plainWord(text: String): Boolean = text.length in 1..UnknownWordPolicy.MAX_LENGTH &&
            text.first().isLetter() && text.last().isLetter() &&
            normalizeApostrophes(text).all { it.isLetter() || it == '\'' }
        if (!plainWord(word) || !plainWord(replacement) || before == null) return false
        if (start > 0 && before.length <= word.length) return false
        return UnknownWordPolicy.standsAsFinishedWord("$before ", word)
    }

    private fun hasTrailingHardBoundary(textBeforeCursor: String): Boolean {
        var i = textBeforeCursor.length - 1
        while (i >= 0) {
            val normalized = rocks.pkb.plektra.core.Punctuation.normalizeApostrophe(textBeforeCursor[i])
            if (normalized.isWhitespace() || normalized in rocks.pkb.plektra.core.Punctuation.BOUNDARY) {
                i--
                continue
            }
            if (normalized.isLetterOrDigit() || normalized == '\'') {
                return false
            }
            return true
        }
        return false
    }

    // A primary dictionary hit can arrive before the suggestion worker. Secondary German
    // may veto it even with repairs off, but cannot supply a replacement.
    private fun secondaryGermanVetoes(word: String, personalized: Boolean): Boolean {
        if (word.length !in 6..48) return false
        val german = secondaryGermanRepositoryProvider()?.takeIf { it.isReady } ?: return false
        val cached = cachedCompoundAnalysisProvider(word)
        if (cached?.autoReplaceBlocked == true || cached?.verdict == WordVerdict.VALID_COMPOUND) return true

        // A non-blocking cache entry may belong to another language. Require a real
        // split in German alone, not just a plausible inflection of a single stem.
        val analysis = wordAnalyzer?.analyzeWordWithSnapshots(
            word = word,
            session = AnalysisSessionContext(
                sessionId = "ime-secondary-de",
                locale = Locale.GERMAN,
                usePersonalization = personalized,
                keyboardLayout = keyboardLayoutProvider(),
                allowNeuralRerank = false,
                recognitionOnly = true
            ),
            primaryRepository = german,
            maxCandidates = 1
        ) ?: return false
        return analysis.autoReplaceBlocked ||
            (analysis.verdict == WordVerdict.VALID_COMPOUND && analysis.exactSegments.size >= 2)
    }

    fun handleBoundary(
        keyCode: Int,
        event: KeyEvent?,
        tracker: CurrentWordTracker,
        inputConnection: InputConnection?,
        boundaryCharOverride: Char? = null,
        beforeCursor: String? = null
    ): ReplaceResult {
        // The uncorrected boundary paths have not edited the text since this read.
        val beforeBoundary = beforeCursor?.takeLast(32) ?: inputConnection?.getTextBeforeCursor(32, 0)?.toString()
        fun ensureTrailingSpace(connection: InputConnection): Boolean {
            val before = beforeBoundary ?: connection.getTextBeforeCursor(2, 0)?.toString().orEmpty()
            if (before.endsWith(" ")) {
                return false
            }
            connection.commitText(" ", 1)
            val afterCommit = connection.getTextBeforeCursor(2, 0)?.toString().orEmpty()
            if (afterCommit.endsWith(" ")) {
                return true
            }
            connection.sendKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_SPACE))
            connection.sendKeyEvent(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_SPACE))
            val afterKey = connection.getTextBeforeCursor(2, 0)?.toString().orEmpty()
            return afterKey.endsWith(" ")
        }

        fun commitBoundary(connection: InputConnection, boundary: Char, settings: SuggestionSettings): Boolean {
            if (settings.frenchPunctuationSpacing) {
                Punctuation.tryFrenchSpacing(connection, boundary)?.let { return it }
            }
            if (settings.commaSpace && boundary == Punctuation.COMMA_SPACE_PUNCTUATION) {
                return Punctuation.commitCommaSpace(connection, boundary)
            }
            return when (boundary) {
                ' ' -> ensureTrailingSpace(connection).also { committed ->
                    if (committed) AutoSpaceTracker.markAutoSpace()
                }
                else -> connection.commitText(boundary.toString(), 1)
            }
        }

        fun commitBoundaryAndReset(
            tracker: CurrentWordTracker,
            connection: InputConnection,
            boundary: Char?,
            settings: SuggestionSettings
        ): Boolean {
            if (boundary != null) {
                val committed = commitBoundary(connection, boundary, settings)
                tracker.reset()
                return committed
            }
            tracker.onBoundaryReached(null, connection)
            return false
        }

        val previous = pendingRetype
        clearPendingEdits()
        val unicodeChar = event?.unicodeChar ?: 0
        val boundaryChar = boundaryCharOverride ?: when {
            unicodeChar != 0 -> unicodeChar.toChar()
            keyCode == KeyEvent.KEYCODE_SPACE -> ' '
            keyCode == KeyEvent.KEYCODE_ENTER -> '\n'
            else -> punctuationBoundaryForKeyCode(keyCode)
        }
        val boundaryCommittedByTracker = boundaryChar != null && inputConnection != null

        val settings = settingsProvider()
        val trigger = triggerFromBoundaryChar(boundaryChar)
        if (inputConnection == null) {
            tracker.onBoundaryReached(boundaryChar, inputConnection)
            DebugCaptureStore.recordAutoCorrectionAttempt(
                before = tracker.currentWord,
                trigger = trigger,
                outcome = DebugCaptureStore.AutoCorrectionOutcome.NOT_APPLICABLE,
                reason = "no_input_connection"
            )
            return ReplaceResult(false, boundaryCommittedByTracker)
        }

        // If there's a non-word symbol between the last word and cursor (e.g., emoji), skip.
        if (hasTrailingHardBoundary(beforeBoundary.orEmpty())) {
            val boundaryCommitted = commitBoundaryAndReset(tracker, inputConnection, boundaryChar, settings)
            DebugCaptureStore.recordAutoCorrectionAttempt(
                before = tracker.currentWord,
                trigger = trigger,
                outcome = DebugCaptureStore.AutoCorrectionOutcome.SKIPPED,
                reason = "hard_boundary_before_cursor"
            )
            return ReplaceResult(false, boundaryCommitted)
        }

        val word = tracker.currentWord
        if (word.isBlank()) {
            val boundaryCommitted = commitBoundaryAndReset(tracker, inputConnection, boundaryChar, settings)
            DebugCaptureStore.recordAutoCorrectionAttempt(
                before = word,
                trigger = trigger,
                outcome = DebugCaptureStore.AutoCorrectionOutcome.NOT_APPLICABLE,
                reason = "empty_word"
            )
            return ReplaceResult(false, boundaryCommitted)
        }

        val apostropheSplit = splitApostropheWord(word)
        val lookupWord = apostropheSplit?.root ?: word

        fun keepWord(reason: String): ReplaceResult {
            DebugCaptureStore.recordAutoCorrectionAttempt(
                before = word,
                trigger = trigger,
                outcome = DebugCaptureStore.AutoCorrectionOutcome.SKIPPED,
                reason = reason
            )
            return ReplaceResult(false, commitBoundaryAndReset(tracker, inputConnection, boundaryChar, settings))
        }

        // Restoring the original in place is a veto. Typing it again elsewhere,
        // selecting a different word or merely backspacing a separator is not.
        if (previous != null && previous.editor === inputConnection && previous.originalWord == word &&
            replacementStart(inputConnection, word) == previous.start
        ) {
            exceptions.reject(
                word, previous.replacement,
                previous.canLearn && settings.personalizationEnabled &&
                    canLearnPair(word, previous.replacement, beforeCursor ?: beforeBoundary, previous.start)
            )
        }

        fun commitReplacement(replacement: String, source: String, distance: Int, kind: String): ReplaceResult {
            if (exceptions.blocks(word, replacement, settings.personalizationEnabled)) {
                return keepWord("rejected_by_user")
            }
            val output = Punctuation.withBoundary(
                replacement, boundaryChar, settings.frenchPunctuationSpacing, settings.commaSpace
            )
            val edit = tryReplaceBeforeCursor(inputConnection, word, output)
            tracker.reset()
            val start = when (edit) {
                is CursorEdit.Accepted -> edit.start
                CursorEdit.Rejected -> return ReplaceResult(false, false)
                CursorEdit.Unavailable -> return ReplaceResult(false, false, replacementUnavailable = true)
            }

            if (settings.personalizationEnabled) repository.markUsed(replacement)
            val correction = LastReplacement(
                inputConnection, word, replacement, output, start,
                settings.personalizationEnabled && canLearnPair(word, replacement, beforeCursor ?: beforeBoundary, start)
            )
            pendingRetype = correction
            // Backspace immediately after punctuation should remove the punctuation as usual.
            if (boundaryChar == null || boundaryChar.isWhitespace()) lastReplacement = correction
            if (output.endsWith(' ')) AutoSpaceTracker.markAutoSpace() else AutoSpaceTracker.clear()
            DebugCaptureStore.recordAutoCorrectionCommit(
                before = word,
                after = replacement,
                trigger = trigger,
                source = source,
                distance = distance,
                kind = kind
            )
            return ReplaceResult(true, true, replacement)
        }

        val exactReplacement = if (settings.textReplacementsEnabled) {
            exactReplacementProvider?.invoke(word, boundaryChar)
        } else {
            null
        }
        exactReplacement?.let { replacement ->
            return commitReplacement(replacement, "TEXT_REPLACEMENT", 0, SuggestionKind.CURRENT_WORD.name)
        }

        if (!settings.autoReplaceOnSpaceEnter || settings.maxAutoReplaceDistance <= 0) {
            val boundaryCommitted = commitBoundaryAndReset(tracker, inputConnection, boundaryChar, settings)
            DebugCaptureStore.recordAutoCorrectionAttempt(
                before = word,
                trigger = trigger,
                outcome = DebugCaptureStore.AutoCorrectionOutcome.NOT_APPLICABLE,
                reason = "auto_replace_disabled"
            )
            return ReplaceResult(false, boundaryCommitted)
        }

        // Preserve explicit text rules above. Dictionary corrections, including the
        // primary case shortcut, must respect spelling in every active language.
        if (!repository.isReady || repository.containsSpelling(word) || otherSpellingProtected(word)) {
            return keepWord("protected_spelling")
        }
        val primaryEntries = if (lookupWord.isNotBlank()) {
            repository.topByNormalized(
                WordNormalization.normalizeForDictionary(lookupWord, Locale.ROOT),
                limit = 8,
                usePersonalization = settings.personalizationEnabled
            )
        } else emptyList()
        val hasExactPrimaryCase = primaryEntries.any { it.word == lookupWord }
        if (!hasExactPrimaryCase && word == lookupWord && word.any { it.isLetter() } && word.none { it.isUpperCase() }) {
            primaryEntries.firstOrNull {
                it.word.equals(word, ignoreCase = true) && it.word.any { ch -> ch.isUpperCase() }
            }?.let {
                if (isAcronymLike(it.word)) return keepWord("acronym_candidate")
                return commitReplacement(it.word, "PRIMARY_CASE", 0, SuggestionKind.CURRENT_WORD.name)
            }
        }

        val spellingUnknown = accentPromotionAllowed(word, settings.personalizationEnabled)
        // An elided French article provides language context that a bare root lacks.
        // Keep exact whole forms and exact French roots in every case.
        val frenchAccent = if (settings.accentMatching && spellingUnknown &&
            apostropheSplit?.prefix?.lowercase(Locale.ROOT) in FRENCH_ELISIONS &&
            lookupWord.all { it.isLowerCase() }
        ) {
            frenchRepositoryProvider()?.takeIf {
                it.isReady && it.getExactWordFrequency(lookupWord, settings.personalizationEnabled) == 0
            }?.let { orthographicVariant(it, lookupWord, settings.personalizationEnabled) }
        } else null
        val promoteAccent = frenchAccent != null || (settings.accentMatching && spellingUnknown &&
            (word == lookupWord || accentPromotionAllowed(lookupWord, settings.personalizationEnabled)))
        // A known elision protects the entire spelling. Other known words can
        // still need a primary case correction or an accent from another locale.
        if (apostropheSplit != null && !spellingUnknown) return keepWord("known_word")
        val isKnownWord = knownWordProvider?.invoke(lookupWord) ?: repository.isKnownWord(lookupWord)
        if (isKnownWord && hasExactPrimaryCase && !promoteAccent) return keepWord("known_word")

        val orthographicEntry = frenchAccent ?: if (promoteAccent) {
            orthographicVariant(repository, lookupWord, settings.personalizationEnabled)
        } else null

        val topRaw = orthographicEntry?.let { entry ->
            SuggestionResult(entry.word, 0, Double.MAX_VALUE, entry.source, SuggestionKind.CURRENT_WORD)
        } ?: pickReplacementCandidate(isKnownWord, lookupWord.length) { limit ->
            suggestionEngine.suggest(
                lookupWord,
                limit = limit,
                includeAccentMatching = settings.accentMatching,
                useKeyboardProximity = settings.useKeyboardProximity,
                useEditTypeRanking = settings.useEditTypeRanking,
                usePersonalization = settings.personalizationEnabled,
                allowAccentPromotion = promoteAccent
            )
        }
        // Suggestion ranking can assign zero distance to completions. Replacement safety
        // uses the actual distance of the dictionary root before restoring its prefix.
        val replacementCandidate = topRaw?.let {
            if (it.distance == 0) it.copy(distance = suggestionEngine.editDistance(
                lookupWord, it.candidate, settings.maxAutoReplaceDistance
            ).takeIf { distance -> distance >= 0 } ?: (settings.maxAutoReplaceDistance + 1)) else it
        }
        val top = replacementCandidate?.let {
            if (apostropheSplit != null) {
                val recomposed = recomposeApostropheCandidate(apostropheSplit, it.candidate) ?: return@let null
                it.copy(candidate = recomposed)
            } else {
                it
            }
        }
        
        // Safety checks for auto-replace
        val isOrthographicVariant = top != null && isAccentOnlyVariant(word, top.candidate)
        val isCaseVariant = top != null && isCaseOnlyVariant(word, top.candidate)
        val minWordLength = if (isOrthographicVariant) 2 else 3 // Allow short orthographic fixes (e.g., "ja" -> "já")
        val maxLengthRatio = 1.25 // Keep as a fallback guard for longer typo candidates.
        
        val isExactKnownWord = repository.getExactWordFrequency(lookupWord, settings.personalizationEnabled) > 0

        // 1. Evaluate legacy candidate safety FIRST so an unsafe legacy candidate cannot block a safe compound repair.
        val isSafeLegacyCandidate = isSafeAutoReplaceCandidate(
            input = word,
            lookupWord = lookupWord,
            candidate = top,
            settings = settings,
            isOrthographicVariant = isOrthographicVariant,
            languageCode = languageProvider()
        )
        val legacyShouldReplace = top != null
            && (!isOrthographicVariant || promoteAccent)
            && (!isKnownWord || (isCaseVariant && !hasExactPrimaryCase) || (isOrthographicVariant && (!isExactKnownWord || frenchAccent != null)))
            && isSafeLegacyCandidate
            && lookupWord.length >= minWordLength
            && (top.candidate.length <= (word.length * maxLengthRatio).toInt() ||
                hasSingleRepeatedCharInsertion(word, top.candidate))

        // 2. Compound analysis when enabled by the active settings:
        // Reuse any already-completed off-main-thread contextual/ONNX analysis first (0 ms);
        // otherwise run strictly synchronous Phase-1 fastpath (allowNeuralRerank = false) so
        // native ONNX inference NEVER blocks an IME key event.
        val analysisLocale = localeProvider()
        val dutchProtection = analysisLocale.language == "nl"
        val checkExistingReplacement = legacyShouldReplace && lookupWord.length >= 6 &&
            (analysisLocale.language == "de" || dutchProtection)
        val compoundAnalysis = if (
            // Protect an existing correction independently of permission to propose a repair.
            (checkExistingReplacement || (!legacyShouldReplace && settings.compoundAutocorrectEnabled)) &&
            wordAnalyzer != null &&
            !isKnownWord
        ) {
            cachedCompoundAnalysisProvider(lookupWord) ?: run {
                val (sessionId, boundedContext) = contextSnapshotProvider()
                wordAnalyzer?.analyzeWord(
                    word = lookupWord,
                    session = AnalysisSessionContext(
                        sessionId = sessionId,
                        locale = analysisLocale,
                        precedingText = boundedContext,
                        priority = AnalysisPriority.IME_INTERACTIVE,
                        usePersonalization = settings.personalizationEnabled,
                        keyboardLayout = keyboardLayoutProvider(),
                        allowNeuralRerank = false,
                        recognitionOnly = legacyShouldReplace || dutchProtection
                    ),
                    maxCandidates = 3
                )
            }
        } else {
            null
        }
        if (compoundAnalysis?.autoReplaceBlocked == true || compoundAnalysis?.verdict == WordVerdict.VALID_COMPOUND ||
            (legacyShouldReplace && !isKnownWord && analysisLocale.language != "de" &&
                secondaryGermanVetoes(lookupWord, settings.personalizationEnabled))
        ) {
            val boundaryCommitted = commitBoundaryAndReset(tracker, inputConnection, boundaryChar, settings)
            return ReplaceResult(false, boundaryCommitted)
        }

        val compoundTop: SuggestionResult? = if (!dutchProtection && !legacyShouldReplace && compoundAnalysis != null) {
            val bestCand = compoundAnalysis.candidates.firstOrNull()
            val safeRoot = compoundAnalysis.safeAutoReplaceCandidate()
            val allowedByDistance = bestCand != null && bestCand.distance <= settings.maxAutoReplaceDistance
            val allowedByAccent = bestCand != null &&
                (bestCand.origin != CandidateOrigin.ORTHOGRAPHIC_VARIANT || settings.accentMatching)
            if (safeRoot != null && bestCand != null && allowedByDistance && allowedByAccent) {
                val finalCandidate = if (apostropheSplit != null) {
                    recomposeApostropheCandidate(apostropheSplit, safeRoot)
                } else {
                    safeRoot
                }
                finalCandidate?.let {
                    SuggestionResult(
                        candidate = it,
                        distance = bestCand.distance,
                        score = bestCand.score,
                        source = SuggestionSource.MAIN,
                        kind = SuggestionKind.CURRENT_WORD
                    )
                }
            } else {
                null
            }
        } else {
            null
        }

        val effectiveTop = if (legacyShouldReplace) top else compoundTop
        if (effectiveTop != null) {
            val replacement = applyCasing(effectiveTop.candidate, word)
            if (isAcronymLike(replacement) && !isAcronymLike(word)) return keepWord("acronym_candidate")
            if (replacement == word) {
                DebugCaptureStore.recordAutoCorrectionAttempt(
                    before = word,
                    trigger = trigger,
                    source = effectiveTop.source.name,
                    after = effectiveTop.candidate,
                    outcome = DebugCaptureStore.AutoCorrectionOutcome.SKIPPED,
                    reason = "same_replacement",
                    distance = effectiveTop.distance,
                    kind = effectiveTop.kind.name
                )
                val boundaryCommitted = commitBoundaryAndReset(tracker, inputConnection, boundaryChar, settings)
                return ReplaceResult(false, boundaryCommitted)
            }
            return commitReplacement(replacement, effectiveTop.source.name, effectiveTop.distance, effectiveTop.kind.name)
        }

        val skipReason = when {
            top == null -> "no_suggestion"
            isKnownWord && !isCaseVariant && !(isOrthographicVariant && !isExactKnownWord) -> "known_word"
            top.distance > settings.maxAutoReplaceDistance -> "distance_too_high"
            top.kind != SuggestionKind.CURRENT_WORD -> "not_current_word"
            !isOrthographicVariant && !isCaseVariant && top.distance <= 0 -> "not_edit_distance"
            word.all { it.isLowerCase() } && isAcronymLike(top.candidate) -> "acronym_candidate"
            !isSafeLegacyCandidate -> "unsafe_shape"
            lookupWord.length < minWordLength -> "word_too_short"
            top.candidate.length > (word.length * maxLengthRatio).toInt() &&
                !hasSingleRepeatedCharInsertion(word, top.candidate) -> "candidate_too_long"
            else -> "constraints_not_met"
        }
        DebugCaptureStore.recordAutoCorrectionAttempt(
            before = word,
            trigger = trigger,
            source = top?.source?.name ?: "UNKNOWN",
            after = top?.candidate,
            outcome = DebugCaptureStore.AutoCorrectionOutcome.SKIPPED,
            reason = skipReason,
            distance = top?.distance,
            kind = top?.kind?.name
        )

        val boundaryCommitted = commitBoundaryAndReset(tracker, inputConnection, boundaryChar, settings)
        return ReplaceResult(false, boundaryCommitted)
    }

    fun handleBackspaceUndo(
        keyCode: Int,
        inputConnection: InputConnection?
    ): Boolean {
        val settings = settingsProvider()
        if (!settings.autoReplaceOnSpaceEnter || keyCode != KeyEvent.KEYCODE_DEL || inputConnection == null) {
            return false
        }

        val replacement = lastReplacement ?: return false
        lastReplacement = null
        if (replacement.editor !== inputConnection) return false
        replaceBeforeCursor(
            inputConnection, replacement.committedText, replacement.originalWord, replacement.start
        ) ?: return false
        AutoSpaceTracker.clear()

        pendingRetype = null
        exceptions.reject(
            replacement.originalWord, replacement.replacement,
            replacement.canLearn && settings.personalizationEnabled
        )
        lastUndoOriginalWord = replacement.originalWord

        return true
    }

    fun clearLastReplacement() {
        lastReplacement = null
    }
    
    internal fun clearPendingEdits() {
        clearLastReplacement()
        pendingRetype = null
        lastUndoOriginalWord = null
    }

    private fun applyCasing(candidate: String, original: String): String {
        return CasingHelper.applyCasing(candidate, original, forceLeadingCapital = false)
    }

    fun consumeLastUndoOriginalWord(): String? {
        val word = lastUndoOriginalWord
        lastUndoOriginalWord = null
        return word
    }
}
