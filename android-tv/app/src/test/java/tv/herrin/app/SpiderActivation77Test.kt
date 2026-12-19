package tv.herrin.app

import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.locks.ReentrantReadWriteLock
import org.junit.Assert.*
import org.junit.Test

class SpiderActivation77Test {
    @Test fun queuedCancellationCannotBeMisreadAsAHungProvider() {
        val waiting = SpiderSearchRun()
        waiting.cancelQueued()
        assertTrue(waiting.done())
        assertFalse(waiting.begin())
        val active = SpiderSearchRun()
        assertTrue(active.begin())
        active.cancelQueued()
        assertFalse(active.done())
        active.finish()
        assertTrue(active.done())
        assertFalse(active.begin())
    }

    @Test fun addOnlyCanProceedDuringSearchButReplacementStillWaits() {
        val runtime = ReentrantReadWriteLock(true)
        val executor = Executors.newSingleThreadExecutor()
        val replace = AtomicBoolean(false)
        try {
            val started = CountDownLatch(1)
            runtime.readLock().lock()
            val replacement = try {
                val access = SpiderActivationAccess(runtime)
                assertTrue(executor.submit<Boolean> {
                    access.run(true) { runtime.readHoldCount == 1 && !runtime.isWriteLocked }
                }.get(2,TimeUnit.SECONDS))
                assertTrue(access.shared)
                val request = executor.submit<Boolean> {
                    started.countDown()
                    SpiderActivationAccess(runtime).run(false) {
                        replace.set(true)
                        runtime.isWriteLockedByCurrentThread
                    }
                }
                assertTrue(started.await(2,TimeUnit.SECONDS))
                assertFalse(request.isDone)
                assertFalse(replace.get())
                request
            } finally { runtime.readLock().unlock() }
            assertTrue(replacement.get(2,TimeUnit.SECONDS))
            assertTrue(replace.get())
            assertEquals(0,runtime.readLockCount)
            assertFalse(runtime.isWriteLocked)
        } finally { executor.shutdownNow() }
    }

    @Test fun providerFailureDoesNotKeepTheGlobalLock() {
        val runtime = ReentrantReadWriteLock(true)
        for (add in listOf(true,false)) {
            assertThrows(IllegalArgumentException::class.java) {
                SpiderActivationAccess(runtime).run(add) { throw IllegalArgumentException() }
            }
            assertEquals(0,runtime.readLockCount)
            assertFalse(runtime.isWriteLocked)
        }
    }
}
