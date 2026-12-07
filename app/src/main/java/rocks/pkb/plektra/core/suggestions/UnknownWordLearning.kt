package rocks.pkb.plektra.core.suggestions

import android.content.Context
import android.util.Log
import java.util.Locale
import java.util.concurrent.Executor
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import rocks.pkb.plektra.SettingsManager

/** Current count of an unknown word in one language and the spelling that would be learned. */
data class UnknownWordCount(val spelling: String, val count: Int)

/**
 * Counts of unknown words on their way into the user dictionary, kept per language under a
 * case-insensitive key, plus the keys the user removed from the dictionary and that must not
 * be learned again on their own.
 */
interface UnknownWordStatsRepository {
    /**
     * Adds one confirmed use. [keepStoredSpelling] keeps an already stored spelling, for uses
     * whose capitals may come from the sentence start or Caps Lock. Returns null for a blocked key.
     */
    fun recordUnknownWord(
        locale: String,
        key: String,
        spelling: String,
        keepStoredSpelling: Boolean,
        nowMs: Long = System.currentTimeMillis()
    ): UnknownWordCount?
    fun unknownWordCount(locale: String, key: String): UnknownWordCount?
    /** Drops the counts of [key] in every language. */
    fun forgetUnknownWord(key: String)
    /** Drops all counts, as part of deleting what was learned from typing; blocks stay. */
    fun clearUnknownWordCounts()
    /** Drops the counts of [key] and keeps it from being counted again. */
    fun blockUnknownWord(key: String, nowMs: Long = System.currentTimeMillis())
    fun unblockUnknownWord(key: String)
    fun isUnknownWordBlocked(key: String): Boolean
}

/** Which completed words may be counted and when a counted use still stands in the editor. */
internal object UnknownWordPolicy {
    /** Shorter unknown words are mostly abbreviations or typos; they stay a manual "+" decision. */
    const val MIN_LENGTH = 3
    /** Same upper bound as the "+" candidate. */
    const val MAX_LENGTH = 48

    /** Characters that may open a standalone word, such as quotes and brackets. */
    private const val OPENING = "([{\"'“„«»‹›‘‚¿¡"

    /** Case-insensitive counting key, shared by counts and removal blocks. */
    fun keyFor(word: String): String = normalizeApostrophes(word).lowercase(Locale.ROOT)

    /**
     * Letters with inner apostrophes only: digits, symbols and URL or address parts never count.
     * Words joined to their neighbours by symbols are rejected later by [standsAsFinishedWord].
     */
    fun isCountable(word: String): Boolean {
        val normalized = normalizeApostrophes(word)
        if (normalized.length !in MIN_LENGTH..MAX_LENGTH) return false
        if (!normalized.first().isLetter() || !normalized.last().isLetter()) return false
        if (normalized.count { it.isLetter() } < MIN_LENGTH) return false
        return normalized.all { it.isLetter() || it == '\'' }
    }

    /**
     * Capitals that the sentence start or Caps Lock may have produced do not replace a
     * spelling that was already seen, so "Plektra" at a sentence start keeps an earlier "plektra".
     */
    fun mayOnlyReflectAutomaticCapitals(word: String, sentenceStart: Boolean): Boolean {
        val letters = word.filter { it.isLetter() }
        if (letters.length > 1 && letters.all { it.isUpperCase() }) return true
        return sentenceStart && word.first().isUpperCase() && word.drop(1).none { it.isUpperCase() }
    }

    /**
     * True when [before], the editor text in front of the character that starts the next word,
     * ends with [word] as a separate token: preceded by the start of the text, a space or an
     * opening quote or bracket, and followed by punctuation that contains a space. "example." in
     * "example.com", "user" in "user@host" or a word edited after its boundary all fail.
     */
    fun standsAsFinishedWord(before: CharSequence, word: String): Boolean {
        val text = normalizeApostrophes(before.toString())
        var end = text.length
        var sawSpace = false
        while (end > 0) {
            val ch = text[end - 1]
            if (ch.isLetterOrDigit() || ch == '\'') break
            if (ch.isWhitespace()) sawSpace = true
            end--
        }
        if (!sawSpace) return false
        // Only sentence punctuation may sit between the word and the first following space.
        val firstSpace = (end until text.length).first { text[it].isWhitespace() }
        if ((end until firstSpace).any { text[it] !in CLOSING_PUNCTUATION }) return false
        val expected = normalizeApostrophes(word)
        if (end < expected.length || !text.regionMatches(end - expected.length, expected, 0, expected.length)) {
            return false
        }
        val preceding = text.getOrNull(end - expected.length - 1) ?: return true
        return preceding.isWhitespace() || preceding in OPENING
    }

    private const val CLOSING_PUNCTUATION = ".,;:!?…)]}\"'“”‘’«»‹›"

    private fun normalizeApostrophes(text: String): String =
        text.replace('’', '\'').replace('‘', '\'').replace('ʼ', '\'')
}

