package rocks.pkb.plektra.core.suggestions

import java.util.Locale
import java.util.concurrent.atomic.AtomicInteger

/**
 * 4-level word verdict shared across all text consumers (IME + Android SpellCheckerService).
 *
 * Separating word recognition from candidate ranking guarantees that unusual valid words
 * (personal dictionary entries, valid novel German compounds, Kofferworte) are neither
 * red-underlined by the SpellChecker nor silently overwritten by the IME.
 */
enum class WordVerdict {
    /** Explicitly known in the active base dictionary or personal user dictionary. */
    KNOWN,

    /** Plausible novel compound or productive inflection/derivation (0-edit valid decomposition). */
    VALID_COMPOUND,

    /** High-evidence typo with ranked correction candidates. */
    LIKELY_TYPO,

    /** Unknown word with insufficient typo evidence (e.g. Kofferwort, proper noun, jargon). */
    AMBIGUOUS
}

enum class CandidateOrigin {
    FULL_SYMSPELL,
    FULL_SYMSPELL_SUFFIX,
    ORTHOGRAPHIC_VARIANT,
    COMPOUND_PREFIX_ANCHORED,
    COMPOUND_SUFFIX_ANCHORED,
    COMPOUND_MIDDLE_ANCHORED,
    COMPOUND_SEAM_FUGE,
    COMPOUND_DUAL_SEGMENT,
    LM_RERANKED
}

data class WordCorrectionCandidate(
    val word: String,
    val distance: Int,
    val score: Double,
    val confidence: Double,
    val origin: CandidateOrigin,
    val segments: List<String> = emptyList(),
    val keyboardPlausible: Boolean = true,
    /** Structural protections survive changes to confidence and origin during reranking. */
    val autoReplaceBlocked: Boolean = false
)

data class WordAnalysisResult(
    val typed: String,
    val verdict: WordVerdict,
    val isPersonalWord: Boolean = false,
    val exactSegments: List<String> = emptyList(),
    val candidates: List<WordCorrectionCandidate> = emptyList(),
    val bestConfidence: Double = 0.0,
    val latencyMs: Double = 0.0,
    val compoundCompletion: String? = null,
    val autoReplaceBlocked: Boolean = false
) {
    /** Lowest threshold: offer in the IME suggestion bar (0% silent damage). */
    fun shouldOfferInSuggestionBar(thresholds: ConsumerDecisionThresholds = ConsumerDecisionThresholds.DEFAULT): Boolean {
        if (verdict == WordVerdict.KNOWN || verdict == WordVerdict.VALID_COMPOUND) return false
        val best = candidates.firstOrNull() ?: return false
        return best.confidence >= thresholds.suggestMinConfidence
    }

    /** Medium threshold: underline as spelling error in Android SpellCheckerService. */
    fun shouldMarkAsSpellingError(thresholds: ConsumerDecisionThresholds = ConsumerDecisionThresholds.DEFAULT): Boolean {
        if (verdict != WordVerdict.LIKELY_TYPO) return false
        val best = candidates.firstOrNull() ?: return false
        return best.confidence >= thresholds.spellCheckMarkMinConfidence
    }

    /** Highest threshold: silent auto-replace on space/enter in IME (requires keyboard plausibility). */
    fun safeAutoReplaceCandidate(thresholds: ConsumerDecisionThresholds = ConsumerDecisionThresholds.DEFAULT): String? {
        if (verdict != WordVerdict.LIKELY_TYPO) return null
        val best = candidates.firstOrNull() ?: return null
        if (autoReplaceBlocked || best.autoReplaceBlocked || !best.keyboardPlausible) return null
        if (best.confidence < thresholds.autoReplaceMinConfidence) return null
        return best.word
    }
}

/**
 * Distinct decision thresholds enforcing:
 *   suggestMinConfidence < spellCheckMarkMinConfidence < autoReplaceMinConfidence
 */
data class ConsumerDecisionThresholds(
    val suggestMinConfidence: Double = 0.25,
    val spellCheckMarkMinConfidence: Double = 0.62,
    val autoReplaceMinConfidence: Double = 0.78
) {
    init {
        require(suggestMinConfidence in 0.0..1.0) { "suggestMinConfidence out of range" }
        require(spellCheckMarkMinConfidence > suggestMinConfidence && spellCheckMarkMinConfidence <= 1.0) {
            "spellCheckMarkMinConfidence must be strictly greater than suggestMinConfidence"
        }
        require(autoReplaceMinConfidence > spellCheckMarkMinConfidence && autoReplaceMinConfidence <= 1.0) {
            "autoReplaceMinConfidence must be strictly greater than spellCheckMarkMinConfidence"
        }
    }

    companion object {
        val DEFAULT = ConsumerDecisionThresholds()
    }
}

