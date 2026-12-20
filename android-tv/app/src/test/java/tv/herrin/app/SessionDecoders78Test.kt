package tv.herrin.app

import org.junit.Assert.*
import org.junit.Test

class SessionDecoders78Test {
    private val hevc = "video/hevc"
    private val ac3 = "audio/ac3"

    @Test fun oneSameItemRecoveryPerTypeAndResetAtItemBoundary() {
        val attempts = DecoderAttempts()
        for (code in 4001..4005) {
            val change = attempts.choose(true, code, hevc, false, true, true, "vendor", setOf("vendor"))
            assertEquals(DecoderChange(hevc), change)
            assertNull(attempts.choose(true, code, hevc, false, true, true, "vendor", emptySet()))
            assertTrue(attempts.choose(false, 4003, ac3, false, true, true, null, emptySet())!!.software)
            assertNull(attempts.choose(false, 4003, ac3, false, true, true, null, emptySet()))
            assertEquals(change, attempts.current(true))
            attempts.clear()
            assertNull(attempts.current(true))
            assertNull(attempts.current(false))
        }
    }

    @Test fun networkContainerDrmAndAlreadySoftwareFailuresNeverRequestDecoderReplay() {
        val attempts = DecoderAttempts()
        for (code in listOf(1001,1003,2002,2004,3001,3003,4006,5001,6001,6007)) {
            assertNull(attempts.choose(true,code,hevc,false,true,true,"codec",setOf("codec","alt")))
        }
        assertNull(attempts.choose(true,4003,hevc,true,true,true,"codec",setOf("codec","alt")))
        assertNull(attempts.choose(true,4003,hevc,false,false,true,"codec",setOf("codec","alt")))
        assertNull(attempts.current(true))
    }

    @Test fun platformOnlyRequiresADifferentObservedCandidate() {
        val attempts = DecoderAttempts()
        val dv = "video/dolby-vision"
        for (set in listOf(emptySet(),setOf("dv"),setOf("another","unrelated"))) {
            assertNull(attempts.choose(true,4003,dv,false,true,false,"dv",set))
        }
        val next = attempts.choose(true,4003,dv,false,true,false,"dv",setOf("dv","hevc"))
        assertEquals(DecoderChange(dv, "dv"), next)
        assertFalse(next!!.software)
        assertNull(attempts.choose(true,4003,dv,false,true,false,"hevc",setOf("dv","hevc")))
    }

    @Test fun onlyTheObservedApi28Eac3ComponentIsDiverted() {
        val name = "OMX.MS.AC3.Decoder"
        assertTrue(unreliableEac3Decoder(28, "audio/eac3", name))
        assertTrue(unreliableEac3Decoder(28, "audio/eac3-joc", name))
        assertFalse(unreliableEac3Decoder(28, ac3, name))
        assertFalse(unreliableEac3Decoder(29, "audio/eac3", name))
        assertFalse(unreliableEac3Decoder(28, "audio/eac3", "OMX.other.AC3.Decoder"))
        assertFalse(unreliableEac3Decoder(28, "audio/eac3", null))
    }

    @Test fun deviceInspectionIncludesMainstreamMimeFamilies() {
        assertTrue(DeviceMediaCapabilities.videoMimes.containsAll(setOf("video/avc","video/hevc","video/av01",
            "video/dolby-vision","video/mpeg2","video/x-vnd.on2.vp8","video/x-vnd.on2.vp9")))
        assertTrue(DeviceMediaCapabilities.audioMimes.containsAll(setOf("audio/mp4a-latm","audio/mpeg",
            "audio/flac","audio/opus","audio/vnd.dts","audio/vnd.dts.hd","audio/true-hd","audio/eac3")))
    }
}
