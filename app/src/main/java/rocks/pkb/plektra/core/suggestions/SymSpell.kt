package rocks.pkb.plektra.core.suggestions

import java.util.concurrent.locks.ReentrantReadWriteLock
import kotlin.concurrent.read
import kotlin.concurrent.write

/**
 * Minimal SymSpell implementation (delete-only, up to maxEditDistance).
 * Stores terms with frequency and generates deletes for fast lookup.
 *
 * Thread safety: all reads/writes to [dictionary] and [deletes] are guarded by [rwLock],
 * and the optional long-word suffix/prefix extension is published as an immutable
 * [LongWordIndexSnapshot] so lazy warmup never mutates the legacy [deletes] map.
 */
class SymSpell(
    private val maxEditDistance: Int = 2,
    private val prefixLength: Int = 7
) {

    data class SuggestItem(
        val term: String,
        val distance: Int,
        val frequency: Int
    )

    private data class LongWordIndexSnapshot(
        val longPrefixTerms: Map<String, List<String>>,
        val suffixDeletes: Map<String, List<String>>
    )

    private val rwLock = ReentrantReadWriteLock()
    // term -> frequency
    private val dictionary: MutableMap<String, Int> = mutableMapOf()
    // delete -> list of terms that produced this delete
    private val deletes: MutableMap<String, MutableList<String>> = mutableMapOf()
    // Immutable snapshot for long words (len > prefixLength), rebuilt lazily without mutating `deletes`
    @Volatile private var longWordSnapshot: LongWordIndexSnapshot? = null

    fun addWord(term: String, frequency: Int) {
        if (term.isEmpty()) return
        rwLock.write {
            val existing = dictionary[term]
            if (existing == null || frequency > existing) {
                dictionary[term] = frequency
            }

            val key = term.take(prefixLength)
            deletes.getOrPut(key) { mutableListOf() }.let { bucket ->
                if (!bucket.contains(term)) bucket.add(term)
            }
            generateDeletes(key, maxEditDistance) { delete ->
                deletes.getOrPut(delete) { mutableListOf() }.let { bucket ->
                    if (!bucket.contains(term)) bucket.add(term)
                }
            }
            // Invalidate immutable long-word snapshot so next extended lookup sees the new long word cleanly
            if (term.length > prefixLength && longWordSnapshot != null) {
                longWordSnapshot = null
            }
        }
    }

    /**
     * Populate from precomputed deletes and term frequencies.
     * Expects deletes keyed by normalized delete string -> list of terms.
     */
    fun loadSerialized(
        terms: Map<String, Int>,
        deletesMap: Map<String, List<String>>
    ) {
        rwLock.write {
            dictionary.clear()
            dictionary.putAll(terms)
            deletes.clear()
            deletesMap.forEach { (delete, list) ->
                deletes[delete] = list.toMutableList()
            }
            longWordSnapshot = null
        }
    }

    private fun getOrBuildLongWordSnapshot(): LongWordIndexSnapshot {
        longWordSnapshot?.let { return it }
        // Copy long terms under read lock so we never hold a lock while building the snapshot
        val longTerms: List<String> = rwLock.read {
            dictionary.keys.filter { it.length > prefixLength }
        }
        val prefixMap = HashMap<String, MutableList<String>>()
        val suffixMap = HashMap<String, MutableList<String>>()
        for (term in longTerms) {
            val pKey = term.take(prefixLength)
            prefixMap.getOrPut(pKey) { ArrayList() }.add(term)
            val sKey = term.takeLast(prefixLength)
            // Each dictionary key occurs once, and deletes are shorter than the full suffix.
            suffixMap.getOrPut(sKey) { ArrayList() }.add(term)
            generateDeletes(sKey, maxEditDistance) { delete ->
                // All deletes of this term are emitted together. A repeated delete can only
                // match the last entry, even in a bucket shared by thousands of words.
                val bucket = suffixMap.getOrPut(delete) { ArrayList() }
                if (bucket.lastOrNull() != term) bucket.add(term)
            }
        }
        val snapshot = LongWordIndexSnapshot(prefixMap, suffixMap)
        longWordSnapshot = snapshot
        return snapshot
    }

    @JvmOverloads
    fun lookup(
        input: String,
        maxSuggestions: Int = 8,
        includeSuffixIndex: Boolean = false,
        maxEditDistanceOverride: Int = maxEditDistance,
        frequencyProvider: ((String) -> Int)? = null
    ): List<SuggestItem> {
        if (input.isEmpty() || maxSuggestions <= 0) return emptyList()
        val effectiveMaxDist = maxEditDistanceOverride.coerceIn(0, maxEditDistance)
        val extSnapshot = if (includeSuffixIndex && input.length > prefixLength) {
            getOrBuildLongWordSnapshot()
        } else {
            null
        }

        return rwLock.read {
            val suggestions = mutableListOf<SuggestItem>()
            val suggestionSet = HashSet<String>()
            val consideredDeletes = HashSet<String>()
            val consideredTerms = HashSet<String>()

            val inputPrefix = input.take(prefixLength)
            val queue: ArrayDeque<String> = ArrayDeque()
            queue.add(inputPrefix)
            consideredDeletes.add(inputPrefix)

            fun addSuggestion(term: String, distance: Int) {
                val freq = frequencyProvider?.invoke(term) ?: (dictionary[term] ?: 0)
                if (frequencyProvider != null && freq <= 0) return
                val item = SuggestItem(term, distance, freq)
                if (suggestionSet.add(term)) {
                    suggestions.add(item)
                } else {
                    val idx = suggestions.indexOfFirst { it.term == term }
                    if (idx >= 0 && suggestions[idx].frequency < freq) {
                        suggestions[idx] = item
                    }
                }
            }

            if (dictionary.containsKey(input)) {
                addSuggestion(input, 0)
            }

            while (queue.isNotEmpty()) {
                val candidate = queue.removeAt(0)
                val distance = inputPrefix.length - candidate.length
                if (distance > effectiveMaxDist) continue

                deletes[candidate]?.forEach { suggestionTerm ->
                    if (!consideredTerms.add(suggestionTerm)) return@forEach
                    val editDistance = damerauDistanceLimited(input, suggestionTerm, effectiveMaxDist)
                    if (editDistance >= 0 && editDistance <= effectiveMaxDist) {
                        addSuggestion(suggestionTerm, editDistance)
                    }
                }

                if (distance < effectiveMaxDist) {
                    for (i in candidate.indices) {
                        val delete = candidate.removeRange(i, i + 1)
                        if (consideredDeletes.add(delete)) {
                            queue.add(delete)
                        }
                    }
                }
            }

            if (extSnapshot != null) {
                // 1. Check exact prefixKey bucket for long words (fixes serialized .dict self-prefix omission)
                extSnapshot.longPrefixTerms[inputPrefix]?.forEach { suggestionTerm ->
                    if (!consideredTerms.add(suggestionTerm)) return@forEach
                    val editDistance = damerauDistanceLimited(input, suggestionTerm, effectiveMaxDist)
                    if (editDistance >= 0 && editDistance <= effectiveMaxDist) {
                        addSuggestion(suggestionTerm, editDistance)
                    }
                }
                // 2. Check suffix-delete buckets for late-position typos
                val inputSuffix = input.takeLast(prefixLength)
                val suffixQueue = ArrayDeque<String>()
                val consideredSuffixDeletes = HashSet<String>()
                suffixQueue.add(inputSuffix)
                consideredSuffixDeletes.add(inputSuffix)
                while (suffixQueue.isNotEmpty()) {
                    val candidate = suffixQueue.removeFirst()
                    val distance = inputSuffix.length - candidate.length
                    if (distance > effectiveMaxDist) continue
                    extSnapshot.suffixDeletes[candidate]?.forEach { suggestionTerm ->
                        if (!consideredTerms.add(suggestionTerm)) return@forEach
                        val editDistance = damerauDistanceLimited(input, suggestionTerm, effectiveMaxDist)
                        if (editDistance >= 0 && editDistance <= effectiveMaxDist) {
                            addSuggestion(suggestionTerm, editDistance)
                        }
                    }
                    if (distance < effectiveMaxDist) {
                        for (i in candidate.indices) {
                            val delete = candidate.removeRange(i, i + 1)
                            if (consideredSuffixDeletes.add(delete)) {
                                suffixQueue.add(delete)
                            }
                        }
                    }
                }
            }

            suggestions.sortedWith(
                compareBy<SuggestItem> { it.distance }
                    .thenByDescending { it.frequency }
                    .thenBy { it.term.length }
                    .thenBy { it.term }
            ).take(maxSuggestions)
        }
    }

    private fun generateDeletes(term: String, distance: Int, emit: (String) -> Unit) {
        fun recurse(current: String, d: Int) {
            if (d == 0) return
            for (i in current.indices) {
                val deleted = current.removeRange(i, i + 1)
                emit(deleted)
                recurse(deleted, d - 1)
            }
        }
        recurse(term, distance)
    }

    private fun damerauDistanceLimited(a: String, b: String, maxDistance: Int): Int {
        if (kotlin.math.abs(a.length - b.length) > maxDistance) return -1
        val prev = IntArray(b.length + 1) { it }
        val curr = IntArray(b.length + 1)
        val prevPrev = IntArray(b.length + 1)

        for (i in 1..a.length) {
            curr[0] = i
            var minRow = curr[0]
            for (j in 1..b.length) {
                val cost = if (a[i - 1] == b[j - 1]) 0 else 1
                var value = minOf(
                    prev[j] + 1,
                    curr[j - 1] + 1,
                    prev[j - 1] + cost
                )
                if (i > 1 && j > 1 &&
                    a[i - 1] == b[j - 2] &&
                    a[i - 2] == b[j - 1]
                ) {
                    value = minOf(value, prevPrev[j - 2] + 1)
                }
                curr[j] = value
                if (value < minRow) minRow = value
            }
            if (minRow > maxDistance) return -1
            for (k in 0..b.length) {
                prevPrev[k] = prev[k]
                prev[k] = curr[k]
            }
        }
        return if (prev[b.length] <= maxDistance) prev[b.length] else -1
    }
}
