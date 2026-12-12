package rocks.pkb.plektra.core.suggestions

import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.FutureTask
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.zip.ZipFile
import kotlin.concurrent.thread

class StatelessWordScorerTest {
    @get:Rule val temp = TemporaryFolder()

    @Test
    fun fourWordsOverlapButKeepInputOrderAndIdleWorkersRetire() {
        val pool = StatelessWordScorer.newPool()
        val entered = CountDownLatch(4)
        val last = CountDownLatch(1)
        try {
            assertTrue(pool.allowsCoreThreadTimeOut())
            pool.setKeepAliveTime(50, TimeUnit.MILLISECONDS)
            val scores = StatelessWordScorer.score(listOf("0", "1", "2", "3"), pool) {
                entered.countDown()
                check(entered.await(3, TimeUnit.SECONDS))
                if (it == "3") last.countDown() else check(last.await(3, TimeUnit.SECONDS))
                it.toDouble()
            }
            assertArrayEquals(doubleArrayOf(0.0, 1.0, 2.0, 3.0), scores, 0.0)
            repeat(10) {
                assertArrayEquals(doubleArrayOf(2.0, 1.0),
                    StatelessWordScorer.score(listOf("2", "1"), pool) { it.toDouble() }, 0.0)
            }
            assertEquals(4, pool.largestPoolSize)
            val until = System.nanoTime() + TimeUnit.SECONDS.toNanos(3)
            while (pool.poolSize > 0 && System.nanoTime() < until) Thread.sleep(10)
            assertEquals(0, pool.poolSize)
        } finally {
            pool.shutdownNow()
        }
    }

    @Test
    fun partialRejectionFailureAndInterruptionDrainStartedWork() {
        for (mode in listOf("reject", "throw", "interrupt")) {
            val entered = CountDownLatch(1)
            val release = CountDownLatch(1)
            val second = CountDownLatch(1)
            val exited = AtomicBoolean()
            var submitted = 0
            val executor = Executor { task ->
                if (++submitted == 2 && mode == "reject") {
                    second.countDown()
                    throw RejectedExecutionException()
                }
                thread { task.run() }
            }
            val run = FutureTask {
                val result = StatelessWordScorer.score(listOf("first", "second"), executor) {
                    if (it == "first") {
                        entered.countDown()
                        check(release.await(5, TimeUnit.SECONDS))
                        exited.set(true)
                    } else {
                        second.countDown()
                        if (mode == "throw") error("failed word")
                    }
                    1.0
                }
                assertTrue(exited.get())
                assertEquals(mode == "interrupt", Thread.currentThread().isInterrupted)
                result
            }
            val owner = thread { run.run() }
            try {
                assertTrue(entered.await(3, TimeUnit.SECONDS))
                assertTrue(second.await(3, TimeUnit.SECONDS))
                if (mode == "interrupt") owner.interrupt()
                assertFalse(run.isDone)
            } finally {
                release.countDown()
            }
            assertNull(mode, run.get(3, TimeUnit.SECONDS))
            assertNotNull(StatelessWordScorer.score(List(4) { "a" }) { 1.0 })
        }
        assertNull(StatelessWordScorer.score(listOf("a", "b")) { null })
        assertNull(StatelessWordScorer.score(listOf("a", "b")) { Double.NaN })
    }

    private fun modelDir(): File {
        val root = System.getenv("PLEKTRA_LM_BUNDLES_DIR")
        assumeTrue("Set PLEKTRA_LM_BUNDLES_DIR for real CPU tests", !root.isNullOrBlank())
        val dir = temp.newFolder()
        ZipFile(File(root, "plektra_lm_de_en.zip")).use { zip ->
            for (name in listOf("model_stateless_int8.onnx", "tokenizer.json")) {
                zip.getInputStream(zip.getEntry(name)).use { input ->
                    File(dir, name).outputStream().use { input.copyTo(it) }
                }
            }
        }
        return dir
    }

    private val session = AnalysisSessionContext("qa", Locale.GERMAN, listOf(Locale.ENGLISH), "meeting")
    private val typed = "Handballspielzeut"
    private val options = listOf("Handballspielzeugt", "Handballspielzeit", "Handballspielzeug", "Handball")
        .mapIndexed { i, word ->
            WordCorrectionCandidate(word, 1, 1.5 - i * 0.1, 0.7, CandidateOrigin.FULL_SYMSPELL,
                autoReplaceBlocked = i == 1)
        }