enum class AnalysisPriority {
    /** Interactive keystroke path in the IME; always preempts background spell-checking. */
    IME_INTERACTIVE,

    /** Background Android SpellCheckerService inspection across arbitrary apps. */
    SPELL_CHECKER_BACKGROUND
}

/**
 * Isolated per-consumer session context so IME typing state and multi-app SpellCheckerService
 * requests never share or cross-contaminate context caches.
 */
data class AnalysisSessionContext(
    val sessionId: String,
    val locale: Locale,
    val extraLocales: List<Locale> = emptyList(),
    val precedingText: String = "",
    val priority: AnalysisPriority = AnalysisPriority.IME_INTERACTIVE,
    val usePersonalization: Boolean = true,
    val keyboardLayout: String = "qwertz",
    /** False on synchronous IME key-event boundaries so ONNX inference never blocks key input. */
    val allowNeuralRerank: Boolean = true,
    val includeCompoundCompletion: Boolean = false,
    /** At a key boundary, check exact compounds and veto competing deep repairs without ranking suggestions. */
    val recognitionOnly: Boolean = false,
    /** Per-request strip snapshot before a potentially blocking model call. */
    val onLocalCandidates: ((List<WordCorrectionCandidate>, String?) -> Unit)? = null
)

/**
 * Coordinates resource priority between live IME typing and background SpellCheckerService work
 * so background spell-checking never starves the IME's 100 ms key-to-render budget.
 */
class AnalysisPriorityArbiter {
    private val activeImeTasks = AtomicInteger(0)

    val isImeBusy: Boolean
        get() = activeImeTasks.get() > 0

    inline fun <T> runImeInteractive(block: () -> T): T {
        beginImeInteractive()
        return try {
            block()
        } finally {
            endImeInteractive()
        }
    }

    fun beginImeInteractive() {
        activeImeTasks.incrementAndGet()
    }

    fun endImeInteractive() {
        activeImeTasks.updateAndGet { current -> if (current > 0) current - 1 else 0 }
    }

    /**
     * Returns true if an interactive IME keystroke is currently in flight, signaling background
     * spell-check calls to cooperatively defer or abort expensive work.
     */
    fun shouldDeferBackgroundWork(): Boolean = isImeBusy

    companion object {
        /** Process-wide arbiter shared between the IME and Android SpellCheckerService. */
        val SHARED = AnalysisPriorityArbiter()
    }
}

/**
 * Policy for confidence-gated 2- and 3-word sequences in Suggestion Slot 2 (Phase 2).
 * Slot 0 and Slot 1 remain strictly 1-word (0.00 pp Top-1 dilution).
 */
data class MultiWordSlotPolicy(
    val enabled: Boolean = false,
    val minFirstWordProb: Double = 0.25,
    val minContinuationProb: Double = 0.45,
    val maxPhraseChars: Int = 22
)

/**
 * Pluggable Phase-2 context LM interface (e.g. R05a KV-Cache ONNX or Student_12M).
 * Phase-1 defaults to [NoOpContextLanguageModelReranker] with zero neural overhead.
 */
interface ContextLanguageModelReranker {
    val isReady: Boolean

    fun rerankCandidates(
        session: AnalysisSessionContext,
        typed: String,
        candidates: List<WordCorrectionCandidate>,
        deadlineMs: Long
    ): List<WordCorrectionCandidate>

    fun predictNextWords(
        session: AnalysisSessionContext,
        maxSuggestions: Int,
        multiWordPolicy: MultiWordSlotPolicy,
        deadlineMs: Long
    ): List<SuggestionResult> = emptyList()
}

object NoOpContextLanguageModelReranker : ContextLanguageModelReranker {
    override val isReady: Boolean = false

    override fun rerankCandidates(
        session: AnalysisSessionContext,
        typed: String,
        candidates: List<WordCorrectionCandidate>,
        deadlineMs: Long
    ): List<WordCorrectionCandidate> = candidates
}

/**
 * Stateless word-analysis entry point shared by the IME and Android SpellCheckerService.
 */
interface WordAnalyzer {
    fun analyzeWord(
        word: String,
        session: AnalysisSessionContext,
        maxCandidates: Int = 5
    ): WordAnalysisResult

    /**
     * Snapshot-safe overload allowing callers (e.g. background IME coroutines) to pass
     * explicitly captured repositories instead of re-reading live mutable controller state.
     */
    fun analyzeWordWithSnapshots(
        word: String,
        session: AnalysisSessionContext,
        primaryRepository: DictionaryRepository,
        extraRepositories: List<DictionaryRepository> = emptyList(),
        maxCandidates: Int = 5
    ): WordAnalysisResult = analyzeWord(word, session, maxCandidates)
}
