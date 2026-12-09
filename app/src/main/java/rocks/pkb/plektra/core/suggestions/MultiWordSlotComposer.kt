package rocks.pkb.plektra.core.suggestions

import java.util.Locale

/**
 * Composes the 3-slot next-word suggestion strip with strict non-dilution guarantees:
 *
 * - Slot 0 & Slot 1 are ALWAYS 1-word predictions (0.00 pp Top-1 dilution!).
 * - Slot 2 is upgraded to a 2- or 3-word phrase ONLY when [MultiWordSlotPolicy.enabled] is true,
 *   the phrase fits within [MultiWordSlotPolicy.maxPhraseChars] (<= 22 chars for Titan/Communicator),
 *   and either:
 *   (a) a high-confidence local personal n-gram continuation exists (< 0.05 ms), OR
 *   (b) a confidence-gated KV-cached neural continuation clears [MultiWordSlotPolicy.minContinuationProb].
 */
object MultiWordSlotComposer {

    const val HARD_MAX_PHRASE_CHARS: Int = 22
    private const val MIN_LOCAL_EVIDENCE_COUNT: Double = 2.0
    private val WHITESPACE_REGEX: Regex = try {
        java.util.regex.Pattern.compile(
            "\\s+",
            java.util.regex.Pattern.UNICODE_CHARACTER_CLASS
        ).toRegex()
    } catch (_: IllegalArgumentException) {
        java.util.regex.Pattern.compile("[\\s\\p{Z}\\u0085]+").toRegex()
    }

    fun composeNextWordSlots(
        oneWordCandidates: List<SuggestionResult>,
        phraseCandidate: SuggestionResult?,
        policy: MultiWordSlotPolicy,
        maxSuggestions: Int = 3,
        locale: Locale = Locale.GERMAN
    ): List<SuggestionResult> {
        if (maxSuggestions <= 0) return emptyList()

        // Deduplicate 1-word candidates preserving rank order (reject any Unicode whitespace consistently).
        val dedupedOneWord = ArrayList<SuggestionResult>(maxSuggestions)
        val seen = HashSet<String>()
        for (item in oneWordCandidates) {
            val trimmed = item.candidate.trim()
            if (trimmed.isEmpty() || WHITESPACE_REGEX.containsMatchIn(trimmed)) continue
            val key = trimmed.lowercase(locale)
            if (seen.add(key)) {
                dedupedOneWord.add(item.copy(candidate = trimmed))
                if (dedupedOneWord.size >= maxSuggestions) break
            }
        }

        // Strict Slot-0/Slot-1 invariant: NEVER place a multi-word phrase unless BOTH
        // Slot 0 and Slot 1 are already occupied by valid 1-word candidates!
        if (!policy.enabled || maxSuggestions < 3 || phraseCandidate == null || dedupedOneWord.size < 2) {
            return dedupedOneWord.take(maxSuggestions)
        }

        val maxChars = policy.maxPhraseChars.coerceIn(1, HARD_MAX_PHRASE_CHARS)
        val words = phraseCandidate.candidate.trim().split(WHITESPACE_REGEX).filter { it.isNotEmpty() }
        val normalizedPhrase = words.joinToString(" ")
        val validPhrase = words.size in 2..3 &&
            normalizedPhrase.length <= maxChars &&
            !seen.contains(normalizedPhrase.lowercase(locale))

        if (!validPhrase) {
            return dedupedOneWord.take(maxSuggestions)
        }

        // Preserve Slot 0 & Slot 1 strictly as 1-word predictions; place phrase strictly at Slot 2!
        val result = ArrayList<SuggestionResult>(maxSuggestions)
        result.add(dedupedOneWord[0])
        result.add(dedupedOneWord[1])
        result.add(phraseCandidate.copy(candidate = normalizedPhrase, kind = SuggestionKind.NEXT_WORD))
        return result.take(maxSuggestions)
    }

    /**
     * Fastpath (< 0.05 ms) personal 2- to 3-word phrase builder backed by Plektra's [NextWordPredictor].
     * Extends [firstWord] only when measured local transition counts clear [MIN_LOCAL_EVIDENCE_COUNT]
     * and the smoothed empirical continuation probability clears [MultiWordSlotPolicy.minContinuationProb].
     */
    fun buildLocalPhraseCandidate(
        locale: Locale,
        firstWord: String,
        predictor: NextWordPredictor,
        policy: MultiWordSlotPolicy
    ): SuggestionResult? {
        val cleanFirst = firstWord.trim()
        if (!policy.enabled || cleanFirst.isEmpty() || WHITESPACE_REGEX.containsMatchIn(cleanFirst)) return null
        val maxChars = policy.maxPhraseChars.coerceIn(1, HARD_MAX_PHRASE_CHARS)

        val step2 = pickConfidentLocalContinuation(locale, cleanFirst, predictor, policy.minContinuationProb)
            ?: return null
        val p2 = "$cleanFirst ${step2.first}"
        if (p2.length > maxChars) return null

        val step3 = pickConfidentLocalContinuation(locale, step2.first, predictor, policy.minContinuationProb)
        val (finalPhrase, finalScore) = if (step3 != null && "$p2 ${step3.first}".length <= maxChars) {
            "$p2 ${step3.first}" to (step2.second * step3.second)
        } else {
            p2 to step2.second
        }
        return SuggestionResult(
            candidate = finalPhrase,
            distance = 0,
            score = finalScore,
            source = SuggestionSource.USER,
            kind = SuggestionKind.NEXT_WORD
        )
    }

    private fun pickConfidentLocalContinuation(
        locale: Locale,
        prefix: String,
        predictor: NextWordPredictor,
        minProb: Double
    ): Pair<String, Double>? {
        val candidates = predictor.predict(locale, prefix, limit = 5)
            .filter { item ->
                val w = item.candidate.trim()
                w.isNotEmpty() && !WHITESPACE_REGEX.containsMatchIn(w) && item.score > 0.0
            }
        val top = candidates.firstOrNull() ?: return null
        if (top.score < MIN_LOCAL_EVIDENCE_COUNT) return null
        val totalScore = candidates.sumOf { it.score }
        val smoothedProb = top.score / (totalScore + 1.0)
        if (smoothedProb < minProb) return null
        return top.candidate.trim() to smoothedProb
    }
}
