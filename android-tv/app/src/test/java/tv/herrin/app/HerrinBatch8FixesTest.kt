package tv.herrin.app

import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.audio.AudioSink
import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File
import java.lang.reflect.Proxy
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets
import java.util.UUID

/**
 * Targeted regression tests for Batch 8 real-device fixes (v0.4.72-alpha):
 * 1. SwitchableAudioSink ByteBuffer identity staging (Media3 CODE=1004 FLAC/MKV crash)
 * 2. OnlineSubtitleSearch BOM stripping, HTML error rejection, content format detection, canonical file:/// URI, external track ID parity
 * 3. SpiderSearchAuthority fencing + SpiderSourceSession sequential snapshot refresh semantics
 * 4. WordmarkFrameClock & WordmarkMotion monotonic native-to-Compose handoff invariants
 */
@OptIn(markerClass = [UnstableApi::class])
class HerrinBatch8FixesTest {

    private class StrictDefaultAudioSinkHarness {
        var activeInputBuffer: ByteBuffer? = null
        var callCount = 0
        var failWithWriteErrorOnCall = -1
        val receivedBytes = ByteArrayOutputStream()
        val observedBufferIdentities = mutableListOf<Int>()

        val proxy: AudioSink = Proxy.newProxyInstance(
            AudioSink::class.java.classLoader,
            arrayOf(AudioSink::class.java)
        ) { _, method, args ->
            when (method.name) {
                "handleBuffer" -> {
                    val buffer = args[0] as ByteBuffer
                    // Exact Media3 1.9.4 DefaultAudioSink.handleBuffer line 897 invariant:
                    require(activeInputBuffer == null || buffer === activeInputBuffer) {
                        "DefaultAudioSink identity check failed (CODE=1004)"
                    }
                    observedBufferIdentities += System.identityHashCode(buffer)
                    callCount++
                    activeInputBuffer = buffer
                    if (callCount == failWithWriteErrorOnCall) {
                        throw RuntimeException("simulated recoverable write failure")
                    }
                    val remaining = buffer.remaining()
                    if (remaining > 4) {
                        // Simulate partial AudioTrack drain (consume half, return false)
                        val chunk = ByteArray(remaining / 2)
                        buffer.get(chunk)
                        receivedBytes.write(chunk)
                        false
                    } else {
                        val chunk = ByteArray(remaining)
                        buffer.get(chunk)
                        receivedBytes.write(chunk)
                        activeInputBuffer = null
                        true
                    }
                }
                "flush", "reset", "release" -> {
                    activeInputBuffer = null
                    null
                }
                "supportsFormat" -> true
                "getFormatSupport" -> AudioSink.SINK_FORMAT_SUPPORTED_DIRECTLY
                "isEnded", "hasPendingData" -> false
                else -> when (method.returnType) {
                    java.lang.Boolean.TYPE -> false
                    java.lang.Integer.TYPE -> 0
                    java.lang.Long.TYPE -> 0L
                    java.lang.Float.TYPE -> 0f
                    else -> null
                }
            }
        } as AudioSink
    }

    @Test fun switchableAudioSinkReusesIdenticalStagingBufferAcrossNewMediaCodecWrappers() {
        val harness = StrictDefaultAudioSinkHarness()
        val sink = SwitchableAudioSink(harness.proxy, AudioSpeedController())
        val payload = byteArrayOf(1, 2, 3, 4, 5, 6, 7, 8)

        // First call with wrapper #1: delegate drains 4 bytes and returns false
        val wrapper1 = ByteBuffer.wrap(payload.copyOf()).order(ByteOrder.LITTLE_ENDIAN)
        assertFalse(sink.handleBuffer(wrapper1, 10_000L, 1))
        assertEquals("Caller buffer remains unconsumed until sink accepts full buffer", 0, wrapper1.position())

        // Retry with a BRAND NEW ByteBuffer wrapper #2 (same PTS, replicating MediaCodec.getOutputBuffer)
        val wrapper2 = ByteBuffer.wrap(payload.copyOf()).order(ByteOrder.LITTLE_ENDIAN)
        assertNotSame(wrapper1, wrapper2)
        assertTrue(sink.handleBuffer(wrapper2, 10_000L, 1))
        assertEquals("Caller buffer marked fully consumed on completion", wrapper2.limit(), wrapper2.position())

        assertEquals(2, harness.observedBufferIdentities.size)
        assertEquals(
            "DefaultAudioSink must receive exact same ByteBuffer instance across retries",
            harness.observedBufferIdentities[0],
            harness.observedBufferIdentities[1]
        )
        assertArrayEquals(payload, harness.receivedBytes.toByteArray())
    }

    @Test fun switchableAudioSinkPreservesPendingStagingAcrossExceptionAndClearsOnFlush() {
        val harness = StrictDefaultAudioSinkHarness().apply { failWithWriteErrorOnCall = 1 }
        val sink = SwitchableAudioSink(harness.proxy, AudioSpeedController())
        val payload = byteArrayOf(10, 20, 30, 40)

        // Call 1 throws after DefaultAudioSink latched activeInputBuffer
        val wrapper1 = ByteBuffer.wrap(payload.copyOf())
        assertThrows(RuntimeException::class.java) {
            sink.handleBuffer(wrapper1, 20_000L, 1)
        }
        // Retry with new wrapper #2 still passes the exact same staged ByteBuffer instance
        val wrapper2 = ByteBuffer.wrap(payload.copyOf())
        assertTrue(sink.handleBuffer(wrapper2, 20_000L, 1))
        assertEquals(harness.observedBufferIdentities[0], harness.observedBufferIdentities[1])
        assertArrayEquals(payload, harness.receivedBytes.toByteArray())

        // Partial drain followed by flush() cleanly resets both sink and delegate
        val partialPayload = byteArrayOf(1, 2, 3, 4, 5, 6, 7, 8)
        assertFalse(sink.handleBuffer(ByteBuffer.wrap(partialPayload), 30_000L, 1))
        sink.flush()
        assertNull(harness.activeInputBuffer)
        assertTrue(sink.handleBuffer(ByteBuffer.wrap(byteArrayOf(9, 8, 7, 6)), 40_000L, 1))
    }