    @Test
    fun realMultiTokenRankingMatchesSerialIncludingConfidenceVetoSingleAndTail() {
        val dir = modelDir()
        val tokenizer = ByteLevelBpeTokenizer.fromFile(File(dir, "tokenizer.json"))
        for (word in listOf(typed) + options.take(3).map { it.word }) {
            val (ids, context) = tokenizer.wordTokenSpan(session.precedingText, word, 64)
            assertTrue(ids.size - context > 1)
        }
        // Four candidates plus the typed word exceed the pool, selecting the serial path.
        val serial = OnnxLmReranker(OnnxLmConfig(dir, maxRerankCandidates = 4)).use {
            assertTrue(it.load())
            it.rerankCandidates(session, typed, options, 5000).also { _ ->
                assertEquals(1L, it.neuralCompletedCount)
            }.filter { candidate -> candidate.word != options.last().word }
        }
        OnnxLmReranker(OnnxLmConfig(dir)).use { model ->
            assertTrue(model.load())
            assertEquals(serial + options.last(), model.rerankCandidates(session, typed, options, 5000))
            val single = options.subList(1, 2)
            assertEquals(serial.filter { it.word == single.first().word },
                model.rerankCandidates(session, typed, single, 5000))
            assertEquals(2L, model.neuralCompletedCount)
            assertEquals(0L, model.deadlineFallbackCount)
        }
    }

    @Test
    fun completedSingleCandidateUsesRemainingBudgetButLateBatchIsDiscarded() {
        val owner = Thread.currentThread()
        var started = CountDownLatch(2)
        var elapsed = 64_000_000L
        OnnxLmReranker(OnnxLmConfig(modelDir())) {
            if (Thread.currentThread() !== owner) {
                started.countDown()
                0L
            } else if (started.count == 0L) elapsed else 0L
        }.use { model ->
            assertTrue(model.load())
            val single = options.take(1)
            assertEquals(CandidateOrigin.LM_RERANKED,
                model.rerankCandidates(session, typed, single, 65).single().origin)
            assertEquals(0L, started.count)
            started = CountDownLatch(4)
            elapsed = 66_000_000L
            assertSame(options, model.rerankCandidates(session, typed, options, 65))
            assertEquals(0L, started.count)
            assertEquals(1L, model.deadlineFallbackCount)
            assertEquals(1L, model.neuralCompletedCount)
        }
    }

    @Test
    fun occupiedWorkersRejectWholeBatchImmediatelyAndRecoverAfterFailure() {
        val words = listOf("0", "1", "2", "3")
        val entered = CountDownLatch(4)
        val release = CountDownLatch(1)
        val first = FutureTask {
            StatelessWordScorer.score(words) {
                entered.countDown()
                check(release.await(5, TimeUnit.SECONDS))
                if (it == "0") error("failed word")
                it.toDouble()
            }
        }
        thread { first.run() }
        val attempted = AtomicBoolean()
        try {
            assertTrue(entered.await(3, TimeUnit.SECONDS))
            val second = FutureTask {
                StatelessWordScorer.score(words) { attempted.set(true); it.toDouble() }
            }
            thread { second.run() }
            assertNull(second.get(1, TimeUnit.SECONDS))
            assertFalse(attempted.get())
            assertFalse(first.isDone)
        } finally {
            release.countDown()
        }
        assertNull(first.get(3, TimeUnit.SECONDS))
        repeat(10) {
            assertArrayEquals(doubleArrayOf(0.0, 1.0, 2.0, 3.0),
                StatelessWordScorer.score(words) { it.toDouble() }, 0.0)
        }
    }

