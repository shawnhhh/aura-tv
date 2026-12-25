package tv.herrin.app

import org.junit.Assert.*
import org.junit.Test

class HoldPreview73Test {
    @Test fun stallsAndDelayedKeysDoNotRollBackTheFrameClockOrCauseIntermediateSeeks() {
        for (seconds in listOf(5,10,20)) for (dir in listOf(-1,1)) {
            val seek = RemoteHoldSeek()
            val origin = 15_000_000L
            val duration = 30_000_000L
            seek.down(dir,0,100,origin,duration,100)
            assertTrue(seek.down(dir,1,500,origin,duration,100))
            var last = origin
            for (elapsed in 16..seconds*1000 step 16) {
                val now = 500L + elapsed
                val next = seek.frame(now)!!
                assertTrue((next - last) * dir > 0)
                if (elapsed % 128 == 0) {
                    assertFalse(seek.down(dir,2,now-100,0,0,100))
                    assertEquals(next,seek.frame(now-100))
                    assertNull(seek.up(-dir,now,0,0,100))
                }
                last = next
            }
            assertEquals(last,seek.up(dir,500L + seconds*1000-20,0,0,100))
            assertNull(seek.up(dir,600L + seconds*1000,origin,duration,100))
        }
    }
    @Test fun cancelledAndSupersededGesturesCannotCommit() {
        val s = RemoteHoldSeek()
        s.down(1,0,10,30000,90000,10)
        s.down(1,1,500,30000,90000,10)
        s.down(-1,0,700,30000,90000,700)
        s.down(1,0,701,0,0,10)
        assertNull(s.up(1,800,0,0,10))
        assertEquals(20000L,s.up(-1,900,30000,90000,700))
        s.reset()
        assertNull(s.up(-1,1000,0,0,700))
    }
}
