package rocks.pkb.plektra.core.suggestions

import android.view.textservice.SuggestionsInfo
import java.util.Locale
import java.util.UUID

/**
 * Pure, Robolectric-free SpellChecker result mirroring Android's [SuggestionsInfo] flags
 * so the 2-consumer spell-checker decision logic can be exhaustively unit-tested on JVM.
 */
data class SpellCheckWordDecision(
    val word: String,
    val verdict: WordVerdict,
    val shouldMarkAsTypo: Boolean,
    val suggestions: List<String>,
    val suggestionsAttributes: Int
)

/**
 * Stateless, session-isolated core for Plektra's Android SpellCheckerService consumer.
 *
 * Uses the shared [WordAnalyzer] directly (never coupled to [SuggestionController] or IME
 * cursor/UI state), runs at [AnalysisPriority.SPELL_CHECKER_BACKGROUND] so live IME typing
 * always takes precedence, and enforces the SpellChecker marking threshold:
 *   - KNOWN / VALID_COMPOUND / AMBIGUOUS -> RESULT_ATTR_IN_THE_DICTIONARY (no red underline!)
 *   - LIKELY_TYPO above [ConsumerDecisionThresholds.spellCheckMarkMinConfidence] ->
 *       RESULT_ATTR_LOOKS_LIKE_TYPO + ranked repair suggestions.
 */
class PlektraSpellCheckerCore(
    private val wordAnalyzer: WordAnalyzer,
    private val thresholds: ConsumerDecisionThresholds = ConsumerDecisionThresholds.DEFAULT
) {
    fun createSessionContext(
        locale: Locale,
        extraLocales: List<Locale> = emptyList(),
        usePersonalization: Boolean = true
    ): AnalysisSessionContext = AnalysisSessionContext(
        sessionId = "spellcheck-${UUID.randomUUID()}",
        locale = locale,
        extraLocales = extraLocales,
        precedingText = "",
        priority = AnalysisPriority.SPELL_CHECKER_BACKGROUND,
        usePersonalization = usePersonalization
    )

    fun evaluateWord(
        word: String,
        session: AnalysisSessionContext,
        suggestionsLimit: Int = 5
    ): SpellCheckWordDecision {
        val bgSession = if (session.priority == AnalysisPriority.SPELL_CHECKER_BACKGROUND) {
            session
        } else {
            session.copy(priority = AnalysisPriority.SPELL_CHECKER_BACKGROUND)
        }

        val analysis = wordAnalyzer.analyzeWord(
            word = word,
            session = bgSession,
            maxCandidates = suggestionsLimit.coerceAtLeast(1)
        )

        val markTypo = analysis.shouldMarkAsSpellingError(thresholds)
        if (!markTypo) {
            return SpellCheckWordDecision(
                word = analysis.typed,
                verdict = analysis.verdict,
                shouldMarkAsTypo = false,
                suggestions = emptyList(),
                suggestionsAttributes = SuggestionsInfo.RESULT_ATTR_IN_THE_DICTIONARY
            )
        }

        val suggestions = analysis.candidates
            .take(suggestionsLimit.coerceAtLeast(0))
            .map { it.word }

        val attrs = SuggestionsInfo.RESULT_ATTR_LOOKS_LIKE_TYPO or
            if (analysis.bestConfidence >= thresholds.autoReplaceMinConfidence && suggestions.isNotEmpty()) {
                SuggestionsInfo.RESULT_ATTR_HAS_RECOMMENDED_SUGGESTIONS
            } else {
                0
            }

        return SpellCheckWordDecision(
            word = analysis.typed,
            verdict = analysis.verdict,
            shouldMarkAsTypo = true,
            suggestions = suggestions,
            suggestionsAttributes = attrs
        )
    }

    fun toAndroidSuggestionsInfo(decision: SpellCheckWordDecision): SuggestionsInfo {
        return SuggestionsInfo(
            decision.suggestionsAttributes,
            decision.suggestions.toTypedArray()
        )
    }
}
