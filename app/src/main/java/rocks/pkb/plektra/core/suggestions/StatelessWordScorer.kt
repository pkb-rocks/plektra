package rocks.pkb.plektra.core.suggestions

import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.Callable
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executor
import java.util.concurrent.FutureTask
import java.util.concurrent.Semaphore
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

/** One CPU pool across languages, including sessions retiring during a router reload. */
internal object StatelessWordScorer {
    const val WIDTH = 4
    private val shared = newPool()
    private val slots = Semaphore(WIDTH)

    internal fun newPool() = ThreadPoolExecutor(
        WIDTH, WIDTH, 5, TimeUnit.SECONDS, ArrayBlockingQueue(WIDTH),
        { task -> Thread(task, "Plektra-LM").apply { isDaemon = true } }
    ).apply { allowCoreThreadTimeOut(true) }

    // The caller owns the session lock. Future cancellation would not join native Run().
    fun score(words: List<String>, executor: Executor = shared, evaluate: (String) -> Double?): DoubleArray? {
        if (Thread.currentThread().isInterrupted) return null
        val scores = DoubleArray(words.size)
        val jobs = words.map { word -> FutureTask(Callable { evaluate(word) }) }
        // Never queue a new batch behind another model while holding its session lock.
        // Keep the bounded queue for workers returning from a completed FutureTask.
        if (!slots.tryAcquire(jobs.size)) return null
        return try {
            runReserved(jobs, executor, scores)
        } finally {
            slots.release(jobs.size)
        }
    }

    private fun runReserved(
        jobs: List<FutureTask<Double?>>,
        executor: Executor,
        scores: DoubleArray
    ): DoubleArray? {
        val owner = Thread.currentThread()
        var accepted = 0
        var interrupted = false
        var failed = false
        try {
            for (job in jobs) {
                executor.execute(job)
                accepted++
            }
        } catch (_: RuntimeException) {
            failed = true
        } finally {
            // Drain even after partial rejection, worker failure or coordinator interruption.
            for (i in 0 until accepted) {
                while (true) {
                    try {
                        val value = jobs[i].get()
                        if (value == null || !value.isFinite()) failed = true else scores[i] = value
                        break
                    } catch (_: InterruptedException) {
                        interrupted = true
                    } catch (_: ExecutionException) {
                        failed = true
                        break
                    }
                }
            }
            if (interrupted) owner.interrupt()
        }
        return if (failed || owner.isInterrupted) null else scores
    }
}
