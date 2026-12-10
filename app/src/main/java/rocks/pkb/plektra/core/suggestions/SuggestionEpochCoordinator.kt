package rocks.pkb.plektra.core.suggestions

import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.atomic.AtomicLong

/**
 * Immutable suggestion snapshot stamped with the monotonic [inputEpoch] of the keystroke
 * that produced it. Once committed to the UI for an epoch, slots MUST NOT jump, reorder,
 * or be overwritten by late async completions.
 */
data class SuggestionSnapshot(
    val inputEpoch: Long,
    val slots: List<SuggestionResult>,
    val timedOut: Boolean = false,
    val computeTimeMs: Double = 0.0
)

/**
 * Enforces the Single-Commit / Epoch-Snapshot invariant for the hard <= 100 ms E2E budget
 * (default 65 ms compute deadline + 16.7 ms 60 Hz frame vsync = < 82 ms).
 *
 * Guarantees:
 * 1. Every new keystroke or reset advances [currentEpoch], immediately invalidating older work.
 * 2. At most ONE [SuggestionSnapshot] is ever committed for a given [inputEpoch], and callback
 *    delivery is serialized under [commitLock] so older callbacks can never overtake newer ones.
 * 3. [executeWithDeadline] enforces a real non-blocking timeout via [withTimeoutOrNull]: if the
 *    slow refiner blocks past [computeDeadlineMs], the fastpath snapshot is published AT the
 *    deadline and the late refiner is cancelled/discarded (0% suggestion jump).
 */
class SuggestionEpochCoordinator(
    val computeDeadlineMs: Long = DEFAULT_COMPUTE_DEADLINE_MS,
    private val clockNanos: () -> Long = System::nanoTime
) {
    private val currentEpochCounter = AtomicLong(0L)
    private val lastCommittedEpochCounter = AtomicLong(0L)
    private val commitLock = Any()

    val currentEpoch: Long
        get() = currentEpochCounter.get()

    val lastCommittedEpoch: Long
        get() = lastCommittedEpochCounter.get()

    /** Advance epoch on a new keystroke, cursor move, or reset, invalidating prior in-flight work. */
    fun nextEpoch(): Long = synchronized(commitLock) {
        currentEpochCounter.incrementAndGet()
    }

    fun isEpochCurrent(epoch: Long): Boolean = epoch == currentEpochCounter.get()

    /**
     * Atomically commits and delivers [snapshot] under [commitLock] if and only if:
     * - [snapshot.inputEpoch] is still the latest active epoch, AND
     * - no snapshot has already been committed for this (or a newer) epoch.
     *
     * Serializing [onCommit] inside [commitLock] guarantees strict monotonic delivery order.
     */
    fun commitOnce(
        snapshot: SuggestionSnapshot,
        onCommit: (SuggestionSnapshot) -> Unit
    ): Boolean {
        synchronized(commitLock) {
            val active = currentEpochCounter.get()
            if (snapshot.inputEpoch != active) return false
            if (snapshot.inputEpoch <= lastCommittedEpochCounter.get()) return false
            lastCommittedEpochCounter.set(snapshot.inputEpoch)
            onCommit(snapshot)
            return true
        }
    }

    /**
     * Real deadline-bounded single-commit execution for coroutines:
     * runs [fastpathProvider] first, then runs [slowRefinerProvider] under [withTimeoutOrNull]
     * for the remaining budget. If the refiner blocks past [computeDeadlineMs], the coroutine
     * times out AT the deadline, cancels refinement, and commits the fastpath snapshot immediately.
     */
    suspend fun executeWithDeadline(
        epoch: Long,
        fastpathProvider: () -> List<SuggestionResult>,
        slowRefinerProvider: (suspend (fastpath: List<SuggestionResult>, remainingMs: Long) -> List<SuggestionResult>)? = null,
        onCommit: (SuggestionSnapshot) -> Unit
    ): SuggestionSnapshot? {
        if (!isEpochCurrent(epoch)) return null
        val startNs = clockNanos()
        val fastSlots = fastpathProvider()
        if (!isEpochCurrent(epoch)) return null

        val elapsedAfterFastMs = (clockNanos() - startNs) / 1_000_000.0
        val remainingMs = (computeDeadlineMs - elapsedAfterFastMs).toLong()

        var finalSlots = fastSlots
        var timedOut = false

        if (slowRefinerProvider != null) {
            if (remainingMs > 2L) {
                val refined = withTimeoutOrNull(remainingMs) {
                    slowRefinerProvider(fastSlots, remainingMs)
                }
                if (!isEpochCurrent(epoch)) return null
                if (refined != null) {
                    finalSlots = refined
                } else {
                    timedOut = true
                }
            } else {
                timedOut = true
            }
        }

        val totalMs = (clockNanos() - startNs) / 1_000_000.0
        val snapshot = SuggestionSnapshot(
            inputEpoch = epoch,
            slots = finalSlots,
            timedOut = timedOut,
            computeTimeMs = totalMs
        )
        return if (commitOnce(snapshot, onCommit)) snapshot else null
    }

    companion object {
        const val DEFAULT_COMPUTE_DEADLINE_MS: Long = 65L
    }
}