/**
 * Background thread for all unknown-word storage, shared by every keyboard session and the
 * dictionary page so that counts, blocks and unblocks apply in the order they happened.
 */
internal object UnknownWordLearningStorage {
    private const val TAG = "UnknownWordLearning"

    private val worker: ExecutorService = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "plektra-unknown-words").apply { isDaemon = true }
    }

    val executor: Executor = Executor { task ->
        worker.execute {
            try {
                task.run()
            } catch (e: Exception) {
                Log.w(TAG, "Unknown-word storage task failed", e)
            }
        }
    }

    /** A word removed from the user dictionary is not learned again unless the user adds it. */
    fun onUserWordRemoved(context: Context, word: String) {
        val key = UnknownWordPolicy.keyFor(word.trim()).takeIf { it.isNotEmpty() } ?: return
        val store = UnknownWordStore.shared(context)
        executor.execute { store.blockUnknownWord(key) }
    }

    /** Adding a word by hand lifts an earlier removal block. */
    fun onUserWordAddedManually(context: Context, word: String) {
        val key = UnknownWordPolicy.keyFor(word.trim()).takeIf { it.isNotEmpty() } ?: return
        val store = UnknownWordStore.shared(context)
        executor.execute { store.unblockUnknownWord(key) }
    }

    /**
     * Counts are only kept while they can lead somewhere: switching auto-learning to Off or
     * turning personalization off deletes them. Learned words and removal blocks stay. Called by
     * the setters, after a restore and when the keyboard starts, which covers values written
     * without the setters.
     */
    fun clearCountsIfLearningOff(context: Context) {
        val learningOn = SettingsManager.getSuggestionsPersonalizationEnabled(context) &&
            SettingsManager.getSuggestionsAutoLearnThreshold(context) > 0
        if (learningOn) return
        val store = UnknownWordStore.shared(context)
        executor.execute { store.clearUnknownWordCounts() }
    }

    internal fun flushForTests() {
        worker.submit {}.get(5, TimeUnit.SECONDS)
    }
}

/**
 * Follows one completed unknown word until it is clear whether it stays.
 *
 * A use counts once the user starts the next word, reported by a typed character or, for
 * hardware keys, by the cursor update after it, and the editor still shows the word unchanged
 * as its own token right before it (see [UnknownWordPolicy.standsAsFinishedWord]). Deleting it,
 * an auto-correction or suggestion that replaced it, an undo, or typing on elsewhere therefore
 * leaves nothing to count, whichever code path changed the text, and the store only ever adds
 * confirmed uses. The last word before leaving a field is not counted. After an auto-correction
 * undo the restored original completes at the next boundary and counts like any typed word.
 */
internal class UnknownWordLearner(
    private val store: () -> UnknownWordStatsRepository,
    private val executor: Executor,
    private val postToMain: (Runnable) -> Unit,
    /** Runs on the main thread; returns whether the word was added to the user dictionary. */
    private val onThresholdReached: (spelling: String) -> Boolean
) {
    private data class Pending(
        val localeTag: String,
        val key: String,
        val spelling: String,
        val keepStoredSpelling: Boolean
    )

    private var pending: Pending? = null

    val pendingWord: String? get() = pending?.spelling

    fun hold(localeTag: String, word: String, sentenceStart: Boolean) {
        pending = Pending(
            localeTag = localeTag,
            key = UnknownWordPolicy.keyFor(word),
            spelling = word,
            keepStoredSpelling = UnknownWordPolicy.mayOnlyReflectAutomaticCapitals(word, sentenceStart)
        )
    }

    fun discard() {
        pending = null
    }

    /** Forgets the held use and every count, together with the other learned typing data. */
    fun clearCounts() {
        pending = null
        val repository = store()
        executor.execute { repository.clearUnknownWordCounts() }
    }

    /**
     * Called once the next word has begun: [before] is the editor text in front of that word's
     * first characters, null when the editor could not be read.
     */
    fun confirm(before: CharSequence?, threshold: Int) {
        val occurrence = pending ?: return
        pending = null
        if (threshold <= 0 || before == null) return
        if (!UnknownWordPolicy.standsAsFinishedWord(before, occurrence.spelling)) return
        val repository = store()
        executor.execute {
            val count = repository.recordUnknownWord(
                locale = occurrence.localeTag,
                key = occurrence.key,
                spelling = occurrence.spelling,
                keepStoredSpelling = occurrence.keepStoredSpelling
            ) ?: return@execute
            if (count.count < threshold) return@execute
            postToMain(Runnable {
                // Counts stay at the threshold when learning has to wait, e.g. in a private field,
                // so that the next confirmed use tries again.
                if (onThresholdReached(count.spelling)) {
                    executor.execute { repository.forgetUnknownWord(occurrence.key) }
                }
            })
        }
    }
}
