package rocks.pkb.plektra.core.suggestions

import java.util.concurrent.locks.ReentrantReadWriteLock
import kotlin.math.abs
import kotlin.math.min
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
    // Prefix deletes already include learned words. Only the exact suffix is
    // missing when we skip the broad delete buckets for distant windows.
    private val learnedSuffixes = HashMap<String, MutableList<String>>()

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
            if (existing == null && term.length > prefixLength && longWordSnapshot != null) {
                learnedSuffixes.getOrPut(term.takeLast(prefixLength)) { ArrayList() }.add(term)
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
            learnedSuffixes.clear()
            longWordSnapshot = null
        }
    }

    internal val hasLongWordIndex: Boolean get() = longWordSnapshot != null

    internal fun prepareLongWordIndex() {
        getOrBuildLongWordSnapshot()
    }

    private fun getOrBuildLongWordSnapshot(): LongWordIndexSnapshot {
        longWordSnapshot?.let { return it }
        return rwLock.write {
            longWordSnapshot ?: buildLongWordSnapshot().also { longWordSnapshot = it }
        }
    }

    private fun buildLongWordSnapshot(): LongWordIndexSnapshot {
        val prefixMap = HashMap<String, MutableList<String>>()
        val suffixMap = HashMap<String, MutableList<String>>()
        for (term in dictionary.keys) {
            if (term.length <= prefixLength) continue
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
        return LongWordIndexSnapshot(prefixMap, suffixMap)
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

            // With a gap between the two windows, one edit (even a transposition)
            // leaves at least one end intact. Both exact buckets are in the snapshot.
            val separatedEnds = extSnapshot != null && input.length > 2 * prefixLength + 1
            val exactEndsOnly = separatedEnds && effectiveMaxDist == 1
            // With two edits at least one window still has at most one edit.
            val windowDistance = if (separatedEnds && effectiveMaxDist == 2) 1 else effectiveMaxDist
            if (separatedEnds && learnedSuffixes.isNotEmpty()) {
                learnedSuffixes[input.takeLast(prefixLength)]?.forEach { term ->
                    if (consideredTerms.add(term)) {
                        val distance = damerauDistanceLimited(input, term, effectiveMaxDist)
                        if (distance >= 0) addSuggestion(term, distance)
                    }
                }
            }
            // Learned terms with an edited suffix are in the exact prefix bucket.
            while ((!exactEndsOnly || learnedSuffixes.isNotEmpty()) && queue.isNotEmpty()) {
                val candidate = queue.removeAt(0)
                val distance = inputPrefix.length - candidate.length
                if (distance > effectiveMaxDist) continue

                deletes[candidate]?.forEach { suggestionTerm ->
                    if (abs(input.length - suggestionTerm.length) > effectiveMaxDist) return@forEach
                    if (!consideredTerms.add(suggestionTerm)) return@forEach
                    val editDistance = damerauDistanceLimited(input, suggestionTerm, effectiveMaxDist)
                    if (editDistance >= 0 && editDistance <= effectiveMaxDist) {
                        addSuggestion(suggestionTerm, editDistance)
                    }
                }

                if (!exactEndsOnly && distance < windowDistance) {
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
                    if (abs(input.length - suggestionTerm.length) > effectiveMaxDist) return@forEach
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
                        if (abs(input.length - suggestionTerm.length) > effectiveMaxDist) return@forEach
                        if (!consideredTerms.add(suggestionTerm)) return@forEach
                        val editDistance = damerauDistanceLimited(input, suggestionTerm, effectiveMaxDist)
                        if (editDistance >= 0 && editDistance <= effectiveMaxDist) {
                            addSuggestion(suggestionTerm, editDistance)
                        }
                    }
                    if (!exactEndsOnly && distance < windowDistance) {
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
}

internal fun damerauDistanceLimited(a: String, b: String, maxDist: Int): Int {
    val la = a.length
    val lb = b.length
    if (abs(la - lb) > maxDist) return -1
    if (a == b) return 0
    if (maxDist == 1) return singleEditDistance(a, b)
    var prevPrev = IntArray(lb + 1)
    var prev = IntArray(lb + 1) { it }
    var curr = IntArray(lb + 1)
    for (i in 1..la) {
        curr[0] = i
        var minRow = i
        val ca = a[i - 1]
        for (j in 1..lb) {
            val cb = b[j - 1]
            val cost = if (ca == cb) 0 else 1
            var value = min(min(prev[j] + 1, curr[j - 1] + 1), prev[j - 1] + cost)
            if (i > 1 && j > 1 && ca == b[j - 2] && a[i - 2] == cb) {
                val tval = prevPrev[j - 2] + 1
                if (tval < value) value = tval
            }
            curr[j] = value
            if (value < minRow) minRow = value
        }
        if (minRow > maxDist) return -1
        val tmp = prevPrev
        prevPrev = prev
        prev = curr
        curr = tmp
    }
    return if (prev[lb] <= maxDist) prev[lb] else -1
}

private fun singleEditDistance(a: String, b: String): Int {
    // The common single-edit path needs no matrix or temporary strings.
    val short = if (a.length <= b.length) a else b
    val long = if (a.length <= b.length) b else a
    var i = 0
    while (i < short.length && short[i] == long[i]) i++
    if (i == short.length) return long.length - short.length
    if (short.length != long.length) {
        return if (short.regionMatches(i, long, i + 1, short.length - i)) 1 else -1
    }
    if (i + 1 < short.length && short[i] == long[i + 1] && short[i + 1] == long[i]) i++
    return if (short.regionMatches(i + 1, long, i + 1, short.length - i - 1)) 1 else -1
}