    @Test
    fun onlyThreeConsecutiveSlowFullBatchesPauseForExactlyFiveSeconds() {
        val owner = Thread.currentThread()
        var now = 0L
        var duration = 0L
        var wait = 0L
        val started = AtomicBoolean()
        lateinit var model: OnnxLmReranker
        model = OnnxLmReranker(OnnxLmConfig(modelDir())) {
            when {
                Thread.currentThread() !== owner -> { started.set(true); now + wait }
                started.get() -> now + wait + duration
                model.stateLock.isHeldByCurrentThread -> now + wait
                else -> now
            }
        }
        model.use {
            assertTrue(model.load())
            fun rank(ms: Long, budget: Long = 65, size: Int = 3, lockMs: Long = 0, paused: Boolean = false) {
                val local = options.take(size)
                val completed = model.neuralCompletedCount
                val fallback = model.deadlineFallbackCount
                duration = ms * 1_000_000L
                wait = lockMs * 1_000_000L
                val result = model.rerankCandidates(session, typed, local, budget)
                assertEquals(!paused, started.getAndSet(false))
                if (paused || ms + lockMs > budget) {
                    assertSame(local, result)
                    assertEquals(completed, model.neuralCompletedCount)
                    assertEquals(fallback + (if (paused) 0L else 1L), model.deadlineFallbackCount)
                } else {
                    assertEquals(completed + 1, model.neuralCompletedCount)
                }
                if (!paused) now += wait + duration
                wait = 0
            }
            repeat(2) { rank(66) }
            rank(65) // On time, resets the streak.
            repeat(2) { rank(66) }
            rank(64, budget = 40) // Short budget alone must not trigger the pause.
            rank(50, lockMs = 20)
            rank(65, budget = 40) // Third genuine overrun.
            val expiry = now + 5_000_000_000L
            rank(0, paused = true)
            rank(10, size = 1)
            rank(10, size = 2)
            rank(70, budget = 100)
            val next = model.predictNextWords(session.copy(precedingText = "Ich gehe nach"),
                3, MultiWordSlotPolicy(enabled = false), 65)
            assertTrue(next.isNotEmpty())
            now = expiry - 1
            rank(0, budget = 40, paused = true)
            now = expiry
            rank(66)
            rank(10)
        }
    }

    @Test
    fun nextWordChecksClosureImmediatelyBeforeStatelessRun() = checkNextWordClose(5)

    @Test
    fun nextWordDiscardsResultsWhenClosedDuringInference() = checkNextWordClose(6)

    private fun checkNextWordClose(closeAt: Int) {
        var reads = 0
        lateinit var model: OnnxLmReranker
        model = OnnxLmReranker(OnnxLmConfig(modelDir())) {
            // Start, lock budget, locked check, stateless precheck, then tensor ready.
            if (++reads == closeAt) {
                val close = thread { model.close() }
                close.join(2000)
                assertFalse(close.isAlive)
                assertTrue(model.stateLock.isLocked)
            }
            0L
        }
        model.use {
            assertTrue(model.load())
            reads = 0
            assertTrue(model.predictNextWords(session.copy(precedingText = "Ich gehe nach"),
                3, MultiWordSlotPolicy(enabled = false), 65).isEmpty())
            if (closeAt == 5) assertEquals(5, reads) else assertTrue(reads >= closeAt)
            assertFalse(model.isReady)
            assertEquals(1L, model.deadlineFallbackCount)
            assertEquals(0L, model.neuralCompletedCount)
        }
    }

    @Test
    fun closeDoesNotWaitForWorkersOrPublishTheirResults() {
        val entered = CountDownLatch(4)
        val release = CountDownLatch(1)
        lateinit var owner: Thread
        val measuring = AtomicBoolean()
        val tokenizing = java.util.concurrent.ConcurrentHashMap.newKeySet<Thread>()
        val model = OnnxLmReranker(OnnxLmConfig(modelDir())) {
            if (measuring.get() && Thread.currentThread() !== owner && !tokenizing.add(Thread.currentThread())) {
                entered.countDown()
                check(release.await(8, TimeUnit.SECONDS))
            }
            System.nanoTime()
        }
        try {
            assertTrue(model.load())
            val result = FutureTask { model.rerankCandidates(session, typed, options, 10000) }
            thread { owner = Thread.currentThread(); measuring.set(true); result.run() }
            assertTrue(entered.await(4, TimeUnit.SECONDS))
            val close = FutureTask { model.close() }
            thread { close.run() }
            close.get(2, TimeUnit.SECONDS)
            assertTrue(model.stateLock.isLocked)
            assertFalse(result.isDone)
            assertFalse(model.isReady)
            release.countDown()
            assertSame(options, result.get(4, TimeUnit.SECONDS))
            assertFalse(model.stateLock.isLocked)
            assertEquals(0L, model.neuralCompletedCount)
            assertEquals(1L, model.deadlineFallbackCount)
        } finally {
            release.countDown()
            model.close()
        }
    }
}
