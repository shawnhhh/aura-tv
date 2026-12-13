package tv.herrin.app

import java.security.cert.CertificateException
import javax.net.ssl.*
import org.junit.Assert.*
import org.junit.Test

@androidx.annotation.OptIn(markerClass = [androidx.media3.common.util.UnstableApi::class])
class PlaybackCompatibility76Test {
    @Test fun noticesDoNotExposeProtocolOrServerDetails() {
        assertTrue(PlaybackTermination.httpNotice(403).contains("授权"))
        assertTrue(PlaybackTermination.httpNotice(404).contains("不可用"))
        assertNotEquals(PlaybackTermination.httpNotice(400),PlaybackTermination.httpNotice(502))
        assertFalse(PlaybackTermination.httpNotice(502).contains("502"))
        assertEquals("MEDIA_PROBE_TLS_ERROR", PlaybackTermination.sourceCode("MEDIA_PROBE_TLS_ERROR","UNKNOWN"))
        assertNotEquals(PlaybackTermination.notice("MEDIA_PROBE_TLS_ERROR",null),
            PlaybackTermination.notice("MEDIA_PROBE_TLS_TIMEOUT",null))
    }

    @Test fun neverRetryTrustNameOrTimeoutFailuresAsProtocolNegotiation() {
        assertEquals(PlaybackTls.PEER, PlaybackTls.classify(SSLPeerUnverifiedException("peer")))
        assertEquals(PlaybackTls.TRUST, PlaybackTls.classify(SSLProtocolException("").initCause(CertificateException())))
        assertEquals(PlaybackTls.TIMEOUT, PlaybackTls.classify(java.net.SocketTimeoutException()))
        assertEquals(PlaybackTls.HANDSHAKE, PlaybackTls.classify(SSLHandshakeException("handshake")))
        assertEquals(PlaybackTls.PROTOCOL, PlaybackTls.classify(SSLProtocolException("protocol")))
        val selected = PlaybackMedia("https://media.test/video",spiderHttp11 = true)
        assertEquals(listOf(okhttp3.Protocol.HTTP_1_1),SpiderMediaTransport(selected).client().protocols)
        assertTrue(okhttp3.Protocol.HTTP_2 in SpiderMediaTransport(selected.copy(spiderHttp11 = false)).client().protocols)
    }

    @Test fun dvFallbackRequiresClearProfile7AndCompleteLayerZeroMain10Config() {
        fun unit(header: Int, second: Int = 1, profile: Int = 2) =
            byteArrayOf(0,0,0,1,header.toByte(),second.toByte(),1,profile.toByte(),0,0)
        val csd = listOf(unit(64) + unit(66) + unit(68))
        fun accepts(codec: String?, encrypted: Boolean = false, data: List<ByteArray> = csd) =
            PlaybackVideoSupport.compatibleBase(codec,encrypted,data)
        assertTrue(accepts("dvhe.07.06"))
        for (profile in listOf(null,"dvhe.05.06","dvhe.08.06","hev1","dvhe.07","dvh1.09.06"))
            assertFalse(accepts(profile))
        assertFalse(accepts("dvhe.07.06", encrypted = true))
        assertFalse(accepts("dvhe.07.06",data = listOf(unit(66))))
        assertFalse(accepts("dvhe.07.06",data = listOf(unit(64),unit(66,9),unit(68))))
        assertFalse(accepts("dvhe.07.06",data = listOf(unit(64),unit(66,1,1),unit(68))))
        assertEquals("unknown",PlaybackVideoSupport.profile("https://example.test/secret"))
        assertEquals("hvc1.2.4.L156.90",PlaybackVideoSupport.profile("hvc1.2.4.L156.90"))
    }

    @Test fun getOnlyListenerAvoidsSpeculativeHeadAndKeepsOrdinaryProbePolicy() {
        assertFalse(PlaybackFormatRetry.needsInitialMimeProbe("http://127.0.0.1:5001/proxy?session=abc&siteKey=x&__herrin_media=id"))
        assertTrue(PlaybackFormatRetry.needsInitialMimeProbe("https://example.test/file?other=1&__herrin_media=id"))
        assertTrue(PlaybackFormatRetry.needsInitialMimeProbe("http://127.0.0.1:5001/proxy?session=abc&siteKey=x"))
    }

    @Test fun aNewProofMayRenewAnExpiredUrlButMayNotChangeEpisodeLineSiteOrEdition() {
        fun film(site: String, version: String, uri: String) = SpiderFilmAuthority(site,"runtime",uri).sign(
            Film("source", "Original", "", "电影", "", "", 0,spiderVodId = "one",
                playbackEpisodes = listOf(PlaybackEpisode(1,version,listOf(PlaybackLine("line","main",uri))))))
        val original = film("a","cut","first")
        val fresh = film("a","cut","second")
        assertTrue(sameSpiderSelection(original,fresh,1,"line"))
        assertFalse(sameSpiderSelection(original,fresh,2,"line"))
        assertFalse(sameSpiderSelection(original,fresh,1,"other"))
        assertFalse(sameSpiderSelection(original,film("b","cut","second"),1,"line"))
        assertFalse(sameSpiderSelection(original,film("a","other","second"),1,"line"))
    }
}
