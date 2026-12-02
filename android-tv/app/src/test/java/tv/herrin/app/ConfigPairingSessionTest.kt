package tv.herrin.app
import org.junit.Assert.*
import org.junit.Test
class ConfigPairingSessionTest {
    @Test fun confirmationRequiredSingleUseAndIndependentIdleTimeout() {
        var now = 100L
        val s = ConfigPairingSession { now }
        assertEquals(64, s.pairing.length)
        assertFalse(s.request("wrong"))
        assertTrue(s.request(s.pairing))
        assertNull(s.claim(s.pairing))
        s.confirm()
        val session = s.claim(s.pairing)!!
        assertNull(s.claim(s.pairing))
        now += 180_001
        assertTrue(s.authorized(session))
        assertFalse(s.expired())
        now += 29 * 60_000
        assertTrue(s.authorized(session))
        now += 30 * 60_000
        assertFalse(s.authorized(session))
        assertTrue(s.expired())
    }
    @Test fun anExportRetainsOwnershipAcrossManagementExpiryUntilExplicitRevocation() {
        var now = 0L
        val session = ConfigPairingSession() { now }
        assertTrue(session.request(session.pairing))
        session.confirm()
        val grant = session.claim(session.pairing)!!
        now = 30 * 60_000L
        assertTrue(session.expired())
        assertFalse(session.authorized(grant))
        assertFalse(session.ownsExport("another-session"))
        assertTrue(session.ownsExport(grant))
        session.close()
        assertFalse(session.ownsExport(grant))
    }

    @Test fun managementResumesAcrossQrAndThirtyMinuteBoundaryOnlyWithUserActivity() {
        var now = 0L
        val pairing = ConfigPairingSession { now }
        assertTrue(pairing.request(pairing.pairing))
        pairing.confirm()
        val grant = pairing.claim(pairing.pairing)!!
        now = 29 * 60_000L
        assertTrue(pairing.authorized(grant, interactive = true))
        now = 31 * 60_000L
        assertTrue(pairing.authorized(grant, interactive = false))
        assertFalse(pairing.request(pairing.pairing))
        now = 58 * 60_000L
        assertTrue(pairing.authorized(grant, interactive = false))
        now = 59 * 60_000L
        assertFalse(pairing.authorized(grant, interactive = false))
    }

    @Test fun pairingTimeoutAndExplicitClose() {
        var now = 0L
        val s = ConfigPairingSession { now }
        now = 180_000
        assertFalse(s.request(s.pairing))
        assertTrue(s.expired())
        val t = ConfigPairingSession()
        t.request(t.pairing); t.confirm(); val key = t.claim(t.pairing)!!
        t.close(); assertFalse(t.authorized(key)); assertTrue(t.expired())
    }
}
