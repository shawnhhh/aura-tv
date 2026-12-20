package tv.herrin.app

import org.junit.Assert.*
import org.junit.Test

class SpiderRecovery75Test {
    @Test fun coldStartLossIsBoundedPerJarAndResetsAfterRecovery() {
        var now = 100L
        val recovery = SpiderActivationRecovery { now }
        assertEquals(0L, recovery.delayBefore("a"))
        assertTrue(recovery.lost("a"))
        assertTrue(recovery.recovering("a"))
        assertFalse(recovery.recovering("sibling"))
        assertEquals(400L, recovery.delayBefore("a"))
        assertEquals(0L, recovery.delayBefore("sibling"))
        now += 500
        assertFalse(recovery.lost("a"))
        assertEquals(900L, recovery.delayBefore("a"))
        now += 1000
        assertFalse(recovery.lost("a"))
        assertNull(recovery.delayBefore("a"))
        assertEquals(0L, recovery.delayBefore("new-consent:a"))
        now += 6100L
        assertEquals(0L, recovery.delayBefore("a"))
        recovery.healthy("a")
        assertFalse(recovery.recovering("a"))
        assertTrue(recovery.lost("a"))
        now += 13000L
        assertTrue(recovery.lost("a"))
    }
}