    @Test fun onlineSubtitleNormalizesBomRejectsHtmlAndDetectsTrueFormat() {
        val bomSrt = byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte()) +
            "1\n00:00:01,000 --> 00:00:03,000\n你好世界\n".toByteArray(StandardCharsets.UTF_8)
        val stripped = OnlineSubtitleSearch.normalizeToUtf8(bomSrt)
        assertTrue("UTF-8 BOM must be stripped before writing cache file", stripped[0] == '1'.code.toByte())
        assertEquals("srt", OnlineSubtitleSearch.detectContentFormat(stripped, "srt"))

        // Reject HTML error pages & JSON errors masquerading as .srt downloads
        assertNull(OnlineSubtitleSearch.detectContentFormat("<!DOCTYPE html><html><body>404</body></html>".toByteArray(), "srt"))
        assertNull(OnlineSubtitleSearch.detectContentFormat("<html><head><title>Error</title></head></html>".toByteArray(), "ass"))
        assertNull(OnlineSubtitleSearch.detectContentFormat("""{"error":"rate limited"}""".toByteArray(), "srt"))
        assertNull(OnlineSubtitleSearch.detectContentFormat(ByteArray(0), "srt"))

        // Auto-detect real format from content even if URL extension claims .srt
        assertEquals("vtt", OnlineSubtitleSearch.detectContentFormat("WEBVTT\n\n00:00:01.000 --> 00:00:02.000\nHi".toByteArray(), "srt"))
        assertEquals("ass", OnlineSubtitleSearch.detectContentFormat("[Script Info]\nTitle: Demo\nDialogue: 0,0:00:01.00,0:00:02.00,Default,,0,0,0,,Hi".toByteArray(), "srt"))

        // Canonical file:/// URI and deterministic external subtitle track ID matching MediaItemFactory
        val uri = OnlineSubtitleSearch.canonicalFileUri(File("/data/user/0/tv.herrin.app/cache/online-subtitles/demo.srt"))
        assertTrue("Expected canonical file:/// URI, got $uri", uri.startsWith("file:///"))
        assertFalse(uri.startsWith("file:////"))
        val expectedId = "external:" + UUID.nameUUIDFromBytes(uri.toByteArray(StandardCharsets.UTF_8))
        assertEquals(expectedId, HerrinPlaybackAdapter.externalSubtitleTrackId(uri))
    }

    @Test fun spiderSequentialSnapshotRefreshAndSearchAuthorityFencing() {
        val session = SpiderSourceSession()
        // Replicate two concurrent searchOnly workers where Worker 1 triggers beginBrowse:
        // capturing snapshot() *inside* the serialized lock lets Worker 2 proceed cleanly.
        val ticket1 = session.beginBrowse(session.snapshot())
        assertNotNull(ticket1)
        assertTrue(session.publish(ticket1!!, "fixture:site-1:csp_A"))

        val refreshedSnapshot = session.snapshot()
        val ticket2 = session.beginBrowse(refreshedSnapshot)
        assertNotNull("Fresh snapshot after worker 1 must be accepted", ticket2)
        assertTrue(session.publish(ticket2!!, "fixture:site-2:csp_B"))

        // Revocation invalidates prior snapshots cleanly
        val staleBeforeRevoke = session.snapshot()
        session.revoke()
        assertNull("Snapshot captured before revoke must be rejected", session.beginBrowse(staleBeforeRevoke))

        // SpiderSearchAuthority coroutine element carries configuration epoch cleanly
        val authority = SpiderSearchAuthority(configuration = 42L)
        assertEquals(42L, authority[SpiderSearchAuthority]?.configuration)
        assertNotEquals(41L, authority[SpiderSearchAuthority]?.configuration)
    }

    @Test fun wordmarkClockSynchronizesMonotonicallyAcrossNativeSurfaceViewHandoff() {
        assertTrue(WordmarkMotion.FIRST_GLYPHS_MS < WordmarkMotion.HOME_PREPARE_MS)
        assertTrue(WordmarkMotion.HOME_PREPARE_MS < WordmarkMotion.REVEAL_MS)
        assertTrue(WordmarkMotion.REVEAL_MS < WordmarkMotion.BREATH_START_MS)
        assertTrue(WordmarkMotion.BREATH_START_MS < WordmarkMotion.MIN_READY_MS)

        val clock = WordmarkFrameClock(16f)
        // Native SurfaceView advances smoothly on its own render thread to 3720ms
        assertEquals(3720f, clock.synchronize(3720f), 0.01f)
        // Stale or smaller value never rewinds the clock
        assertEquals(3720f, clock.synchronize(3500f), 0.01f)
        // First Compose frame after native handoff establishes baseline without jumping
        assertEquals(3720f, clock.frame(1_000_000_000L, drawable = true), 0.01f)
        // Next vsync (+16ms) advances smoothly from 3720ms -> 3736ms
        assertEquals(3736f, clock.frame(1_016_000_000L, drawable = true), 0.01f)
    }
}
