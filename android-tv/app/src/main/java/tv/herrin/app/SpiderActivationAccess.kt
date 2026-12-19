package tv.herrin.app

import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.locks.Lock
import java.util.concurrent.locks.ReentrantReadWriteLock

/** The service serializes BROWSE commands. Only an additive site registration
 * within the same grant can share the read side with a pinned, unrelated search.
 * Mutations of existing slots, grant changes and eviction stay exclusive. */
internal class SpiderActivationAccess(private val runtime: ReentrantReadWriteLock) {
    var waitMs = 0L
        private set
    var shared = false
        private set

    fun <T> run(addOnly: Boolean, block: () -> T): T {
        val start = System.nanoTime()
        val lock: Lock = if (addOnly) runtime.readLock() else runtime.writeLock()
        lock.lockInterruptibly()
        return try {
            waitMs = (System.nanoTime() - start) / 1_000_000L
            shared = addOnly
            block()
        } finally {
            lock.unlock()
        }
    }
}

/** A queued Future may be cancelled without ever entering its finally block.
 * Only a call already executing provider code can require process retirement. */
internal class SpiderSearchRun {
    private val state = AtomicInteger(QUEUED)
    private val deadline = java.util.concurrent.atomic.AtomicBoolean()
    fun armDeadline() = !done() && deadline.compareAndSet(false, true)
    fun begin() = state.compareAndSet(QUEUED, RUNNING)
    fun cancelQueued() { state.compareAndSet(QUEUED, FINISHED) }
    fun finish() { state.set(FINISHED) }
    fun done() = state.get() == FINISHED

    companion object {
        // The recovery contract includes cancellation delivery, diagnostic
        // flush, Binder death and process enumeration within five seconds.
        const val CANCEL_GRACE_MS = 3_500L
        private const val QUEUED = 0
        private const val RUNNING = 1
        private const val FINISHED = 2
    }
}
