package rocks.pkb.plektra.core.suggestions

import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.system.measureTimeMillis
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class NextWordPredictorAsyncLearningTest {

    @Test
    fun learnDoesNotBlockOnStoreWrite_andPredictsPendingBigramImmediately() {
        val store = BlockingNGramRepository()
        val predictor = NextWordPredictor(store)

        try {
            val elapsedMs = measureTimeMillis {
                predictor.learn(Locale.GERMANY, "ich", "bin")
            }

            assertTrue("learn should only enqueue work", elapsedMs < 100)
            assertEquals(
                listOf("bin"),
                predictor.predict(Locale.GERMANY, "ich").map { it.candidate }
            )
            assertTrue(store.writeStarted.await(1, TimeUnit.SECONDS))

            store.releaseWrites()
            predictor.flushLearningForTests()

            assertEquals(listOf("bin"), store.predict("de-DE", "ich", 3).map { it.word })
        } finally {
            store.releaseWrites()
            predictor.destroy()
        }
    }

    @Test
    fun forgetCancelsQueuedWriteBeforeItReachesStore() {
        val store = BlockingNGramRepository()
        val predictor = NextWordPredictor(store)

        try {
            predictor.learn(Locale.GERMANY, "block", "first")
            assertTrue(store.writeStarted.await(1, TimeUnit.SECONDS))

            predictor.learn(Locale.GERMANY, "ich", "bin")
            assertEquals(
                listOf("bin"),
                predictor.predict(Locale.GERMANY, "ich").map { it.candidate }
            )

            predictor.forget(Locale.GERMANY, "ich", "bin")
            assertTrue(predictor.predict(Locale.GERMANY, "ich").isEmpty())

            store.releaseWrites()
            predictor.flushLearningForTests()

            assertEquals(listOf("first"), store.predict("de-DE", "block", 3).map { it.word })
            assertFalse(store.learnedWords().contains("bin"))
        } finally {
            store.releaseWrites()
            predictor.destroy()
        }
    }

    @Test
    fun forgetWhileSameWriteIsInsideStoreHidesExistingRowAndDrainsDeleteAtShutdown() {
        val store = BlockingNGramRepository()
        val predictor = NextWordPredictor(store)
        try {
            predictor.learn(Locale.GERMANY, "ich", "bin")
            assertTrue(store.writeStarted.await(2, TimeUnit.SECONDS))
            store.seed("de-DE", "ich", "Bin")
            assertTrue(predictor.forget(Locale.GERMANY, "ich", "BIN"))
            assertTrue(predictor.predict(Locale.GERMANY, "ich").isEmpty())
            assertEquals(listOf("Bin"), store.learnedWords())
            predictor.destroy()
            assertFalse(predictor.forgetNextWordEverywhere(Locale.GERMANY, "bin"))
        } finally {
            store.releaseWrites()
            predictor.destroy()
        }
        runBlocking { withTimeout(2_000) { predictor.awaitLearningStopped() } }
        assertTrue(store.learnedWords().isEmpty())
    }

    @Test
    fun readThatCapturedRowBeforeDeletionCannotReturnItAfterWriterDrains() = runBlocking {
        val store = BlockingNGramRepository()
        store.seed("de-DE", "ich", "bin")
        val captured = CountDownLatch(1)
        val release = CountDownLatch(1)
        val predictor = NextWordPredictor(object : UserNGramRepository by store {
            override fun predict(locale: String, prefix: String, limit: Int): List<UserNGramStore.Prediction> {
                val rows = store.predict(locale, prefix, limit)
                captured.countDown()
                release.await(4, TimeUnit.SECONDS)
                return rows
            }
        })
        try {
            val read = async(Dispatchers.IO) { predictor.predict(Locale.GERMANY, "ich") }
            assertTrue(captured.await(2, TimeUnit.SECONDS))
            predictor.forget(Locale.GERMANY, "ich", "bin")
            predictor.flushLearningForTests()
            assertTrue(store.learnedWords().isEmpty())
            release.countDown()
            assertTrue(read.await().isEmpty())
        } finally {
            release.countDown()
            predictor.destroy()
        }
    }

    @Test
    fun readDuringDeletionSeesRelearnCompletedBeforeDatabaseReturns() = runBlocking {
        val store = BlockingNGramRepository()
        store.seed("de-DE", "ich", "Bin")
        store.releaseWrites()
        val deleting = CountDownLatch(1)
        val reading = CountDownLatch(1)
        val releaseDelete = CountDownLatch(1)
        val releaseRead = CountDownLatch(1)
        val predictor = NextWordPredictor(object : UserNGramRepository by store {
            override fun delete(locale: String, prefix: String, nextWord: String): Int {
                deleting.countDown()
                releaseDelete.await(4, TimeUnit.SECONDS)
                return store.delete(locale, prefix, nextWord)
            }

            override fun predict(locale: String, prefix: String, limit: Int): List<UserNGramStore.Prediction> {
                reading.countDown()
                releaseRead.await(4, TimeUnit.SECONDS)
                return store.predict(locale, prefix, limit)
            }
        })
        try {
            predictor.forget(Locale.GERMANY, "ich", "Bin")
            assertTrue(deleting.await(2, TimeUnit.SECONDS))
            val read = async(Dispatchers.IO) { predictor.predict(Locale.GERMANY, "ich") }
            assertTrue(reading.await(2, TimeUnit.SECONDS))
            predictor.learn(Locale.GERMANY, "ich", "bin")
            releaseDelete.countDown()
            predictor.flushLearningForTests()
            assertEquals(listOf("bin"), store.learnedWords())
            releaseRead.countDown()
            assertEquals(listOf("bin"), read.await().map { it.candidate })
        } finally {
            releaseDelete.countDown()
            releaseRead.countDown()
            predictor.destroy()
        }
    }

    @Test
    fun sentenceAndGlobalDeletesPreserveOnlySubsequentLearning() {
        val store = BlockingNGramRepository()
        val predictor = NextWordPredictor(store)
        try {
            predictor.learnSentenceStart(Locale.GERMANY, "Hallo")
            assertTrue(store.writeStarted.await(2, TimeUnit.SECONDS))
            predictor.forgetSentenceStart(Locale.GERMANY, "Hallo")
            predictor.learnSentenceStart(Locale.GERMANY, "Hallo")
            predictor.learn(Locale.GERMANY, "ich", "bin")
            store.seed("de-DE", "heute", "Bin")
            store.seed("en", "the", "bin")
            predictor.forgetNextWordEverywhere(Locale.GERMANY, "bin")
            assertTrue(predictor.predict(Locale.GERMANY, "heute").isEmpty())
            predictor.learn(Locale.GERMANY, "ich", "bin")
            assertEquals("bin", predictor.predict(Locale.GERMANY, "ich").single().candidate)
            store.releaseWrites()
            predictor.flushLearningForTests()
            assertEquals(1.0, predictor.predictSentenceStart(Locale.GERMANY).single().score, 0.0)
            assertEquals(1.0, predictor.predict(Locale.GERMANY, "ich").single().score, 0.0)
            assertTrue(predictor.predict(Locale.GERMANY, "heute").isEmpty())
            assertEquals("bin", predictor.predict(Locale.ENGLISH, "the").single().candidate)
        } finally {
            store.releaseWrites()
            predictor.destroy()
        }
    }

    @Test
    fun shutdownDrainsAcceptedWritesAndRejectsLateLearning() {
        val store = BlockingNGramRepository()
        val predictor = NextWordPredictor(store)
        try {
            predictor.learn(Locale.GERMANY, "block", "first")
            assertTrue(store.writeStarted.await(1, TimeUnit.SECONDS))
            predictor.learn(Locale.GERMANY, "ich", "bin")
            predictor.destroy()
            predictor.learn(Locale.GERMANY, "nach", "Ende")
            assertTrue(store.learnedWords().isEmpty())
        } finally {
            store.releaseWrites()
            predictor.destroy()
        }
        runBlocking { withTimeout(2_000) { predictor.awaitLearningStopped() } }
        assertEquals(listOf("first", "bin"), store.learnedWords())
    }

    @Test
    fun predictNeverMissesBigramWhenAsyncWriteCompletesMidPredict() {
        val store = BlockingNGramRepository()
        val predictor = NextWordPredictor(store)

        try {
            predictor.learn(Locale.GERMANY, "ich", "bin")
            assertTrue(store.writeStarted.await(1, TimeUnit.SECONDS))

            // Simulate the async writer persisting to store and clearing pending right
            // as store.predict() finishes reading the pre-write snapshot.
            store.onPredictAfterRead = {
                store.releaseWrites()
                predictor.flushLearningForTests()
            }

            assertEquals(
                listOf("bin"),
                predictor.predict(Locale.GERMANY, "ich").map { it.candidate }
            )
            store.onPredictAfterRead = null
            assertEquals(listOf("bin"), store.predict("de-DE", "ich", 3).map { it.word })
        } finally {
            store.onPredictAfterRead = null
            store.releaseWrites()
            predictor.destroy()
        }
    }

    @Test
    fun predictDeduplicatesBigramVisibleInBothPendingAndStoreDuringHandoff() {
        val store = BlockingNGramRepository()
        val predictor = NextWordPredictor(store)

        try {
            predictor.learn(Locale.GERMANY, "ich", "bin")
            assertTrue(store.writeStarted.await(1, TimeUnit.SECONDS))

            // Pending is read first, then the async writer persists to store before store.predict() reads.
            store.onPredictBeforeRead = {
                store.releaseWrites()
                predictor.flushLearningForTests()
            }

            assertEquals(
                listOf("bin"),
                predictor.predict(Locale.GERMANY, "ich").map { it.candidate }
            )
        } finally {
            store.onPredictBeforeRead = null
            store.releaseWrites()
            predictor.destroy()
        }
    }
    private class BlockingNGramRepository : UserNGramRepository {
        val writeStarted = CountDownLatch(1)
        @Volatile var onPredictBeforeRead: (() -> Unit)? = null
        @Volatile var onPredictAfterRead: (() -> Unit)? = null
        private val releaseWrites = CountDownLatch(1)
        private val lock = Any()
        private val learned = mutableListOf<LearnedBigram>()

        override fun learn(locale: String, prefix: String, nextWord: String, nowMs: Long) {
            writeStarted.countDown()
            releaseWrites.await(2, TimeUnit.SECONDS)
            synchronized(lock) {
                learned.add(LearnedBigram(locale, prefix, nextWord, nowMs))
            }
        }

        override fun predict(locale: String, prefix: String, limit: Int): List<UserNGramStore.Prediction> {
            onPredictBeforeRead?.invoke()
            val result = synchronized(lock) {
                learned
                    .filter { it.locale == locale && it.prefix == prefix }
                    .groupBy { it.nextWord }
                    .map { (word, rows) ->
                        UserNGramStore.Prediction(
                            word = word,
                            count = rows.size,
                            lastUsed = rows.maxOf { it.nowMs }
                        )
                    }
                    .sortedWith(
                        compareByDescending<UserNGramStore.Prediction> { it.count }
                            .thenByDescending { it.lastUsed }
                    )
                    .take(limit)
            }
            onPredictAfterRead?.invoke()
            return result
        }

        override fun delete(locale: String, prefix: String, nextWord: String): Int {
            synchronized(lock) {
                val before = learned.size
                learned.removeAll {
                    it.locale == locale &&
                        it.prefix == prefix &&
                        it.nextWord.equals(nextWord, ignoreCase = true)
                }
                return before - learned.size
            }
        }

        override fun deleteNextWord(locale: String, nextWord: String): Int {
            synchronized(lock) {
                val before = learned.size
                learned.removeAll {
                    it.locale == locale && it.nextWord.equals(nextWord, ignoreCase = true)
                }
                return before - learned.size
            }
        }

        override fun clearAll() {
            synchronized(lock) {
                learned.clear()
            }
        }

        fun seed(locale: String, prefix: String, word: String) {
            synchronized(lock) { learned.add(LearnedBigram(locale, prefix, word, 1)) }
        }

        fun releaseWrites() {
            releaseWrites.countDown()
        }

        fun learnedWords(): List<String> {
            synchronized(lock) {
                return learned.map { it.nextWord }
            }
        }

        private data class LearnedBigram(
            val locale: String,
            val prefix: String,
            val nextWord: String,
            val nowMs: Long
        )
    }
}
