package tv.herrin.app

import java.io.IOException
import java.lang.reflect.InvocationTargetException
import kotlinx.coroutines.CompletableDeferred
import org.junit.Assert.*
import org.junit.Test

class SpiderBinding76Test {
    @Test fun disconnectDetachesCallersBeforeImmediateCompletionAndPreservesNewRegistration() {
        val old = List(3) { CompletableDeferred<Boolean>() }
        val pending = old.withIndex().associateTo(linkedMapOf()) { it.index to it.value }
        val next = CompletableDeferred<Boolean>()
        old.forEachIndexed { i, item ->
            item.invokeOnCompletion {
                pending.remove(i)
                pending[42] = next
            }
        }
        pending.takeWaiters().forEach { it.complete(true) }
        assertTrue(old.all { it.isCompleted })
        assertEquals(mapOf(42 to next), pending)
        val bind = old.toMutableList()
        bind.takeWaiters().forEach { bind.remove(it); bind.add(next) }
        assertEquals(List(3) { next },bind)
    }

    @Test fun onlyConsecutiveDistinctSitesInOneAuthorityCanRetireABindingOnce() {
        var now = 100L
        val gate = SpiderBindingRecovery { now }
        fun fail(site: String, jar: String = "a", type: SpiderBootFault = SpiderBootFault.JNI) =
            gate.shouldRebind(jar,site,type)
        assertFalse(fail("1"))
        assertFalse(fail("1"))
        assertFalse(fail("2","b"))
        gate.healthy("a")
        assertFalse(fail("2"))
        now += 12001
        assertFalse(fail("1"))
        assertFalse(fail("2",type = SpiderBootFault.DENIED))
        assertFalse(fail("1"))
        assertTrue(fail("2"))
        gate.rebound("a")
        assertFalse(fail("1"))
        assertFalse(fail("2"))
        now += 60001
        assertFalse(fail("2"))
        assertTrue(fail("1"))
    }

    @Test fun bootClassificationUsesTypesAndPhaseNotPluginMessages() {
        fun classify(t: Throwable) = SpiderBootFault.from(
            SpiderInitializationFailure(InvocationTargetException(t)), SpiderStartupTrace.Stage.SPIDER_INIT)
        assertEquals(SpiderBootFault.NETWORK,classify(IOException("JNI")))
        assertEquals(SpiderBootFault.DENIED,classify(SecurityException("LINKAGE")))
        assertEquals(SpiderBootFault.JNI,classify(UnsatisfiedLinkError()))
        assertEquals(SpiderBootFault.SITE_INIT,classify(IllegalStateException()))
        assertFalse(classify(ClassNotFoundException()).shared)
        assertFalse(SpiderBootFault.from(IllegalStateException(),SpiderStartupTrace.Stage.DOWNLOAD).shared)
    }
}
