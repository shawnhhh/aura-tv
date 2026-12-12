package tv.herrin.app

import org.junit.Assert.*
import org.junit.Test

class OwnedSpiderMedia75Test {
    @Test fun neverTreatAnUnapprovedAddressOrHostCapabilityAsAPrivateMediaPath() {
        val host = "http://127.0.0.1:17010"
        val source = "$host/stream/one.mp4?p=a%2Bb+z&signature=a%3Db"
        assertEquals(source, SpiderOwnedMedia.localTarget(source,8000).toString())
        assertEquals("$host/live", SpiderOwnedMedia.localTarget("http://localhost:17010/live",8000).toString())
        assertNull(SpiderOwnedMedia.localTarget(source,17010))
        for (address in listOf("https://127.0.0.1:17010/a", "http://example.org:17010/a", "http://127.0.0.1:22/a",
            "http://user@127.0.0.1:17010/video", "http://127.0.0.1:7890", "http://[::]:17010/file",
            "$host/health", "$host/proxy/tmp", "$host/xx/../trace", "$host/xx/%2E%2e/trace",
            "$host/%70roxy", "$host/file?%73ession=old","$host/file?siteKey=other","$host/file#foo",
            "$host/file?__herrin_media=1","$host/file?x=1\n")) {
            assertNull(address, SpiderOwnedMedia.localTarget(address,8000))
        }
    }
}
