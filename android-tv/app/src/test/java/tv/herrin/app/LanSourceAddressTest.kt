package tv.herrin.app

import org.junit.Assert.*
import org.junit.Test

class LanSourceAddressTest {
    @Test fun warehouseNormalizationMatchesTvBoxAndOtherModulesStayHttps() {
        for (raw in listOf("http://饭太硬.net/tv", "https://饭太硬.net/tv", "HTTP://example.org/a")) {
            assertEquals(TvBoxUrl.normalize(raw, true), AdditionalServiceConfigs.sourceAddress(raw))
        }
        for (raw in listOf("file:///a", "https://user:pass@example.org/a", "https://example.org/a#b",
            "http://example.org:0/a", "http://example.org/" + "a".repeat(2048), "http://example.org/a\nb")) {
            assertThrows(IllegalArgumentException::class.java) { AdditionalServiceConfigs.sourceAddress(raw) }
        }
        assertThrows(IllegalArgumentException::class.java) { AdditionalServiceConfigs.checkedAddress("http://example.org/a") }
    }

    @Test fun pairingDeadlineCannotBeExtendedByUnapprovedRequests() {
        var now = 0L
        val pairing = ConfigPairingSession() { now }
        assertTrue(pairing.request(pairing.pairing))
        now = 179_999
        assertTrue(pairing.request(pairing.pairing))
        now = 180_000
        pairing.confirm()
        assertTrue(pairing.expired())
        assertNull(pairing.claim(pairing.pairing))
    }
}
