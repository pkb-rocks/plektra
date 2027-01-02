package rocks.pkb.plektra.core.suggestions

import android.content.Context
import android.content.res.AssetManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.KeyCharacterMap
import android.view.KeyEvent
import android.view.inputmethod.ExtractedTextRequest
import android.view.inputmethod.InputConnection
import android.util.Log
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.CancellationException
import java.util.Locale
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import rocks.pkb.plektra.core.AutoSpaceTracker
import rocks.pkb.plektra.core.Punctuation
import rocks.pkb.plektra.core.DeferredPunctuationSpaceTracker
import rocks.pkb.plektra.inputmethod.AutoCorrector
import rocks.pkb.plektra.inputmethod.NotificationHelper

class SuggestionController(
    context: Context,
    private val assets: AssetManager,
    private val settingsProvider: () -> SuggestionSettings,
    isEnabled: () -> Boolean = { true },
    debugLogging: Boolean = false,
    private val onSuggestionsUpdated: (List<SuggestionResult>) -> Unit,
    private var currentLocale: Locale = Locale.ITALIAN,
    private val keyboardLayoutProvider: () -> String = { "qwerty" },
    private val dictionaryRepositoryFactory: ((
        Context,
        AssetManager,
        UserDictionaryStore,
        Locale,
        Boolean
    ) -> DictionaryRepository)? = null,
    nextWordPredictorOverride: NextWordPredictor? = null,
    private val activeSuggestionLocalesProvider: (() -> List<Locale>)? = null,
    // False before the user unlocks: dictionaries, learned words and n-grams live in credential storage.
    private val isStorageAvailable: () -> Boolean = { true },
    unknownWordStatsOverride: UnknownWordStatsRepository? = null,
    private val contextLmReranker: ContextLanguageModelReranker = NoOpContextLanguageModelReranker,
    val priorityArbiter: AnalysisPriorityArbiter = AnalysisPriorityArbiter.SHARED,
    private val editorSessionGenerationProvider: () -> Long = { 0L },
    // Whether any feature needs the dictionaries in memory; see [updateDictionaryDemand].
    private val dictionariesNeeded: () -> Boolean = { true }
) {

    private val appContext = context.applicationContext
    private val destroyed = AtomicBoolean()
    private val isEnabled = { !destroyed.get() && isEnabled() }

    /**
     * Relative weights of the character following [prefix] among dictionary words of the active
     * language, or null while the dictionary is not loaded. Used by on-screen key correction.
     */
    fun nextCharWeights(prefix: String): Map<Char, Float>? {
        val repository = dictionaryRepository
        if (!repository.isReady || prefix.isEmpty()) return null
        val weights = HashMap<Char, Float>()
        for (entry in repository.lookupByPrefixMerged(prefix, 400)) {
            val word = entry.word.lowercase(currentLocale)
            if (word.length <= prefix.length || !word.startsWith(prefix)) continue
            // Frequencies are on a logarithmic 0..255 scale.
            weights.merge(word[prefix.length], kotlin.math.exp(entry.frequency / 24f), Float::plus)
        }
        return weights
    }
    private val debugLogging: Boolean = debugLogging
    private val userDictionaryStore = UserDictionaryStore()
    private val dictionaryRepositoryCache = mutableMapOf<String, DictionaryRepository>()
    private var dictionaryRepository: DictionaryRepository = createDictionaryRepository(currentLocale)
    private var suggestionEngine = SuggestionEngine(dictionaryRepository, locale = currentLocale, debugLogging = debugLogging).apply {
        setKeyboardLayout(keyboardLayoutProvider())
    }
    private var tracker = CurrentWordTracker(
        onWordChanged = { word ->
            dismissedNextWords = emptySet()
            updateSuggestionsForWord(word)
        },
        onWordReset = {
            cancelPendingWordSuggestions()
            pendingAddUserWord = null
            publishEmptySuggestions()
        },
        autoSpacePunctuationProvider = { settingsProvider().autoSpacePunctuation }
    )
    val epochCoordinator: SuggestionEpochCoordinator = SuggestionEpochCoordinator()
    // A slow rerank can exhaust the strip deadline and discard the entire local analysis,
    // including its replacement veto. The leading candidate alone can establish that veto.
    private val compoundReranker = object : ContextLanguageModelReranker by contextLmReranker {
        override fun rerankCandidates(
            session: AnalysisSessionContext,
            typed: String,
            candidates: List<WordCorrectionCandidate>,
            deadlineMs: Long
        ): List<WordCorrectionCandidate> {
            if (session.priority == AnalysisPriority.IME_INTERACTIVE && session.locale.language == "de" &&
                candidates.firstOrNull()?.autoReplaceBlocked == true
            ) return candidates
            return contextLmReranker.rerankCandidates(session, typed, candidates, deadlineMs)
        }
    }

    val wordAnalyzer: WordAnalyzer = GermanCompoundAnalyzer(
        primaryRepositoryProvider = { dictionaryRepository },
        extraRepositoriesProvider = { activeExtraSuggestionEngines().map { it.repository } },
        lmRerankerProvider = {
            if (settingsProvider().neuralLmRerankEnabled) compoundReranker else NoOpContextLanguageModelReranker
        },
        priorityArbiter = priorityArbiter
    )
    private val correctionExceptions = AutoReplaceExceptions {
        appContext.takeIf { isEnabled() && isStorageAvailable() }
    }
    private var autoReplaceController = createAutoReplaceController()
    private val ownedNGramStore = if (nextWordPredictorOverride == null) UserNGramStore(appContext) else null
    private val nextWordPredictor = nextWordPredictorOverride ?: NextWordPredictor(checkNotNull(ownedNGramStore))
    private val unknownWordLearner = UnknownWordLearner(
        store = { unknownWordStatsOverride ?: UnknownWordStore.shared(appContext) },
        executor = UnknownWordLearningStorage.executor,
        postToMain = { task -> cursorHandler.post(task) },
        onThresholdReached = { spelling -> learnUnknownWord(spelling) }
    )
    private val extraSuggestionEngines = mutableMapOf<String, SuggestionLanguageEngine>()

    private data class SuggestionLanguageEngine(
        val locale: Locale,
        val repository: DictionaryRepository,
        val engine: SuggestionEngine
    )

    private fun createDictionaryRepository(locale: Locale): DictionaryRepository {
        val cacheKey = dictionaryCacheKey(locale)
        return dictionaryRepositoryCache.getOrPut(cacheKey) {
            dictionaryRepositoryFactory?.invoke(appContext, assets, userDictionaryStore, locale, debugLogging)
                ?: AndroidDictionaryRepository(
                appContext,
                assets,
                userDictionaryStore,
                baseLocale = locale,
                debugLogging = debugLogging
            )
        }
    }

    private fun dictionaryCacheKey(locale: Locale): String {
        return locale.language
            .takeIf { it.isNotBlank() }
            ?.lowercase(Locale.ROOT)
            ?: locale.toLanguageTag().lowercase(Locale.ROOT)
    }

    private fun createAutoReplaceController(): AutoReplaceController {
        return AutoReplaceController(
            repository = dictionaryRepository,
            suggestionEngine = suggestionEngine,
            settingsProvider = settingsProvider,
            knownWordProvider = { word -> isKnownWordInActiveDictionaries(word) },
            exceptions = correctionExceptions,
            otherSpellingProtected = { word ->
                activeExtraSuggestionEngines().any { extra ->
                    if (!extra.repository.isReady) {
                        // A dictionary reload can leave the secondary language cold
                        // when the suggestion strip is hidden.
                        scheduleRepositoryLoad(extra.repository, refreshAfterLoad = false)
                        true
                    } else {
                        extra.repository.containsSpelling(word)
                    }
                }
            },
            accentPromotionAllowed = { word, personalized ->
                (listOf(dictionaryRepository) + activeExtraSuggestionEngines().map { it.repository })
                    .allowsAccentPromotion(word, personalized)
            },
            secondaryGermanRepositoryProvider = {
                if (!isEnabled()) null
                else activeExtraSuggestionEngines().firstOrNull { it.locale.language == "de" }?.repository
            },
            frenchRepositoryProvider = {
                if (!isEnabled()) null
                else if (currentLocale.language == "fr") dictionaryRepository.takeIf { it.isReady }
                else activeExtraSuggestionEngines().firstOrNull { it.locale.language == "fr" && it.repository.isReady }?.repository
            },
            wordAnalyzer = wordAnalyzer,
            localeProvider = { currentLocale },
            keyboardLayoutProvider = keyboardLayoutProvider,
            contextSnapshotProvider = { currentBoundedContextSnapshot("") },
            cachedCompoundAnalysisProvider = { word ->
                lastWorkerCompoundAnalysis?.takeIf {
                    it.word == word && it.editor == editorSessionGenerationProvider() &&
                        it.generation == suggestionGeneration.get()
                }?.analysis
            },
            exactReplacementProvider = { word, boundaryChar ->
                val boundary = boundaryChar ?: ' '
                val suggestionsActive = isEnabled()
                val extraEngines = if (suggestionsActive) activeExtraSuggestionEngines() else emptyList()
                val activeLanguages = activeLanguageCodesForReplacements(extraEngines)
                AutoCorrector.processText(
                    textBeforeCursor = word + boundary,
                    locale = currentLocale.language,
                    context = appContext,
                    isKnownWord = { candidate ->
                        isKnownWordInActiveDictionaries(
                            word = candidate,
                            suggestionsActive = suggestionsActive,
                            extraEngines = extraEngines
                        )
                    },
                    activeLanguages = activeLanguages,
                    isKnownWordInOtherActiveLanguage = { candidate, ruleLanguage ->
                        isExactWordInOtherActiveDictionary(
                            word = candidate,
                            excludedLanguage = ruleLanguage,
                            suggestionsActive = suggestionsActive,
                            extraEngines = extraEngines
                        )
                    }
                )?.takeIf { (original, replacement) ->
                    original == word && replacement != word
                }?.second
            }
        )
    }
    
    /**
     * Updates the locale and reloads the dictionary for the new language.
     */
    fun reloadDictionaries() = updateLocale(currentLocale, forceReload = true)

    fun updateLocale(newLocale: Locale, forceReload: Boolean = false) {
        if (newLocale == currentLocale && !forceReload) return
        val preserveInputContext = forceReload && newLocale == currentLocale
        if (forceReload) dictionaryRepositoryCache.clear()
        
        // Cancel previous load job if still running to prevent conflicts
        currentLoadJob?.cancel()
        currentLoadJob = null
        cancelPendingWordSuggestions()
        if (!preserveInputContext) pendingInitialContextConnection = null
        pendingPrimaryRefreshAfterLoad = false
        pendingExtraRefreshAfterLoad = false
        
        if (newLocale != currentLocale) unknownWordLearner.discard()
        currentLocale = newLocale
        dictionaryRepository = createDictionaryRepository(currentLocale)
        suggestionEngine = SuggestionEngine(dictionaryRepository, locale = currentLocale, debugLogging = debugLogging).apply {
            setKeyboardLayout(keyboardLayoutProvider())
        }
        autoReplaceController = createAutoReplaceController()
        extraSuggestionEngines.clear()
        
        if (!preserveInputContext) {
            previousCompletedWord = null
            sentenceStartPending = true
            neutralSentenceStart = false
            tracker.reset()
        }
        pendingAddUserWord = null
        publishEmptySuggestions()
        // Keep the active word and pending cursor context when only dictionary files changed.
        schedulePrimaryDictionaryLoad(refreshAfterLoad = true)
    }

    /**
     * Updates the keyboard layout for proximity-based ranking.
     */
    fun updateKeyboardLayout(layout: String) {
        suggestionEngine.setKeyboardLayout(layout)
        extraSuggestionEngines.values.forEach { it.engine.setKeyboardLayout(layout) }
    }

    private val latestSuggestions: AtomicReference<List<SuggestionResult>> = AtomicReference(emptyList())
    @Volatile private var latestSuggestionsPersonalized: Boolean = false
    // Orders final suggestion publication (cache write + listener delivery) against cross-thread
    // OFF invalidation without ever holding this lock across repository lookups or background UI calls.
    private val publishLock = Any()
    // Dedicated IO scope so dictionary preload never blocks the main thread.
    private val loadScope = CoroutineScope(Dispatchers.IO)
    private val suggestionScope = CoroutineScope(Dispatchers.Default)
    // Parent of every dictionary load, so that a release cancels primary and extra loads together.
    private var dictionaryLoads = SupervisorJob(loadScope.coroutineContext.job)
    private var dictionaryGeneration = 0
    // The answer of [dictionariesNeeded] as of the last [updateDictionaryDemand]. Read on every
    // key while nothing is loaded, where resolving subtypes and input devices would be too slow.
    private var dictionariesWanted = dictionariesNeeded()
    private var releaseRunnable: Runnable? = null
    private var currentLoadJob: Job? = null
    private val suggestionJob = AtomicReference<Job?>(null)
    private val cursorHandler = Handler(Looper.getMainLooper())
    private var cursorRunnable: Runnable? = null
    private val cursorDebounceMs = 120L
    // A range is display-only. Empty means pending or unreadable, null means no range.
    private var selectionPreview: String? = null
    private var pendingAddUserWord: String? = null
    private data class CompoundSnapshot(
        val word: String, val editor: Long, val generation: Int, val analysis: WordAnalysisResult
    )
    private var lastWorkerCompoundAnalysis: CompoundSnapshot? = null
    private val inputSessionCounter = java.util.concurrent.atomic.AtomicLong(1L)
    private val recentContextLock = Any()
    private val recentContextWords = ArrayDeque<String>(8)
    private var dismissedNextWords = emptySet<String>()
    private var previousCompletedWord: String? = null
        set(value) {
            if (field != value) dismissedNextWords = emptySet()
            field = value
            synchronized(recentContextLock) {
                if (value == null) {
                    recentContextWords.clear()
                    inputSessionCounter.incrementAndGet()
                } else if (recentContextWords.lastOrNull() != value) {
                    if (recentContextWords.size >= 8) recentContextWords.removeFirst()
                    recentContextWords.addLast(value)
                }
            }
        }

    private fun currentBoundedContextSnapshot(fallbackWord: String): Pair<String, String> {
        val sessionId = "ime-ed-${editorSessionGenerationProvider()}-s-${inputSessionCounter.get()}"
        val contextText = synchronized(recentContextLock) {
            if (recentContextWords.isEmpty()) fallbackWord else recentContextWords.joinToString(" ")
        }.takeLast(128)
        return sessionId to contextText
    }
    private var pendingInitialContextConnection: InputConnection? = null
    @Volatile private var pendingPrimaryRefreshAfterLoad: Boolean = false
    @Volatile private var pendingExtraRefreshAfterLoad: Boolean = false
    private val suggestionGeneration = AtomicInteger(0)
    // The previous strip stays visible while this generation computes prefix matches.
    private var prefixGeneration = -1
    private var sentenceStartPending: Boolean = true
    private var neutralSentenceStart = false

    private data class PublishedSuggestionsSnapshot(
        val suggestions: List<SuggestionResult>,
        val personalized: Boolean,
        val generation: Int
    )

    private fun cancelPendingWordSuggestions() {
        lastWorkerCompoundAnalysis = null
        val jobToCancel = synchronized(publishLock) {
            suggestionGeneration.incrementAndGet()
            epochCoordinator.nextEpoch()
            suggestionJob.getAndSet(null)
        }
        jobToCancel?.cancel()
    }

    private fun publishEmptySuggestions() {
        // A second boundary can clear the strip while the tracker is already empty.
        if (suggestionJob.get() != null) cancelPendingWordSuggestions()
        synchronized(publishLock) {
            latestSuggestionsPersonalized = false
            latestSuggestions.set(emptyList())
            suggestionsListener?.invoke(emptyList())
        }
    }

    /**
     * Thread-safe immediate privacy barrier used when personalization is turned off from a
     * non-main thread (for example, live backup restore) before [onSettingsChanged] runs on main.
     * Performs no repository lookups or UI callbacks; cancels any active job outside [publishLock].
     */
    fun invalidatePersonalizedSuggestionsImmediately() {
        val jobToCancel = synchronized(publishLock) {
            suggestionGeneration.incrementAndGet()
            latestSuggestionsPersonalized = false
            latestSuggestions.set(emptyList())
            suggestionJob.getAndSet(null)
        }
        jobToCancel?.cancel()
    }

    private fun updateSuggestionsForWord(
        word: String,
        clearPublishedSuggestions: Boolean = false
    ) {
        val settings = settingsProvider()
        if (!isEnabled() || !settings.suggestionsEnabled || word.isBlank() || word.length > 48) {
            cancelPendingWordSuggestions()
            pendingAddUserWord = null
            publishEmptySuggestions()
            return
        }
        if (debugLogging) {
            Log.d("PlektraIME", "trackerWordChanged='$word' len=${word.length}")
        }

        val preview = selectionPreview != null
        val wordSnapshot = word
        val editor = editorSessionGenerationProvider()
        val (sessionIdSnapshot, boundedContextSnapshot) = currentBoundedContextSnapshot("")
        val localeSnapshot = currentLocale
        val layoutSnapshot = keyboardLayoutProvider()
        val primaryRepository = dictionaryRepository
        // Bounded hash lookup stays strictly outside publishLock.
        val initialPendingCandidate = if (preview) null else addWordCandidateFor(wordSnapshot, primaryRepository, settings)

        var generation = 0
        var epoch = 0L
        var activeSettings = settings
        var shouldLaunch = false
        var previousJob: Job? = null
        synchronized(publishLock) {
            val currentSettings = settingsProvider()
            previousJob = suggestionJob.getAndSet(null)
            generation = suggestionGeneration.incrementAndGet()
            prefixGeneration = generation
            epoch = epochCoordinator.nextEpoch()
            if (!isEnabled() || !currentSettings.suggestionsEnabled) {
                pendingAddUserWord = null
                latestSuggestionsPersonalized = false
                latestSuggestions.set(emptyList())
                suggestionsListener?.invoke(emptyList())
            } else {
                activeSettings = currentSettings
                if (clearPublishedSuggestions || (!currentSettings.personalizationEnabled && latestSuggestionsPersonalized)) {
                    latestSuggestionsPersonalized = false
                    latestSuggestions.set(emptyList())
                }
                pendingAddUserWord = if (currentSettings.showAddWordButton) initialPendingCandidate else null
                suggestionsListener?.invoke(latestSuggestions.get())
                shouldLaunch = true
            }
        }
        previousJob?.cancel()
        if (!shouldLaunch) return

        val personalizedSnapshot = activeSettings.personalizationEnabled
        val extraEngines = activeExtraSuggestionEngines()
        val activeRepositories = listOf(primaryRepository) + extraEngines.map { it.repository }
        val extraRepositories = extraEngines.mapNotNull { extra ->
            if (!extra.repository.isReady) {
                scheduleRepositoryLoad(extra.repository, refreshAfterLoad = true)
                null
            } else {
                extra.locale to extra.repository
            }
        }

        fun publishWord(next: List<SuggestionResult>, analysis: WordAnalysisResult?) {
            val preCheckSettings = settingsProvider()
            if (
                editor != editorSessionGenerationProvider() ||
                !isEnabled() ||
                !preCheckSettings.suggestionsEnabled ||
                generation != suggestionGeneration.get() ||
                !epochCoordinator.isEpochCurrent(epoch) ||
                (selectionPreview ?: tracker.currentWord) != wordSnapshot ||
                (personalizedSnapshot && !preCheckSettings.personalizationEnabled)
            ) {
                return
            }
            // Repository lookup runs strictly outside publishLock.
            val pendingCandidate = if (preview) null else addWordCandidateFor(wordSnapshot, primaryRepository, preCheckSettings)

            synchronized(publishLock) {
                val currentSettings = settingsProvider()
                if (
                    editor != editorSessionGenerationProvider() ||
                    !isEnabled() ||
                    !currentSettings.suggestionsEnabled ||
                    generation != suggestionGeneration.get() ||
                    !epochCoordinator.isEpochCurrent(epoch) ||
                    (selectionPreview ?: tracker.currentWord) != wordSnapshot ||
                    (personalizedSnapshot && !currentSettings.personalizationEnabled)
                ) {
                    return
                }
                val committed = epochCoordinator.commitOnce(
                    SuggestionSnapshot(inputEpoch = epoch, slots = next)
                ) { snapshot ->
                    lastWorkerCompoundAnalysis = if (preview) null else analysis?.let {
                        CompoundSnapshot(wordSnapshot, editor, generation, it)
                    }
                    pendingAddUserWord = if (currentSettings.showAddWordButton) pendingCandidate else null
                    latestSuggestionsPersonalized = personalizedSnapshot && snapshot.slots.isNotEmpty()
                    latestSuggestions.set(snapshot.slots)
                    suggestionsListener?.invoke(snapshot.slots)
                }
                if (!committed) return
            }
        }

        val launchedJob = suggestionScope.launch {
            // Coalesce key repeat/backspace bursts before doing CPU-bound dictionary work.
            delay(40)
            if (generation != suggestionGeneration.get()) return@launch
            if (personalizedSnapshot && !settingsProvider().personalizationEnabled) return@launch
            val promoteAccent = activeSettings.accentMatching && activeRepositories.allowsAccentPromotion(wordSnapshot, personalizedSnapshot)
            val primary = if (primaryRepository.isReady) {
                SuggestionEngine(primaryRepository, locale = localeSnapshot, debugLogging = debugLogging).apply {
                    setKeyboardLayout(layoutSnapshot)
                }.suggest(
                    wordSnapshot,
                    activeSettings.maxSuggestions,
                    activeSettings.accentMatching,
                    activeSettings.useKeyboardProximity,
                    activeSettings.useEditTypeRanking,
                    personalizedSnapshot,
                    allowAccentPromotion = promoteAccent
                )
            } else {
                emptyList()
            }

            coroutineContext.ensureActive()
            val extraSuggestions = extraRepositories.flatMap { (locale, repository) ->
                coroutineContext.ensureActive()
                SuggestionEngine(repository, locale = locale, debugLogging = debugLogging).apply {
                    setKeyboardLayout(layoutSnapshot)
                }.suggest(
                    wordSnapshot,
                    activeSettings.maxSuggestions,
                    activeSettings.accentMatching,
                    activeSettings.useKeyboardProximity,
                    activeSettings.useEditTypeRanking,
                    personalizedSnapshot,
                    allowAccentPromotion = promoteAccent
                )
            }

            coroutineContext.ensureActive()
            if (generation != suggestionGeneration.get() || !epochCoordinator.isEpochCurrent(epoch)) return@launch
            if (personalizedSnapshot && !settingsProvider().personalizationEnabled) return@launch
            val merged = if (extraSuggestions.isEmpty()) {
                primary.take(activeSettings.maxSuggestions)
            } else {
                mergeSuggestionResults(primary, extraSuggestions, activeSettings.maxSuggestions, localeSnapshot)
            }
            val deadline = SystemClock.uptimeMillis() + epochCoordinator.computeDeadlineMs
            val dictionaries = listOf(localeSnapshot to primaryRepository) + extraRepositories
            val german = dictionaries.firstOrNull { (locale, repo) -> locale.language == "de" && repo.isReady }
            val analyzeCompounds = activeSettings.compoundSuggestionsEnabled && wordSnapshot.length >= 7 && german != null
            // A missed deadline must not trigger the same compound search again on the input thread.
            val withheld = if (analyzeCompounds) {
                WordAnalysisResult(wordSnapshot, WordVerdict.AMBIGUOUS, autoReplaceBlocked = true)
            } else null
            val deadlineResult = AtomicReference(merged to withheld)
            val fallback = Runnable {
                val (slots, veto) = deadlineResult.get()
                publishWord(slots, veto)
            }
            cursorHandler.postAtTime(fallback, deadline)
            val neural = activeSettings.neuralLmRerankEnabled && contextLmReranker.isReady
            val languages = if (neural) {
                correctionLocales(wordSnapshot, boundedContextSnapshot, dictionaries, merged)
            } else listOf(localeSnapshot)
            var compoundAnalysis: WordAnalysisResult? = null
            // The previous word selects the model, not the dictionary that can
            // complete the current word after a language switch.
            val unknown = wordSnapshot.length >= 3 && dictionaries.none { (_, repo) ->
                repo.isReady && repo.getExactWordFrequency(wordSnapshot, personalizedSnapshot) > 0
            }
            val local = if (analyzeCompounds && unknown) {
                val others = dictionaries.filter { it.first != german.first && it.second.isReady }
                val displayOnly = german.first != localeSnapshot || languages.first() != german.first
                val refined = kotlinx.coroutines.withTimeoutOrNull(epochCoordinator.computeDeadlineMs) {
                    fun eligible(
                        candidates: List<WordCorrectionCandidate>,
                        completionWord: String?
                    ): List<SuggestionResult> {
                        val completion = completionWord?.let {
                            SuggestionResult(it, 0, 0.0, SuggestionSource.MAIN)
                        }
                        val repairs = candidates
                            .filter { !displayOnly || it.segments.size > 1 }
                            .filter { it.confidence >= ConsumerDecisionThresholds.DEFAULT.suggestMinConfidence }
                            .map { cand ->
                                SuggestionResult(
                                    candidate = cand.word,
                                    distance = cand.distance,
                                    score = cand.score,
                                    source = SuggestionSource.MAIN,
                                    kind = SuggestionKind.CURRENT_WORD
                                )
                            }
                        return if (completion == null) repairs else listOf(completion) + repairs
                    }

                    fun combine(eligibleCompound: List<SuggestionResult>): List<SuggestionResult> {
                        return if (eligibleCompound.isEmpty()) {
                            merged
                        } else {
                            // Explicit dedup union without mixing incompatible raw score scales:
                            // if legacy fastpath has no exact/distance-1 hit, prioritize compound repair in Slot 0.
                            val combined = LinkedHashMap<String, SuggestionResult>()
                            val compoundFirst = merged.none { it.distance <= 1 }
                            val ordered = if (compoundFirst) eligibleCompound + merged else merged + eligibleCompound
                            for (item in ordered) {
                                val key = item.candidate.lowercase(localeSnapshot)
                                if (!combined.containsKey(key)) {
                                    combined[key] = item
                                    if (combined.size >= activeSettings.maxSuggestions) break
                                }
                            }
                            combined.values.toList()
                        }
                    }

                    priorityArbiter.runImeInteractive {
                        val analysis = wordAnalyzer.analyzeWordWithSnapshots(
                            word = wordSnapshot,
                            session = AnalysisSessionContext(
                                sessionId = sessionIdSnapshot,
                                locale = german.first,
                                extraLocales = others.map { it.first },
                                allowNeuralRerank = neural && !displayOnly,
                                precedingText = boundedContextSnapshot,
                                priority = AnalysisPriority.IME_INTERACTIVE,
                                usePersonalization = personalizedSnapshot,
                                keyboardLayout = layoutSnapshot,
                                includeCompoundCompletion = merged.none { it.distance == 0 },
                                onLocalCandidates = { candidates, completion ->
                                    val slots = combine(eligible(candidates, completion))
                                    // Keep ordinary whole-word corrections available when a lower
                                    // ranked compound happened to be present in the same list.
                                    val first = candidates.firstOrNull()
                                    val veto = if (completion != null || first?.autoReplaceBlocked == true ||
                                        (first != null && first.segments.size > 1)
                                    ) withheld else null
                                    if (SystemClock.uptimeMillis() <= deadline) deadlineResult.set(slots to veto)
                                }
                            ),
                            primaryRepository = german.second,
                            extraRepositories = others.map { it.second },
                            maxCandidates = activeSettings.maxSuggestions
                        )
                        val eligibleCompound = eligible(analysis.candidates, analysis.compoundCompletion)
                        // A secondary dictionary may veto a replacement, never authorize one.
                        compoundAnalysis = when {
                            !displayOnly -> analysis
                            eligibleCompound.isNotEmpty() || analysis.verdict == WordVerdict.VALID_COMPOUND ||
                                analysis.autoReplaceBlocked -> analysis.copy(autoReplaceBlocked = true)
                            else -> null
                        }
                        combine(eligibleCompound)
                    }
                }
                // The scheduled fallback owns publication if analysis timed out.
                refined ?: return@launch
            } else {
                merged
            }
            val next = if (neural && unknown && compoundAnalysis == null) {
                val session = AnalysisSessionContext(
                    sessionIdSnapshot, languages.first(), languages.drop(1), boundedContextSnapshot,
                    usePersonalization = personalizedSnapshot, keyboardLayout = layoutSnapshot
                )
                rerankDisplayCorrections(wordSnapshot, local, session, deadline)
            } else {
                local
            }

            coroutineContext.ensureActive()
            cursorHandler.post {
                cursorHandler.removeCallbacks(fallback)
                if (SystemClock.uptimeMillis() > deadline) fallback.run()
                else publishWord(next, compoundAnalysis)
            }
        }
        val jobToCancel = synchronized(publishLock) {
            if (generation == suggestionGeneration.get()) {
                suggestionJob.getAndSet(launchedJob)
            } else {
                launchedJob
            }
        }
        jobToCancel?.cancel()
    }

    private fun correctionLocales(
        word: String,
        context: String,
        dictionaries: List<Pair<Locale, DictionaryRepository>>,
        suggestions: List<SuggestionResult>
    ): List<Locale> {
        val active = predictionLocales(context, dictionaries)
        val elision = AutoReplaceController.splitApostropheWord(word)
        val french = dictionaries.firstOrNull { it.first.language == "fr" }
        if (elision != null && french != null) {
            val root = WordNormalization.normalizeForDictionary(elision.root, french.first)
            if (french.second.bestEntryForNormalized(root, false) != null) {
                return listOf(french.first) + active.filterNot { it == french.first }
            }
        }

        // A unique dictionary match identifies the language even at the start of a sentence.
        val language = dictionaries.singleOrNull { (_, repo) ->
            suggestions.any { it.distance > 0 && repo.getExactWordFrequency(it.candidate, false) > 0 }
        }?.first ?: return active
        return listOf(language) + active.filterNot { it == language }
    }

    /** Reorder existing strip entries only. Never feed their LM confidence into automatic replacement. */
    private fun rerankDisplayCorrections(
        word: String,
        suggestions: List<SuggestionResult>,
        session: AnalysisSessionContext,
        deadline: Long
    ): List<SuggestionResult> {
        val corrections = suggestions.filter { it.distance > 0 && it.source == SuggestionSource.MAIN }
        if (corrections.size < 2) return suggestions
        val candidates = corrections.map {
            WordCorrectionCandidate(it.candidate, it.distance, it.score, 0.0, CandidateOrigin.FULL_SYMSPELL,
                keyboardPlausible = false, autoReplaceBlocked = true)
        }
        val remaining = deadline - SystemClock.uptimeMillis()
        if (remaining <= 2L) return suggestions
        val ranked = try {
            priorityArbiter.runImeInteractive {
                contextLmReranker.rerankCandidates(session, word, candidates, remaining)
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            return suggestions
        }
        val original = corrections.associateBy { it.candidate }
        if (ranked.size != corrections.size || ranked.map { it.word }.toSet() != original.keys) return suggestions
        val order = ranked.iterator()
        return suggestions.map { if (it in corrections) original.getValue(order.next().word) else it }
    }

    private fun addWordCandidateFor(
        word: String?,
        repository: DictionaryRepository = dictionaryRepository,
        settings: SuggestionSettings = settingsProvider()
    ): String? {
        if (!settings.showAddWordButton) return null
        val candidate = word?.trim() ?: return null
        if (candidate.isEmpty() || candidate.length > 48 || candidate.none { it.isLetterOrDigit() }) return null
        if (!repository.isReady) return null
        return if (repository.isKnownWord(candidate)) null else candidate
    }
    var suggestionsListener: ((List<SuggestionResult>) -> Unit)? = onSuggestionsUpdated

    /**
     * Something was typed that the word tracker follows by the cursor: a letter on a key with a
     * long-press layer, which with the default long press is nearly every letter. What a
     * replacement's undo keeps follows it here: typing accepts the last replacement, and a letter
     * lets a word whose replacement was undone be replaced again.
     */
    fun onTypingContinued(text: CharSequence) {
        if (!isEnabled()) return
        autoReplaceController.clearLastReplacement()
        if (text.any { it.isLetterOrDigit() }) {
            autoReplaceController.clearRejectedWords()
        }
    }

    fun onCharacterCommitted(text: CharSequence, inputConnection: InputConnection?) {
        if (selectionPreview != null) resetSuggestions()
        if (!isEnabled()) return
        if (debugLogging) {
            val caller = Throwable().stackTrace.getOrNull(1)?.let { "${it.className}#${it.methodName}:${it.lineNumber}" }
            Log.d("PlektraIME", "SuggestionController.onCharacterCommitted('$text') caller=$caller")
        }
        ensureDictionaryLoaded()

        // Clear last replacement if user types new characters
        autoReplaceController.clearLastReplacement()
        
        if (text.any { Punctuation.normalizeApostrophe(it).isLetterOrDigit() }) {
            confirmPendingUnknownWord(inputConnection)
            pendingAddUserWord = null
            neutralSentenceStart = false
        }
        
        tracker.onCharacterCommitted(text)
    }

    fun refreshFromInputConnection(inputConnection: InputConnection?) {
        if (selectionPreview != null) resetSuggestions()
        if (!isEnabled()) return
        reviewPendingUnknownWordOnDelete(inputConnection)
        tracker.onBackspace()
    }

    private fun hasCollapsedCursor(editor: InputConnection): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val window = editor.getSurroundingText(0, 0, 0)
            if (window != null) {
                if (window.selectionStart != window.selectionEnd) return false
                if (window.offset >= 0) return window.selectionStart in 0..window.text.length
            }
        }
        val snapshot = editor.getExtractedText(ExtractedTextRequest().apply {
            hintMaxChars = 1
            hintMaxLines = 1
        }, 0) ?: return false
        return snapshot.selectionStart >= 0 && snapshot.selectionStart == snapshot.selectionEnd &&
            snapshot.selectionStart <= (snapshot.text?.length ?: return false)
    }

    internal fun readBoundaryPrefix(inputConnection: InputConnection?): String? = try {
        inputConnection?.getTextBeforeCursor(CURSOR_WORD_CONTEXT_CHARS, 0)?.toString()
    } catch (_: Exception) {
        null
    }

    fun onBoundaryKey(
        keyCode: Int,
        event: KeyEvent?,
        inputConnection: InputConnection?,
        boundaryCharOverride: Char? = null,
        beforeCursor: String? = null
    ): AutoReplaceController.ReplaceResult {
        if (debugLogging) {
            Log.d(
                "PlektraIME",
                "SuggestionController.onBoundaryKey keyCode=$keyCode char=${event?.unicodeChar}"
            )
        }
        val boundaryChar = boundaryCharOverride ?: boundaryCharFor(keyCode, event)
        if (inputConnection != null && boundaryChar != null &&
            (boundaryChar in Punctuation.BOUNDARY || (selectionPreview != null && boundaryChar.isWhitespace())) &&
            !hasCollapsedCursor(inputConnection)
        ) {
            // A selection edit does not complete the preceding word. If the editor
            // cannot report the range, leave the same single insertion to the editor.
            val commaSpace = boundaryChar == Punctuation.COMMA_SPACE_PUNCTUATION && settingsProvider().commaSpace
            val output = if (commaSpace) ", " else boundaryChar.toString()
            inputConnection.finishComposingText()
            val accepted = inputConnection.commitText(output, 1)
            if (accepted) {
                if (commaSpace) AutoSpaceTracker.markAutoSpace() else AutoSpaceTracker.clear()
            } else {
                DeferredPunctuationSpaceTracker.restoreAfterRejection()
            }
            unknownWordLearner.discard()
            autoReplaceController.clearPendingEdits()
            resetSuggestions()
            return AutoReplaceController.ReplaceResult(replaced = false, committed = accepted)
        }
        ensureDictionaryLoaded()

        // Exact text replacements do not depend on dictionary suggestions. In particular,
        // onCharacterCommitted intentionally does not track characters while experimental
        // suggestions are disabled, so the editor is the source of truth at a boundary.
        // Keep this synchronous and independent of repository readiness: waiting for an
        // asynchronous dictionary load would lose the boundary that triggered the replacement.
        // No edit occurs between word detection, learning and the replacement decision.
        // Share one immutable prefix, retaining the smaller reads for editors that reject it.
        val before = beforeCursor ?: readBoundaryPrefix(inputConnection)
        val word = before?.let { wordAtCursor(it, "", 0) }
        if (!word.isNullOrBlank()) {
            tracker.setWord(word, notify = false)
            Log.d("PlektraIME", "SYNC: Synced tracker to actual word='$word' before boundary")
        }

        // A word completed here may follow a held unknown word. With fast hardware typing no
        // cursor update got through the debounce in between, so decide the held word first.
        confirmPendingUnknownWord(inputConnection, before)

        val wordBeforeBoundary = tracker.currentWord.takeIf { it.isNotBlank() }
        val edit = autoReplaceController.handleBoundary(
            keyCode,
            event,
            tracker,
            inputConnection,
            boundaryCharOverride = boundaryChar,
            beforeCursor = before
        )
        // A mapped punctuation key has no native fallback. Keep the mark if the editor
        // lacks composing ranges, but never retry a commit the editor actually declined.
        val result = if (edit.replacementUnavailable && inputConnection != null &&
            boundaryChar != null && boundaryChar in Punctuation.BOUNDARY &&
            wordBeforeBoundary != null && inputConnection.getSelectedText(0).isNullOrEmpty() &&
            inputConnection.getTextBeforeCursor(wordBeforeBoundary.length, 0)?.toString() == wordBeforeBoundary
        ) {
            AutoReplaceController.ReplaceResult(false, inputConnection.commitText(boundaryChar.toString(), 1))
        } else edit
        // A refused edit leaves the word at the cursor. Do not teach it as a completed word.
        if (!result.committed) {
            DeferredPunctuationSpaceTracker.restoreAfterRejection()
            return result
        }
        val completedWord = result.replacement ?: wordBeforeBoundary
        if (result.replaced) {
            pendingAddUserWord = addWordCandidateFor(result.replacement)
            NotificationHelper.triggerHapticFeedback(appContext)
            // The replacement is a known word and the typed original is gone: nothing to count.
            unknownWordLearner.discard()
        } else {
            pendingAddUserWord = null
            if (wordBeforeBoundary != null) holdUnknownWordCandidate(wordBeforeBoundary, inputConnection)
        }
        handleCompletedWordBoundary(completedWord, boundaryChar, inputConnection)
        return result
    }

    /**
     * Reads the word at cursor immediately without debounce.
     * Use this when entering a text field to show suggestions right away.
     * If the dictionary is still loading, reads the latest context once it is ready.
     */
    fun readInitialContext(inputConnection: InputConnection?) {
        if (!isEnabled()) return
        if (inputConnection == null) return
        if (!dictionaryRepository.isReady) {
            pendingInitialContextConnection = inputConnection
            schedulePrimaryDictionaryLoad(refreshAfterLoad = true)
            return
        }
        pendingInitialContextConnection = null
        pendingPrimaryRefreshAfterLoad = false
        publishInitialContext(inputConnection)
    }

    /**
     * Updates word tracking and immediately triggers next-word predictions after a suggestion
     * is accepted from the bar or via trackpad gesture.
     */
    fun onSuggestionCommitted(
        inputConnection: InputConnection?,
        committedSuggestion: String? = null
    ) {
        if (selectionPreview != null) resetSuggestions()
        if (!isEnabled()) return
        autoReplaceController.clearPendingEdits()
        cursorRunnable?.let { cursorHandler.removeCallbacks(it) }
        cursorRunnable = null
        cancelPendingWordSuggestions()
        tracker.reset()
        pendingAddUserWord = null

        if (inputConnection == null) {
            previousCompletedWord = null
            publishEmptySuggestions()
            return
        }
        if (!dictionaryRepository.isReady) {
            pendingInitialContextConnection = inputConnection
            ensureDictionaryLoaded(refreshAfterLoad = true)
            return
        }

        val cursor = readCursorWord(inputConnection)
        val activeWord = cursor?.word
        if (!activeWord.isNullOrBlank()) {
            tracker.setWord(activeWord)
            return
        }

        val before = cursor?.before?.takeLast(SENTENCE_CONTEXT_CHARS)
            ?: runCatching { inputConnection.getTextBeforeCursor(SENTENCE_CONTEXT_CHARS, 0)?.toString() }
                .getOrNull().orEmpty()
        val trailingBoundary = before.lastOrNull()
        val committedWord = committedSuggestion
            ?.trim()
            ?.split(Regex("\\s+"))
            ?.lastOrNull()
            ?.takeIf { it.any { ch -> ch.isLetterOrDigit() } }
            ?: before.trimEnd().takeLastWhile { isWordCharacter(it) }.takeIf { it.any { ch -> ch.isLetterOrDigit() } }

        val boundaryChar = if (trailingBoundary != null && isSoftPredictionBoundary(trailingBoundary)) {
            trailingBoundary
        } else {
            ' '
        }
        handleCompletedWordBoundary(committedWord, boundaryChar, inputConnection)
    }

    private fun publishInitialContext(inputConnection: InputConnection): Boolean {
        val cursor = readCursorWord(inputConnection)
        val word = cursor?.word
        if (!word.isNullOrBlank()) {
            tracker.setWord(word)
        } else if (previousCompletedWord == null) {
            publishSentenceStartPredictionsOrStarter(inputConnection, cursor?.before)
        } else {
            return false
        }
        return true
    }

    fun onSelectionChanged(
        inputConnection: InputConnection?, start: Int, end: Int, previousRightEdge: Int = -1
    ) {
        // Selecting the current word and collapsing back to the same caret is not a
        // sentence boundary. A move elsewhere cannot inherit the old word pair.
        val sameEdge = previousRightEdge >= 0 && maxOf(start, end) == previousRightEdge
        if (start == end) {
            if (selectionPreview != null) resetSuggestions(keepSentence = sameEdge)
            return
        }
        unknownWordLearner.discard()
        autoReplaceController.clearLastReplacement()
        resetSuggestions(keepSentence = sameEdge)
        if (inputConnection == null || !isEnabled() || !isStorageAvailable() ||
            !settingsProvider().suggestionsEnabled) return
        selectionPreview = ""
        if (minOf(start, end) < 0) return
        val length = maxOf(start, end) - minOf(start, end)
        if (length !in 1..48) return
        val editor = editorSessionGenerationProvider()
        cursorRunnable = Runnable {
            cursorRunnable = null
            if (editor != editorSessionGenerationProvider() || !isEnabled() ||
                !isStorageAvailable() || !settingsProvider().suggestionsEnabled) return@Runnable
            val word = readCursorWord(inputConnection, selectionLength = length)?.word ?: return@Runnable
            if (word.length > 48) return@Runnable
            selectionPreview = word
            if (dictionaryRepository.isReady) updateSuggestionsForWord(word)
            else schedulePrimaryDictionaryLoad(refreshAfterLoad = true)
        }
        cursorHandler.postDelayed(cursorRunnable!!, cursorDebounceMs)
    }

    fun onCursorMoved(inputConnection: InputConnection?) {
        if (!isEnabled()) return
        ensureDictionaryLoaded()
        cursorRunnable?.let { cursorHandler.removeCallbacks(it) }
        if (inputConnection == null) {
            pendingInitialContextConnection = null
            tracker.reset()
            previousCompletedWord = null
            sentenceStartPending = true
            neutralSentenceStart = false
            publishEmptySuggestions()
            return
        }
        val editor = editorSessionGenerationProvider()
        cursorRunnable = Runnable {
            if (!isEnabled() || editor != editorSessionGenerationProvider()) return@Runnable
            if (!dictionaryRepository.isReady) {
                tracker.reset()
                previousCompletedWord = null
                pendingInitialContextConnection = inputConnection
                ensureDictionaryLoaded(refreshAfterLoad = true)
                publishEmptySuggestions()
                return@Runnable
            }
            val cursor = readCursorWord(inputConnection)
            val word = cursor?.word
            if (!word.isNullOrBlank()) {
                // Hardware keys commit letters without onCharacterCommitted; the cursor update
                // is where their next word shows up.
                confirmPendingUnknownWord(inputConnection, cursor.before)
                tracker.setWord(word)
            } else {
                tracker.reset()
                val previous = previousCompletedWord
                val lastChar = if (cursor?.before != null) cursor.before.lastOrNull() else lastCharBeforeCursor(inputConnection)
                if (previous != null && isSoftPredictionBoundary(lastChar)) {
                    publishNextWordPredictions(previous)
                } else {
                    previousCompletedWord = null
                    sentenceStartPending = true
                    publishSentenceStartPredictionsOrStarter(inputConnection, cursor?.before)
                }
            }
        }
        cursorHandler.postDelayed(cursorRunnable!!, cursorDebounceMs)
    }

    fun onContextReset() {
        resetSuggestions(newSentence = true)
    }

    private fun resetSuggestions(keepSentence: Boolean = false, newSentence: Boolean = false) {
        selectionPreview = null
        dismissedNextWords = emptySet()
        pendingPrimaryRefreshAfterLoad = false
        pendingExtraRefreshAfterLoad = false
        cursorRunnable?.let { cursorHandler.removeCallbacks(it) }
        cursorRunnable = null
        pendingInitialContextConnection = null
        cancelPendingWordSuggestions()
        tracker.onContextChanged()
        pendingAddUserWord = null
        if (!keepSentence) {
            previousCompletedWord = null
            sentenceStartPending = newSentence
            neutralSentenceStart = false
        }
        publishEmptySuggestions()
    }

    fun onNavModeToggle() {
        if (!isEnabled()) return
        cancelPendingWordSuggestions()
        tracker.onContextChanged()
        previousCompletedWord = null
        sentenceStartPending = true
        neutralSentenceStart = false
    }

    fun addUserWord(word: String, autoLearned: Boolean = false) {
        if (!isEnabled()) return
        dictionaryRepositoryCache.values
            .ifEmpty { listOf(dictionaryRepository) }
            .forEach { repository -> repository.addUserEntryQuick(word, autoLearned) }
    }

    fun removeUserWord(word: String) {
        if (!isEnabled()) return
        dictionaryRepositoryCache.values
            .ifEmpty { listOf(dictionaryRepository) }
            .forEach { repository -> repository.removeUserEntry(word) }
        refreshUserDictionary()
    }

    fun markUsed(word: String) {
        if (!isEnabled() || !settingsProvider().personalizationEnabled) return
        dictionaryRepositoryCache.values
            .ifEmpty { listOf(dictionaryRepository) }
            .forEach { repository -> repository.markUsed(word) }
    }

    fun isKnownWordInActiveDictionaries(word: String): Boolean {
        val suggestionsActive = isEnabled()
        if (!suggestionsActive) return false
        return isKnownWordInActiveDictionaries(
            word = word,
            suggestionsActive = true,
            extraEngines = activeExtraSuggestionEngines()
        )
    }

    private fun isKnownWordInActiveDictionaries(
        word: String,
        suggestionsActive: Boolean,
        extraEngines: List<SuggestionLanguageEngine>
    ): Boolean {
        if (!suggestionsActive) return false
        val candidate = word.trim()
        if (candidate.isEmpty()) return false

        ensureDictionaryLoaded()
        if (dictionaryRepository.isReady && dictionaryRepository.isKnownWord(candidate)) {
            return true
        }

        return extraEngines.any { extra ->
            if (!extra.repository.isReady) {
                scheduleRepositoryLoad(extra.repository, refreshAfterLoad = false)
                // Defer legacy auto-substitution while an explicitly active
                // extra dictionary is still loading; wrong replacements are
                // worse than skipping one boundary.
                true
            } else {
                extra.repository.isKnownWord(candidate)
            }
        }
    }

    private fun activeLanguageCodesForReplacements(
        extraEngines: List<SuggestionLanguageEngine>
    ): Set<String> {
        val primary = currentLocale.language.lowercase(Locale.ROOT).takeIf { it.isNotBlank() }
        return buildSet {
            if (primary != null) add(primary)
            extraEngines.forEach { extra ->
                val lang = extra.locale.language.lowercase(Locale.ROOT)
                if (lang.isNotBlank()) add(lang)
            }
        }
    }

    private fun isExactWordInOtherActiveDictionary(
        word: String,
        excludedLanguage: String,
        suggestionsActive: Boolean,
        extraEngines: List<SuggestionLanguageEngine>
    ): Boolean {
        val candidate = word.trim()
        if (candidate.isEmpty()) return false
        val excluded = excludedLanguage.lowercase(Locale.ROOT)
        val primaryLang = currentLocale.language.lowercase(Locale.ROOT)
        val personalized = settingsProvider().personalizationEnabled

        if (primaryLang.isNotBlank() && primaryLang != excluded) {
            ensureDictionaryLoaded()
            if (!dictionaryRepository.isReady ||
                dictionaryRepository.getExactWordFrequency(candidate, personalized) > 0
            ) {
                return true
            }
        }

        if (!suggestionsActive) return false

        return extraEngines.any { extra ->
            val extraLang = extra.locale.language.lowercase(Locale.ROOT)
            if (extraLang.isBlank() || extraLang == excluded) {
                false
            } else if (!extra.repository.isReady) {
                scheduleRepositoryLoad(extra.repository, refreshAfterLoad = false)
                true
            } else {
                extra.repository.getExactWordFrequency(candidate, personalized) > 0
            }
        }
    }

    fun currentSuggestions(): List<SuggestionResult> = latestSuggestions.get()

    fun userDictionarySnapshot(): List<UserDictionaryStore.UserEntry> = userDictionaryStore.getSnapshot()

    fun dismissSuggestion(candidate: String, hardDeleteUserWord: Boolean = false) {
        if (!isEnabled()) return
        val trimmed = candidate.trim()
        if (trimmed.isEmpty()) return

        // Capture published list, provenance, and generation atomically before leaving publishLock.
        val snapshot = synchronized(publishLock) {
            val visible = latestSuggestions.get()
            if (prefixGeneration != suggestionGeneration.get() &&
                visible.any { it.kind == SuggestionKind.NEXT_WORD && it.candidate.equals(trimmed, true) }
            ) {
                // Invalidate a refresh that may already have read the dismissed row.
                cancelPendingWordSuggestions()
                dismissedNextWords = dismissedNextWords + trimmed
            }
            PublishedSuggestionsSnapshot(
                suggestions = visible,
                personalized = latestSuggestionsPersonalized,
                generation = suggestionGeneration.get()
            )
        }
        val suggestion = snapshot.suggestions.firstOrNull { it.candidate.equals(trimmed, ignoreCase = true) }
        if (suggestion?.kind == SuggestionKind.NEXT_WORD) {
            forgetNextWordSuggestion(trimmed, hardDeleteEverywhere = hardDeleteUserWord)
        }
        if (hardDeleteUserWord) {
            removeUserWord(trimmed)
            activeExtraSuggestionEngines().forEach { extra ->
                if (extra.repository.isReady) {
                    extra.repository.removeUserEntry(trimmed)
                }
            }
        }

        val remaining = snapshot.suggestions.filterNot { it.candidate.equals(trimmed, ignoreCase = true) }
        val editor = editorSessionGenerationProvider()
        val settings = synchronized(publishLock) {
            val currentSettings = settingsProvider()
            if (!isEnabled() || !currentSettings.suggestionsEnabled) {
                latestSuggestionsPersonalized = false
                latestSuggestions.set(emptyList())
                suggestionsListener?.invoke(emptyList())
                return
            }
            if (snapshot.generation != suggestionGeneration.get() || latestSuggestions.get() !== snapshot.suggestions) {
                // Superseded by concurrent OFF invalidation, settings change, context reset,
                // or newer word update; do not resurrect the pre-barrier snapshot.
                return
            }
            if (!currentSettings.personalizationEnabled) {
                if (snapshot.personalized) {
                    // Snapshot originated from a personalized computation; clear rather than
                    // republishing ON-ranked CURRENT_WORD items under OFF.
                    latestSuggestionsPersonalized = false
                    latestSuggestions.set(emptyList())
                    suggestionsListener?.invoke(emptyList())
                    return
                }
                val neutralRemaining = remaining.filter(SuggestionResult::isNeutral)
                latestSuggestionsPersonalized = false
                latestSuggestions.set(neutralRemaining)
                suggestionsListener?.invoke(neutralRemaining)
                return
            }
            latestSuggestionsPersonalized = snapshot.personalized && remaining.isNotEmpty()
            latestSuggestions.set(remaining)
            suggestionsListener?.invoke(remaining)
            if (snapshot.generation == prefixGeneration && suggestion?.kind == SuggestionKind.NEXT_WORD) return
            currentSettings
        }
        if (!settings.starterWordsEnabled || remaining.size >= settings.maxSuggestions || !isStorageAvailable()) return
        refillAfterDismissal(remaining, dismissedNextWords + trimmed, settings.maxSuggestions, snapshot.generation, editor)
    }

    private fun forgetNextWordSuggestion(candidate: String, hardDeleteEverywhere: Boolean) {
        val locales = listOf(currentLocale) + activeExtraLocales()
        locales.forEach { locale ->
            if (hardDeleteEverywhere) {
                nextWordPredictor.forgetNextWordEverywhere(locale, candidate)
            } else {
                val previous = previousCompletedWord
                if (previous != null) {
                    nextWordPredictor.forget(locale, previous, candidate)
                } else {
                    nextWordPredictor.forgetSentenceStart(locale, candidate)
                }
            }
        }
    }

    /**
     * Forces a refresh of user dictionary entries.
     * Should be called when words are added/removed from settings.
     */
    fun refreshUserDictionary() {
        if (!isEnabled()) return
        val repository = dictionaryRepository
        // Refreshing an unloaded repository would load it; a later load reads the user words anyway.
        if (!dictionariesWanted && !repository.isReady && !repository.isLoadStarted) return
        loadScope.launch(dictionaryLoads) {
            try {
                repository.refreshUserEntries()
            } catch (_: CancellationException) {
                // Cancelled due to rapid switches; safe to ignore.
            } catch (e: Exception) {
                Log.e("PlektraIME", "Failed to refresh user dictionary", e)
            }
        }
    }

    fun handleBackspaceUndo(keyCode: Int, inputConnection: InputConnection?): Boolean {
        if (!isEnabled()) return false
        val undone = autoReplaceController.handleBackspaceUndo(keyCode, inputConnection)
        if (undone) {
            // The restored original counts once its next boundary completes it again.
            unknownWordLearner.discard()
            val original = autoReplaceController.consumeLastUndoOriginalWord()
            pendingAddUserWord = if (settingsProvider().showAddWordButton) original else null
        }
        return undone
    }

    fun pendingAddWord(): String? = if (settingsProvider().showAddWordButton) pendingAddUserWord else null
    fun clearPendingAddWord() {
        pendingAddUserWord = null
    }

    /**
     * Re-evaluates active suggestions and pending add-word state after suggestion settings change
     * (e.g., toggling personalization or the add-word button, or restoring a backup).
     * Stored dictionary and n-gram data are preserved untouched.
     */
    fun onSettingsChanged(inputConnection: InputConnection? = null) {
        updateDictionaryDemand()
        cancelPendingWordSuggestions()
        val settings = settingsProvider()
        if (!isEnabled() || !settings.suggestionsEnabled) {
            pendingAddUserWord = null
            previousCompletedWord = null
            publishEmptySuggestions()
            return
        }
        if (!settings.personalizationEnabled) {
            previousCompletedWord = null
            synchronized(publishLock) {
                latestSuggestionsPersonalized = false
                latestSuggestions.set(emptyList())
            }
        }
        ensureDictionaryLoaded(refreshAfterLoad = true)
        selectionPreview?.let {
            if (it.isNotEmpty()) updateSuggestionsForWord(it)
            return
        }
        val activeWord = tracker.currentWord.takeIf { it.isNotBlank() }
            ?: readCursorWord(inputConnection)?.word?.takeIf { it.isNotBlank() }
        if (activeWord != null) {
            if (tracker.currentWord != activeWord) {
                tracker.setWord(activeWord, notify = false)
            }
            updateSuggestionsForWord(
                activeWord,
                clearPublishedSuggestions = !settings.personalizationEnabled
            )
        } else {
            pendingAddUserWord = null
            if (!settings.personalizationEnabled) {
                publishSentenceStartPredictionsOrStarter(inputConnection)
            } else if (previousCompletedWord != null) {
                publishNextWordPredictions(previousCompletedWord!!)
            } else if (dictionaryRepository.isReady) {
                publishSentenceStartPredictionsOrStarter()
            } else {
                publishEmptySuggestions()
            }
        }
    }

    internal fun clearLearnedNextWordsForTests() {
        nextWordPredictor.clearAll()
        unknownWordLearner.clearCounts()
        previousCompletedWord = null
    }

    /** Leaving or switching the field ends a use that has not been confirmed yet. */
    fun onInputFinished(endSession: Boolean = true) {
        unknownWordLearner.discard()
        autoReplaceController.clearPendingEdits()
        if (endSession) correctionExceptions.finishSession()
        onContextReset()
    }

    internal val pendingUnknownWordForTests: String? get() = unknownWordLearner.pendingWord

    /**
     * Remembers [word], just completed by a boundary and left as typed, as a possible use of an
     * unknown word. It is counted only when the next word starts, see [UnknownWordLearner].
     * Nothing is held where learning is off: suggestions off for the field (password fields
     * included), personalization off or disallowed by the editor, auto-learning off, or the
     * dictionary not ready to tell known words apart.
     */
    private fun holdUnknownWordCandidate(word: String, inputConnection: InputConnection?) {
        unknownWordLearner.discard()
        if (inputConnection == null || !unknownWordLearningAllowed()) return
        val candidate = word.trim()
        if (!UnknownWordPolicy.isCountable(candidate)) return
        if (!dictionaryRepository.isReady || isKnownWordInActiveDictionaries(candidate)) return
        unknownWordLearner.hold(currentLocale.toLanguageTag(), candidate, sentenceStart = sentenceStartPending)
    }

    /**
     * Decides a held use once a word has begun before the cursor, whether a typed character
     * or a cursor update reports it. Without a word in front of the cursor nothing is decided.
     */
    private fun confirmPendingUnknownWord(inputConnection: InputConnection?, prefix: String? = null) {
        val before = textBeforePendingUnknownWordCheck(inputConnection, prefix) ?: return
        val nextWordStart = before.trimEnd(::isWordCharacter)
        if (nextWordStart.length == before.length) return
        unknownWordLearner.confirm(nextWordStart, settingsProvider().autoLearnThreshold)
    }

    /**
     * Backspace inside the next word still confirms the held one; backspace that reaches into
     * the held word drops it. Depending on the path the editor may not have deleted yet, so a
     * word that still stands stays held and the check at the next word decides.
     */
    private fun reviewPendingUnknownWordOnDelete(inputConnection: InputConnection?) {
        val pendingWord = unknownWordLearner.pendingWord ?: return
        val before = textBeforePendingUnknownWordCheck(inputConnection) ?: return
        if (before.lastOrNull()?.let(::isWordCharacter) == true) {
            confirmPendingUnknownWord(inputConnection, before)
        } else if (!UnknownWordPolicy.standsAsFinishedWord(before, pendingWord)) {
            unknownWordLearner.discard()
        }
    }

    /** Editor text for checking the held word; null, with the word dropped, where it cannot count. */
    private fun textBeforePendingUnknownWordCheck(inputConnection: InputConnection?, prefix: String? = null): String? {
        val pendingWord = unknownWordLearner.pendingWord ?: return null
        val before = if (inputConnection != null && unknownWordLearningAllowed()) {
            try {
                val size = pendingWord.length + UNKNOWN_WORD_CONTEXT_CHARS + UnknownWordPolicy.MAX_LENGTH
                if (prefix != null && size <= CURSOR_WORD_CONTEXT_CHARS) prefix.takeLast(size)
                else inputConnection.getTextBeforeCursor(size, 0)?.toString()
            } catch (_: Exception) {
                null
            }
        } else {
            null
        }
        if (before == null) unknownWordLearner.discard()
        return before
    }

    private fun isWordCharacter(char: Char): Boolean =
        char.isLetterOrDigit() || Punctuation.normalizeApostrophe(char) == '\''

    private fun unknownWordLearningAllowed(): Boolean {
        val settings = settingsProvider()
        return isEnabled() &&
            isStorageAvailable() &&
            settings.suggestionsEnabled &&
            settings.personalizationEnabled &&
            settings.autoLearnThreshold > 0
    }

    /** Adds a word that reached the threshold through the same path as "+". */
    private fun learnUnknownWord(spelling: String): Boolean {
        if (!unknownWordLearningAllowed()) return false
        // A dictionary still loading cannot tell yet whether the word is known.
        if (!dictionaryRepository.isReady || activeExtraSuggestionEngines().any { !it.repository.isReady }) {
            return false
        }
        // Known by now, e.g. added by hand: the counts are no longer needed.
        if (isKnownWordInActiveDictionaries(spelling)) return true
        addUserWord(spelling, autoLearned = true)
        if (pendingAddUserWord?.equals(spelling, ignoreCase = true) == true) pendingAddUserWord = null
        return true
    }

    internal fun flushNextWordLearningForTests() {
        nextWordPredictor.flushLearningForTests()
    }

    fun destroy() {
        if (!destroyed.compareAndSet(false, true)) return
        loadScope.cancel()
        cancelPendingWordSuggestions()
        suggestionScope.cancel()
        cursorHandler.removeCallbacksAndMessages(null)
        nextWordPredictor.destroy()
        // SQLite calls already running on worker threads can outlive cancellation.
        // Leave injected repositories open for their owner.
        ownedNGramStore?.let { store ->
            CoroutineScope(Dispatchers.IO).launch {
                nextWordPredictor.awaitLearningStopped()
                suggestionScope.coroutineContext.job.join()
                store.close()
            }
        }
        (contextLmReranker as? AutoCloseable)?.let { runCatching { it.close() } }
    }

    private fun handleCompletedWordBoundary(
        completedWord: String?,
        boundaryChar: Char?,
        inputConnection: InputConnection?
    ) {
        val settings = settingsProvider()
        if (!isEnabled() || !settings.suggestionsEnabled || !isStorageAvailable()) {
            previousCompletedWord = null
            publishEmptySuggestions()
            return
        }

        if (!settings.personalizationEnabled) {
            previousCompletedWord = null
            neutralSentenceStart = when {
                isSentenceEnd(boundaryChar) -> true
                isSentencePadding(boundaryChar) -> completedWord.isNullOrBlank() &&
                    (sentenceStartAt(inputConnection) ?: neutralSentenceStart)
                else -> false
            }
            sentenceStartPending = neutralSentenceStart
            if (neutralSentenceStart && settings.starterWordsEnabled) ensureDictionaryLoaded(refreshAfterLoad = true)
            publishSentenceStartPredictionsOrStarter()
            return
        }

        val cleanWord = completedWord?.trim()?.takeIf { it.any { ch -> ch.isLetterOrDigit() } }
        if (cleanWord != null || !isSoftPredictionBoundary(boundaryChar)) dismissedNextWords = emptySet()
        if (cleanWord != null) {
            if (sentenceStartPending) {
                nextWordPredictor.learnSentenceStart(currentLocale, cleanWord)
            }
            previousCompletedWord?.let { previous ->
                nextWordPredictor.learn(currentLocale, previous, cleanWord)
            }
        }

        when {
            cleanWord != null && isSoftPredictionBoundary(boundaryChar) -> {
                previousCompletedWord = cleanWord
                sentenceStartPending = false
                publishNextWordPredictions(cleanWord)
            }
            cleanWord == null && isSoftPredictionBoundary(boundaryChar) -> {
                val previous = previousCompletedWord
                if (previous != null) {
                    publishNextWordPredictions(previous)
                } else {
                    // Nothing to predict from, as at the start of a line: keep what the cursor
                    // shows there instead of collapsing the row.
                    publishSentenceStartPredictionsOrStarter(inputConnection)
                }
            }
            else -> {
                previousCompletedWord = null
                sentenceStartPending = true
                publishEmptySuggestions()
            }
        }
    }

    internal fun publishNextWordPredictions(previousWord: String) = requestPredictions(previousWord)

    private fun publishSentenceStartPredictionsOrStarter(
        inputConnection: InputConnection? = null,
        prefix: String? = null
    ) {
        if (!settingsProvider().personalizationEnabled && inputConnection != null) {
            neutralSentenceStart = sentenceStartAt(inputConnection, prefix) == true
            sentenceStartPending = neutralSentenceStart
        }
        requestPredictions(previousWord = null)
    }

    /** SQLite, dictionary ranking and neural prediction can each stall independently. */
    private fun requestPredictions(previousWord: String?) {
        val deadline = SystemClock.uptimeMillis() + epochCoordinator.computeDeadlineMs
        val editor = editorSessionGenerationProvider()
        val token = tracker.currentWord
        val (generation, epoch, previousJob) = synchronized(publishLock) {
            Triple(suggestionGeneration.incrementAndGet(), epochCoordinator.nextEpoch(), suggestionJob.getAndSet(null))
        }
        previousJob?.cancel()
        val settings = settingsProvider()
        val personalized = settings.personalizationEnabled
        if (!isEnabled() || !settings.suggestionsEnabled || !isStorageAvailable() ||
            (!personalized && (previousWord != null || !neutralSentenceStart || !settings.starterWordsEnabled))
        ) {
            publishEmptySuggestions()
            return
        }

        val locale = currentLocale
        val dictionaries = listOf(locale to dictionaryRepository) +
            activeExtraSuggestionEngines().map { it.locale to it.repository }
        for ((_, repo) in dictionaries.drop(1)) {
            if (!repo.isReady) scheduleRepositoryLoad(repo, refreshAfterLoad = true)
        }
        val limit = settings.maxSuggestions
        val excluded = dismissedNextWords
        fun isDismissed(result: SuggestionResult) = excluded.any { it.equals(result.candidate, ignoreCase = true) }
        fun List<SuggestionResult>.withoutDismissed() = if (excluded.isEmpty()) this else filterNot(::isDismissed)
        val learned = AtomicReference<List<SuggestionResult>>(emptyList())
        val starters = AtomicReference<List<SuggestionResult>>(emptyList())
        val neural = AtomicReference<List<SuggestionResult>>(emptyList())
        val phrase = AtomicReference<SuggestionResult?>(null)
        val policy = settings.multiWordSlotPolicy
        val useNeural = previousWord != null && settings.neuralLmRerankEnabled && contextLmReranker.isReady
        val (sessionId, context) = currentBoundedContextSnapshot(previousWord.orEmpty())
        val layout = keyboardLayoutProvider()

        fun current() = generation == suggestionGeneration.get() && epochCoordinator.isEpochCurrent(epoch)
        fun localSlots() = (learned.get() + starters.get()).distinctBy { it.candidate.lowercase(locale) }.take(limit)
        fun publish() {
            if (!current() || editor != editorSessionGenerationProvider() || token != tracker.currentWord) return
            val base = localSlots()
            val predictions = neural.get()
            val slots = when {
                predictions.isNotEmpty() -> (predictions + base).distinctBy { it.candidate.lowercase(locale) }.take(limit)
                phrase.get() != null -> MultiWordSlotComposer.composeNextWordSlots(base, phrase.get(), policy, limit, locale)
                else -> base
            }
            synchronized(publishLock) {
                val live = settingsProvider()
                if (!current() || !isEnabled() || !live.suggestionsEnabled || !isStorageAvailable() ||
                    live.personalizationEnabled != personalized ||
                    (predictions.isNotEmpty() && !live.neuralLmRerankEnabled) ||
                    (!live.starterWordsEnabled && slots.any { it.kind == SuggestionKind.STARTER_WORD })
                ) return
                epochCoordinator.commitOnce(SuggestionSnapshot(epoch, slots)) {
                    latestSuggestionsPersonalized = personalized && slots.isNotEmpty()
                    latestSuggestions.set(slots)
                    suggestionsListener?.invoke(slots)
                }
            }
        }

        // A timeout inside a blocking native or database call cannot wake the main thread.
        val fallback = Runnable {
            if (current()) {
                suggestionJob.get()?.cancel()
                publish()
            }
        }
        cursorHandler.postAtTime(fallback, deadline)
        val job = suggestionScope.launch {
            fun remaining() = deadline - SystemClock.uptimeMillis()
            fun runSource(block: () -> Unit) {
                if (!current() || remaining() <= 0) return
                try {
                    block()
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    // Another source can still supply the strip (e.g. when SQLite is unavailable).
                }
            }
            fun collectLocales(
                target: AtomicReference<List<SuggestionResult>>,
                lookup: (Locale, DictionaryRepository) -> List<SuggestionResult>
            ) {
                var primary = emptyList<SuggestionResult>()
                val extra = mutableListOf<SuggestionResult>()
                for ((language, repo) in dictionaries) {
                    coroutineContext.ensureActive()
                    if (remaining() <= 0) break
                    val results = lookup(language, repo).withoutDismissed()
                    if (remaining() <= 0 || !current()) break
                    if (language == locale) primary = results else extra.addAll(results)
                    target.set(mergeSuggestionResults(primary, extra, limit, locale))
                }
            }

            coroutineScope {
                if (personalized) launch(Dispatchers.IO) {
                    runSource {
                        collectLocales(learned) { language, _ ->
                            if (previousWord == null) nextWordPredictor.predictSentenceStart(language, limit)
                            else nextWordPredictor.predict(language, previousWord, limit)
                        }
                    }
                }
                if (settings.starterWordsEnabled) launch {
                    runSource {
                        collectLocales(starters) { language, repository ->
                            val boost = if (language == locale) PRIMARY_SUGGESTION_BOOST else 0.0
                            if (!repository.isReady) emptyList()
                            else starterSuggestionsFor(repository, boost, limit, personalized)
                        }
                    }
                }
                if (useNeural) launch {
                    runSource {
                        val languages = predictionLocales(context, dictionaries)
                        val session = AnalysisSessionContext(
                            sessionId, languages.first(), languages.drop(1), context, keyboardLayout = layout
                        )
                        val result = priorityArbiter.runImeInteractive {
                            val budget = remaining().coerceAtLeast(0)
                            try {
                                contextLmReranker.predictNextWords(session, limit, policy, budget)
                            } catch (_: OutOfMemoryError) {
                                // A loaded model can still fail to allocate inference buffers.
                                // Leave local sources running and retry only on the next request.
                                emptyList()
                            }
                        }
                        if (remaining() > 0) neural.set(result.withoutDismissed())
                    }
                }
            }
            if (policy.enabled && previousWord != null && neural.get().isEmpty()) {
                runSource {
                    val base = localSlots()
                    if (base.size >= 2) {
                        val candidate = MultiWordSlotComposer.buildLocalPhraseCandidate(
                            locale, base.first().candidate, nextWordPredictor, policy
                        )
                        if (remaining() > 0) phrase.set(candidate?.takeUnless(::isDismissed))
                    }
                }
            }
            cursorHandler.post {
                cursorHandler.removeCallbacks(fallback)
                publish()
            }
        }
        val cancel = synchronized(publishLock) {
            if (current()) suggestionJob.getAndSet(job) else job
        }
        cancel?.cancel()
    }

    private fun refillAfterDismissal(
        remaining: List<SuggestionResult>,
        excluded: Set<String>,
        limit: Int,
        generation: Int,
        editor: Long
    ) {
        // Capture IME-owned repositories on main. Even after a single deletion their
        // top-common cache can be cold and require a full dictionary sort.
        val locale = currentLocale
        val primary = dictionaryRepository
        val extras = activeExtraSuggestionEngines().map { it.repository }
        extras.filterNot { it.isReady }.forEach { scheduleRepositoryLoad(it, refreshAfterLoad = true) }
        val deadline = SystemClock.uptimeMillis() + epochCoordinator.computeDeadlineMs
        fun current() = generation == suggestionGeneration.get() && latestSuggestions.get() === remaining &&
            SystemClock.uptimeMillis() <= deadline
        suggestionScope.launch {
            if (!current()) return@launch
            val filled = try {
                val main = if (primary.isReady) starterSuggestionsFor(primary, PRIMARY_SUGGESTION_BOOST, limit, true)
                    else emptyList()
                val other = extras.flatMap { repo ->
                    if (!current()) return@launch
                    if (repo.isReady) starterSuggestionsFor(repo, 0.0, limit, true) else emptyList()
                }
                val seen = excluded.mapTo(HashSet()) { it.lowercase(locale) }
                remaining.mapTo(seen) { it.candidate.lowercase(locale) }
                val fillers = mergeSuggestionResults(main, other, limit, locale)
                    .filter { seen.add(it.candidate.lowercase(locale)) }
                (remaining + fillers).take(limit)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                return@launch // The remaining suggestions have already been published.
            }
            if (!current() || filled.size == remaining.size) return@launch
            cursorHandler.post {
                synchronized(publishLock) {
                    val live = settingsProvider()
                    if (!current() || editor != editorSessionGenerationProvider() || !isEnabled() ||
                        !isStorageAvailable() || !live.suggestionsEnabled || !live.personalizationEnabled ||
                        !live.starterWordsEnabled || live.maxSuggestions != limit
                    ) return@post
                    latestSuggestionsPersonalized = true
                    latestSuggestions.set(filled)
                    suggestionsListener?.invoke(filled)
                }
            }
        }
    }

    private fun starterSuggestionsFor(
        repository: DictionaryRepository,
        scoreBoost: Double,
        limit: Int,
        usePersonalization: Boolean
    ): List<SuggestionResult> {
        return repository.topCommonEntries(limit * 3, usePersonalization)
            .map { entry ->
                SuggestionResult(
                    candidate = entry.word,
                    distance = 0,
                    score = repository.effectiveFrequency(entry) / 1_600.0 + scoreBoost +
                        if (entry.source == SuggestionSource.USER) 5.0 else 0.0,
                    source = entry.source,
                    kind = SuggestionKind.STARTER_WORD
                )
            }
            .take(limit)
    }

    private fun mergeSuggestionResults(
        primary: List<SuggestionResult>,
        extras: List<SuggestionResult>,
        limit: Int,
        locale: Locale = currentLocale
    ): List<SuggestionResult> {
        val seen = HashSet<String>()
        return (primary.map { it to PRIMARY_SUGGESTION_BOOST } + extras.map { it to 0.0 })
            .sortedWith(
                compareBy<Pair<SuggestionResult, Double>> { (result, _) -> result.distance }
                    .thenByDescending { (result, boost) -> result.score + boost }
                    .thenBy { (result, _) -> result.candidate.length }
            )
            .map { it.first }
            .filter { result -> seen.add(result.candidate.lowercase(locale)) }
            .take(limit)
    }

    private fun activeExtraLocales(): List<Locale> {
        val primaryLanguage = currentLocale.language.lowercase(Locale.ROOT)
        return activeSuggestionLocalesProvider?.invoke().orEmpty()
            .filter { it.language.isNotBlank() }
            .filter { it.language.lowercase(Locale.ROOT) != primaryLanguage }
            .distinctBy { it.toLanguageTag().lowercase(Locale.ROOT) }
    }

    private fun activeExtraSuggestionEngines(): List<SuggestionLanguageEngine> {
        val activeLocales = activeExtraLocales()
        val activeTags = activeLocales.map { it.toLanguageTag() }.toSet()
        extraSuggestionEngines.keys
            .filterNot { it in activeTags }
            .forEach { extraSuggestionEngines.remove(it) }
        return activeLocales.map { locale ->
            val tag = locale.toLanguageTag()
            extraSuggestionEngines.getOrPut(tag) {
                val repository = createDictionaryRepository(locale)
                val engine = SuggestionEngine(repository, locale = locale, debugLogging = debugLogging).apply {
                    setKeyboardLayout(keyboardLayoutProvider())
                }
                SuggestionLanguageEngine(locale, repository, engine)
            }
        }
    }

    private fun scheduleRepositoryLoad(repository: DictionaryRepository, refreshAfterLoad: Boolean) {
        if (!isStorageAvailable() || !dictionariesWanted) return
        if (refreshAfterLoad) {
            pendingExtraRefreshAfterLoad = true
        }
        if (!repository.isReady && !repository.isLoadStarted) {
            val generation = dictionaryGeneration
            loadScope.launch(dictionaryLoads) {
                try {
                    repository.loadIfNeeded()
                    if (repository.isReady) {
                        cursorHandler.post {
                            // Released meanwhile: this repository is detached.
                            if (generation != dictionaryGeneration) return@post
                            // A subtype switch can promote the same cached dictionary mid-load.
                            if (repository === dictionaryRepository) {
                                refreshSuggestionsAfterDictionaryReady(repository)
                                return@post
                            }
                            if (!pendingExtraRefreshAfterLoad || !isEnabled()) return@post
                            pendingExtraRefreshAfterLoad = false
                            val word = selectionPreview ?: tracker.currentWord
                            if (word.isNotBlank()) {
                                updateSuggestionsForWord(word)
                            } else if (selectionPreview == null && previousCompletedWord == null) {
                                publishSentenceStartPredictionsOrStarter()
                            }
                        }
                    }
                } catch (_: CancellationException) {
                    // Cancelled due to rapid switches; safe to ignore.
                } catch (e: Exception) {
                    Log.e("PlektraIME", "Failed to load extra dictionary", e)
                }
            }
        }
    }

    private fun isSoftPredictionBoundary(boundaryChar: Char?): Boolean {
        return boundaryChar == ' ' || boundaryChar == ',' || boundaryChar == ';' || boundaryChar == ':'
    }

    private fun boundaryCharFor(keyCode: Int, event: KeyEvent?): Char? {
        val unicodeChar = event?.unicodeChar ?: 0
        return when {
            unicodeChar != 0 -> unicodeChar.toChar()
            keyCode == KeyEvent.KEYCODE_SPACE -> ' '
            keyCode == KeyEvent.KEYCODE_ENTER -> '\n'
            keyCode == KeyEvent.KEYCODE_COMMA -> ','
            keyCode == KeyEvent.KEYCODE_SEMICOLON -> ';'
            keyCode == KeyEvent.KEYCODE_PERIOD -> '.'
            keyCode == KeyEvent.KEYCODE_SLASH -> '/'
            keyCode == KeyEvent.KEYCODE_LEFT_BRACKET -> '['
            keyCode == KeyEvent.KEYCODE_RIGHT_BRACKET -> ']'
            keyCode == KeyEvent.KEYCODE_BACKSLASH -> '\\'
            else -> KeyCharacterMap.load(KeyCharacterMap.VIRTUAL_KEYBOARD)
                .get(keyCode, 0)
                .takeIf { it != 0 }
                ?.toChar()
        }
    }

    /** True at an empty field or after a sentence end; null when the editor text is unavailable. */
    private fun sentenceStartAt(inputConnection: InputConnection?, prefix: String? = null): Boolean? {
        val before = prefix?.takeLast(SENTENCE_CONTEXT_CHARS) ?: try {
            inputConnection?.getTextBeforeCursor(SENTENCE_CONTEXT_CHARS, 0)
        } catch (_: Exception) {
            null
        } ?: return null
        val last = before.trimEnd(::isSentencePadding).lastOrNull()
        return if (last == null) before.length < SENTENCE_CONTEXT_CHARS else isSentenceEnd(last)
    }

    private fun isSentenceEnd(char: Char?): Boolean = char != null && char in SENTENCE_ENDS

    private fun isSentencePadding(char: Char?): Boolean = char == ' ' || char == '\t' || char == '\u00A0'

    private fun lastCharBeforeCursor(inputConnection: InputConnection?): Char? {
        return try {
            inputConnection?.getTextBeforeCursor(1, 0)?.lastOrNull()
        } catch (_: Exception) {
            null
        }
    }

    /**
     * Synchronizes the pending add-word candidate with the word at the cursor so rapid typing
     * through debounced cursor updates keeps the current word without a blank gap, while
     * clearing the candidate whenever the cursor leaves any word or suggestions are disabled.
     */
    fun clearPendingAddWordIfCursorOutside(inputConnection: InputConnection?) {
        val pending = pendingAddUserWord ?: return
        if (!isEnabled() || !settingsProvider().suggestionsEnabled) {
            cancelPendingWordSuggestions()
            pendingAddUserWord = null
            return
        }
        val currentWord = readCursorWord(inputConnection)?.word
        if (currentWord == null) {
            cancelPendingWordSuggestions()
            pendingAddUserWord = null
            return
        }
        if (currentWord == pending) return
        cancelPendingWordSuggestions()
        pendingAddUserWord = addWordCandidateFor(currentWord)
    }

    // Keep the original prefix for decisions made in the same callback only.
    // Null means that an editor may need a shorter follow-up request.
    private data class CursorWord(val word: String?, val before: String?)

    private fun readCursorWord(
        inputConnection: InputConnection?,
        selectionLength: Int = 0
    ): CursorWord? {
        if (inputConnection == null) return null
        return try {
            val selected = if (selectionLength == 0) "" else {
                inputConnection.getSelectedText(0)?.toString()?.takeIf { it.length == selectionLength } ?: return null
            }
            val left = inputConnection.getTextBeforeCursor(CURSOR_WORD_CONTEXT_CHARS, 0)?.toString()
            val before = if (selectionLength == 0) left.orEmpty() else (left ?: return null) + selected
            val after = inputConnection.getTextAfterCursor(CURSOR_WORD_CONTEXT_CHARS, 0)?.toString()
                ?: if (selectionLength > 0) return null else ""
            CursorWord(wordAtCursor(before, after, selectionLength), left)
        } catch (_: Exception) {
            null
        }
    }

    private fun wordAtCursor(before: String, after: String, selectionLength: Int): String? {
        var start = before.length
        while (start > 0) {
            val ch = before[start - 1]
            val prev = before.getOrNull(start - 2)
            val next = before.getOrNull(start)
            if (!rocks.pkb.plektra.core.Punctuation.isWordBoundary(ch, prev, next)) {
                start--
                continue
            }
            break
        }
        var end = 0
        while (end < after.length) {
            val ch = after[end]
            val prev = if (end == 0) before.lastOrNull() else after[end - 1]
            val next = after.getOrNull(end + 1)
            if (!rocks.pkb.plektra.core.Punctuation.isWordBoundary(ch, prev, next)) {
                end++
                continue
            }
            break
        }
        // The entire range must belong to one word, including its unselected edges.
        if (start > before.length - selectionLength) return null
        val word = before.substring(start) + after.substring(0, end)
        return word.takeUnless { it.isBlank() }
    }

    /**
     * Re-evaluates whether any feature needs the dictionaries. Call on the main thread when a
     * setting or state behind [dictionariesNeeded] may have changed. Dictionaries nothing needs
     * are released after [DICTIONARY_RELEASE_DELAY_MS] and load again once they are needed.
     */
    fun updateDictionaryDemand() {
        if (destroyed.get()) return
        dictionariesWanted = dictionariesNeeded()
        if (dictionariesWanted) {
            releaseRunnable?.let(cursorHandler::removeCallbacks)
            releaseRunnable = null
            preloadDictionary()
        } else if (releaseRunnable == null) {
            releaseRunnable = Runnable(::releaseDictionaries).also {
                cursorHandler.postDelayed(it, DICTIONARY_RELEASE_DELAY_MS)
            }
        }
    }

    private fun releaseDictionaries() {
        releaseRunnable = null
        if (dictionariesWanted) return
        val loading = dictionaryLoads.children.any { it.isActive }
        if (!loading && dictionaryRepositoryCache.values.none { it.isReady || it.isLoadStarted }) return
        dictionaryGeneration++
        dictionaryLoads.cancel()
        dictionaryLoads = SupervisorJob(loadScope.coroutineContext.job)
        pendingInitialContextConnection = null
        // Replace rather than empty the repositories and engines: lookups already running
        // finish on the detached objects. Nothing loads here while no feature needs them.
        updateLocale(currentLocale, forceReload = true)
    }

    /**
     * Preloads the dictionary in background.
     * Should be called during initialization to have dictionary ready when user focuses a field.
     */
    fun preloadDictionary() {
        schedulePrimaryDictionaryLoad(refreshAfterLoad = false)
        activeExtraSuggestionEngines().forEach { scheduleRepositoryLoad(it.repository, refreshAfterLoad = false) }
    }

    private fun ensureDictionaryLoaded(refreshAfterLoad: Boolean = false) {
        if (!dictionaryRepository.isReady) {
            schedulePrimaryDictionaryLoad(refreshAfterLoad)
        }
    }

    private fun schedulePrimaryDictionaryLoad(refreshAfterLoad: Boolean) {
        if (!isStorageAvailable() || !dictionariesWanted) return
        val repository = dictionaryRepository
        if (refreshAfterLoad) {
            pendingPrimaryRefreshAfterLoad = true
        }
        if (repository.isReady) {
            if (refreshAfterLoad) {
                cursorHandler.post { refreshSuggestionsAfterDictionaryReady(repository) }
            }
            return
        }
        if (repository.isLoadStarted) return

        currentLoadJob = loadScope.launch(dictionaryLoads) {
            try {
                repository.loadIfNeeded()
                val shouldRefresh = pendingPrimaryRefreshAfterLoad
                if (shouldRefresh && repository.isReady) {
                    cursorHandler.post { refreshSuggestionsAfterDictionaryReady(repository) }
                }
            } catch (_: CancellationException) {
                // Cancelled due to rapid switches; safe to ignore.
            } catch (e: Exception) {
                Log.e("PlektraIME", "Failed to load dictionary", e)
            }
        }
    }

    private fun refreshSuggestionsAfterDictionaryReady(repository: DictionaryRepository) {
        if (!pendingPrimaryRefreshAfterLoad || !isEnabled() || repository !== dictionaryRepository || !repository.isReady) return
        pendingPrimaryRefreshAfterLoad = false

        pendingInitialContextConnection?.let { inputConnection ->
            pendingInitialContextConnection = null
            if (publishInitialContext(inputConnection)) return
        }

        val word = selectionPreview ?: tracker.currentWord
        val previous = previousCompletedWord
        if (word.isNotBlank()) {
            updateSuggestionsForWord(word)
        } else if (previous == null && selectionPreview == null) {
            publishSentenceStartPredictionsOrStarter()
        } else if (previous != null) {
            publishNextWordPredictions(previous)
        }
    }

    companion object {
        private const val CURSOR_WORD_CONTEXT_CHARS = 128
        internal const val DICTIONARY_RELEASE_DELAY_MS = 5_000L
        private const val PRIMARY_SUGGESTION_BOOST = 0.35
        private const val SENTENCE_CONTEXT_CHARS = 64
        /** Room for punctuation, spaces and the preceding character around a held word. */
        private const val UNKNOWN_WORD_CONTEXT_CHARS = 16
        private val SENTENCE_ENDS = setOf('.', '!', '?', '…', '\n')
    }
}
