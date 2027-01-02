package rocks.pkb.plektra.core.suggestions

import android.util.Log
import java.text.Normalizer
import java.util.Locale
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking

class NextWordPredictor(
    private val store: UserNGramRepository,
    asyncLearning: Boolean = true
) {
    // Only overlay changes and queue admission share this lock. SQLite never holds it.
    private val lock = Any()
    private val pending = mutableMapOf<Key, PendingPrediction>()
    private val deletions = mutableSetOf<Deletion>()
    private var deletionGeneration = 0L
    @Volatile private var stopped = false
    private val learningQueue = when {
        !asyncLearning -> null
        store is UserNGramStore -> databaseWriter
        else -> AsyncLearningQueue()
    }
    private val drained = CompletableDeferred<Unit>()

    fun learn(locale: Locale, previousWord: String?, nextWord: String?) {
        val prefix = normalizedKey(previousWord, locale) ?: return
        val displayNextWord = cleanDisplayWord(nextWord) ?: return
        learnNormalized(locale.toLanguageTag(), prefix, displayNextWord)
    }

    fun learnSentenceStart(locale: Locale, firstWord: String?) {
        val displayWord = cleanDisplayWord(firstWord) ?: return
        learnNormalized(locale.toLanguageTag(), SENTENCE_START_PREFIX, displayWord)
    }

    fun predict(locale: Locale, previousWord: String?, limit: Int = 3): List<SuggestionResult> {
        val prefix = normalizedKey(previousWord, locale) ?: return emptyList()
        return predictForPrefix(locale, prefix, limit)
    }

    fun predictSentenceStart(locale: Locale, limit: Int = 3): List<SuggestionResult> {
        return predictForPrefix(locale, SENTENCE_START_PREFIX, limit)
    }

    fun forget(locale: Locale, previousWord: String?, nextWord: String?): Boolean {
        val prefix = normalizedKey(previousWord, locale) ?: return false
        val displayNextWord = cleanDisplayWord(nextWord) ?: return false
        return forgetNormalized(locale.toLanguageTag(), prefix, displayNextWord)
    }

    fun forgetSentenceStart(locale: Locale, firstWord: String?): Boolean {
        val displayWord = cleanDisplayWord(firstWord) ?: return false
        return forgetNormalized(locale.toLanguageTag(), SENTENCE_START_PREFIX, displayWord)
    }

    fun forgetNextWordEverywhere(locale: Locale, nextWord: String?): Boolean {
        val displayWord = cleanDisplayWord(nextWord) ?: return false
        return forgetNormalized(locale.toLanguageTag(), null, displayWord)
    }

    // In async mode success means the writer accepted the deletion.
    private fun forgetNormalized(localeTag: String, prefix: String?, word: String): Boolean {
        fun delete() = if (prefix == null) {
            store.deleteNextWord(localeTag, word)
        } else {
            store.delete(localeTag, prefix, word)
        }
        if (learningQueue == null) return !stopped && delete() > 0

        synchronized(lock) {
            if (stopped) return false
            val deletion = Deletion(localeTag, prefix, word)
            pending.keys.removeAll { deletion.matches(it.localeTag, it.prefix, it.word) }
            deletions.add(deletion)
            deletionGeneration++
            learningQueue.enqueue {
                try {
                    delete()
                } finally {
                    synchronized(lock) { deletions.remove(deletion) }
                }
            }
            return true
        }
    }

    private fun learnNormalized(localeTag: String, prefix: String, displayNextWord: String) {
        val nowMs = System.currentTimeMillis()
        if (learningQueue == null) {
            if (!stopped) store.learn(localeTag, prefix, displayNextWord, nowMs)
            return
        }

        synchronized(lock) {
            if (stopped) return
            val key = Key(localeTag, prefix, displayNextWord)
            val batch = pending.getOrPut(key) { PendingPrediction() }
            batch.count++
            batch.lastUsed = nowMs
            learningQueue.enqueue {
                // A re-learn after a deletion has its own batch, even for the same key.
                if (synchronized(lock) { pending[key] !== batch }) return@enqueue
                try {
                    store.learn(localeTag, prefix, displayNextWord, nowMs)
                } finally {
                    synchronized(lock) {
                        batch.count--
                        if (batch.count == 0 && pending[key] === batch) pending.remove(key)
                    }
                }
            }
        }
    }

    private fun predictForPrefix(
        locale: Locale,
        prefix: String,
        limit: Int,
        retryAfterDelete: Boolean = true
    ): List<SuggestionResult> {
        val localeTag = locale.toLanguageTag()
        // A read can return an old SQLite snapshot even after the deletion has finished.
        // Snapshot pending before reading store: learnNormalized persists to store before
        // removing from pending, so reading in the opposite order ensures a just-learned entry
        // is never missed during the handoff between the two.
        val (generation, hidden, overlay) = synchronized(lock) {
            if (stopped) return emptyList()
            Triple(
                deletionGeneration,
                deletions.filter { it.appliesTo(localeTag, prefix) },
                pending.mapNotNull { (key, value) ->
                    if (key.localeTag != localeTag || key.prefix != prefix) null
                    else UserNGramStore.Prediction(key.word, value.count, value.lastUsed)
                }
            )
        }
        val rows = store.predict(localeTag, prefix, limit + hidden.size)
        val shouldRetry = synchronized(lock) {
            if (stopped || generation != deletionGeneration) return emptyList()
            // The rows may predate the delete or already include a subsequent re-learn.
            // Re-read once outside the lock instead of guessing which snapshot SQLite returned.
            retryAfterDelete && hidden.any { it !in deletions }
        }
        if (shouldRetry) return predictForPrefix(locale, prefix, limit, retryAfterDelete = false)
        val stored = rows.filterNot { row -> hidden.any { it.word.equals(row.word, ignoreCase = true) } }
        return mergePredictions(stored, overlay)
            .take(limit)
            .map { prediction ->
                SuggestionResult(
                    candidate = prediction.word,
                    distance = 0,
                    score = prediction.count.toDouble(),
                    source = SuggestionSource.USER,
                    kind = SuggestionKind.NEXT_WORD
                )
            }
    }

    internal fun clearAll() {
        flushLearningForTests()
        synchronized(lock) { pending.clear() }
        store.clearAll()
    }

    internal fun flushLearningForTests() {
        val completed = synchronized(lock) {
            if (stopped) drained else learningQueue?.barrier() ?: return
        }
        runBlocking { completed.await() }
    }

    fun destroy() {
        synchronized(lock) {
            if (stopped) return
            stopped = true
            // The store may close after this instance's last write, even if a newer
            // controller is already submitting work to the same database.
            if (learningQueue == null) drained.complete(Unit)
            else {
                learningQueue.enqueue { drained.complete(Unit) }
                if (store !is UserNGramStore) learningQueue.destroy()
            }
        }
    }

    internal suspend fun awaitLearningStopped() {
        drained.await()
    }

    private fun mergePredictions(
        stored: List<UserNGramStore.Prediction>,
        pending: List<UserNGramStore.Prediction>
    ): List<UserNGramStore.Prediction> {
        if (pending.isEmpty()) return stored
        val merged = linkedMapOf<String, UserNGramStore.Prediction>()
        (stored + pending).forEach { prediction ->
            val existing = merged[prediction.word]
            merged[prediction.word] = if (existing == null) {
                prediction
            } else {
                existing.copy(
                    count = existing.count + prediction.count,
                    lastUsed = maxOf(existing.lastUsed, prediction.lastUsed)
                )
            }
        }
        return merged.values.sortedWith(
            compareByDescending<UserNGramStore.Prediction> { it.count }
                .thenByDescending { it.lastUsed }
        )
    }

    private fun cleanDisplayWord(word: String?): String? {
        val trimmed = word?.trim() ?: return null
        if (trimmed.isEmpty() || trimmed.none { it.isLetterOrDigit() }) return null
        return trimmed
    }

    private fun normalizedKey(word: String?, locale: Locale): String? {
        val cleaned = cleanDisplayWord(word) ?: return null
        val withAsciiCompat = WordNormalization
            .foldCompatibilityLetters(WordNormalization.normalizeApostrophes(cleaned).lowercase(locale))
        val normalized = Normalizer.normalize(withAsciiCompat, Normalizer.Form.NFD)
            .replace(COMBINING_MARKS_REGEX, "")
            .replace(NON_WORD_KEY_REGEX, "")
        return normalized.takeIf { it.isNotBlank() }
    }

    companion object {
        // All production helpers open the same user_ngrams.db in this process.
        // Injected repositories keep a private writer and cannot stall the IME.
        private val databaseWriter by lazy { AsyncLearningQueue() }
        private const val TAG = "NextWordPredictor"
        private const val SENTENCE_START_PREFIX = "__sentence_start__"
        private val COMBINING_MARKS_REGEX = "\\p{Mn}".toRegex()
        private val NON_WORD_KEY_REGEX = "[^\\p{L}\\p{N}]".toRegex()
    }

    private data class Key(val localeTag: String, val prefix: String, val word: String)

    private class PendingPrediction(var count: Int = 0, var lastUsed: Long = 0)

    // Identity distinguishes multiple outstanding deletions of the same word.
    private class Deletion(val localeTag: String, val prefix: String?, val word: String) {
        fun appliesTo(locale: String, context: String) =
            localeTag == locale && (prefix == null || prefix == context)

        fun matches(locale: String, context: String, candidate: String) =
            appliesTo(locale, context) && word.equals(candidate, ignoreCase = true)
    }

    private class AsyncLearningQueue {
        private val channel = Channel<() -> Unit>(Channel.UNLIMITED)
        init {
            CoroutineScope(Dispatchers.IO).launch { consume() }
        }

        private suspend fun consume() {
            for (write in channel) {
                try {
                    write()
                } catch (e: Exception) {
                    Log.e(TAG, "Failed to update next-word learning", e)
                }
            }
        }

        fun enqueue(write: () -> Unit) {
            check(channel.trySend(write).isSuccess)
        }

        fun barrier(): CompletableDeferred<Unit> {
            val completed = CompletableDeferred<Unit>()
            enqueue { completed.complete(Unit) }
            return completed
        }

        fun destroy() {
            // Drain accepted writes and flush acknowledgements without blocking the IME.
            channel.close()
        }
    }
}
