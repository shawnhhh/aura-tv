package tv.herrin.app

import androidx.media3.common.MimeTypes
import androidx.media3.exoplayer.mediacodec.MediaCodecInfo
import androidx.media3.exoplayer.mediacodec.MediaCodecSelector
import fi.iki.elonen.NanoHTTPD
import org.junit.Assert.*
import org.junit.Test
import tv.herrin.app.nativeplayback.NativeFongMiHls
import tv.herrin.app.nativeplayback.NativeFongMiProxy
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URI
import java.nio.charset.StandardCharsets
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.GZIPOutputStream

/**
 * Unit tests for Batch 10-12 Vidda C1 real-device root-cause fixes (v0.4.80-alpha):
 * - Batch 10: FLAC routed to bundled FFmpeg audio renderer instead of 32 KiB Android 9 OMX FLAC codec
 * - Batch 11: NanoHTTPD.Response HLS unpacking/rewriting, gzipped octet-stream HLS, and illegal-char URL escaping
 * - Batch 12: Bilingual/multi-season/bracketed TV title matching without relaxing movie/spinoff strictness
 */
class HerrinBatch10To12FixesTest {

    @androidx.annotation.OptIn(markerClass = [androidx.media3.common.util.UnstableApi::class])
    @Test fun sessionDecodersRoutesFlacToSoftwareFfmpegWhilePreservingOtherPlatformCodecs() {
        // Avoid initializing Android MediaCodecInfo/Build on the host JVM.
        val fakeCodecs = emptyList<MediaCodecInfo>()
        val platformCalls = AtomicInteger()
        val fakePlatform = MediaCodecSelector { _, _, _ ->
            platformCalls.incrementAndGet()
            fakeCodecs
        }
        val decoders = SessionDecoders(
            session = "batch10-test",
            platform = fakePlatform,
            preferSoftwareAudio = { mime -> mime == MimeTypes.AUDIO_FLAC }
        )
        // Clear-text FLAC bypasses platform OMX so Media3 falls through to FfmpegAudioRenderer
        assertTrue(decoders.getDecoderInfos(MimeTypes.AUDIO_FLAC, false, false).isEmpty())
        assertEquals(0, platformCalls.get())
        // DRM/tunneling FLAC still respects platform selector
        assertEquals(fakeCodecs, decoders.getDecoderInfos(MimeTypes.AUDIO_FLAC, true, false))
        assertEquals(1, platformCalls.get())
        // Non-FLAC audio and video continue using platform hardware/system decoders
        assertEquals(fakeCodecs, decoders.getDecoderInfos(MimeTypes.AUDIO_AAC, false, false))
        assertEquals(fakeCodecs, decoders.getDecoderInfos(MimeTypes.VIDEO_H264, false, false))
        assertEquals(3, platformCalls.get())
    }

    @Test fun tclPassthroughPolicyOnlyAppliesToEac3() {
        assertTrue(needsTclPcm("TCL", "", MimeTypes.AUDIO_E_AC3))
        assertTrue(needsTclPcm("OEM", "tcl", MimeTypes.AUDIO_E_AC3_JOC))
        assertFalse(needsTclPcm("Hisense", "VIDAA", MimeTypes.AUDIO_E_AC3))
        assertFalse(needsTclPcm("TCL", "TCL", MimeTypes.AUDIO_AAC))
    }

    @Test fun cancelledSearchArmsOnlyOneHardDeadline() {
        assertTrue(SpiderSearchRun.CANCEL_GRACE_MS in 1_000L..4_000L)
        val run = SpiderSearchRun()
        assertTrue(run.begin())
        run.cancelQueued()
        assertTrue(run.armDeadline())
        assertFalse(run.armDeadline())
        assertFalse(run.done())
        run.finish()
        assertTrue(run.done())
        val queued = SpiderSearchRun()
        queued.cancelQueued()
        assertFalse(queued.armDeadline())
    }

    @Test fun interruptedRenewalDoesNotCrashOrReuseAStaleVod() = kotlinx.coroutines.runBlocking {
        var reported = false
        assertNull(refreshedVod("vod", { reported = it.workerLost }) {
            throw SourceCandidateFailure(SourceSearchStage.SEARCH, SourceSearchOutcome.ERROR, true)
        })
        assertTrue(reported)
        try {
            refreshedVod("vod", { fail() }) { throw kotlinx.coroutines.CancellationException() }
            fail("Cancellation must propagate")
        } catch (_: kotlinx.coroutines.CancellationException) {}
    }

    @Test fun partialAliasFailureCannotBecomeAnEmptyCacheHit() {
        assertThrows(SourceCandidateFailure::class.java) { requireCompleteNegativeSearch(false, true) }
        requireCompleteNegativeSearch(true, true)
        requireCompleteNegativeSearch(false, false)
    }

    @Test fun personalFocusKeepsTheRightBackdropAcrossIndexUpdates() {
        fun item(id: String) = Film(id, id, "", "", "", "", R.drawable.photofilm_orbit)
        val old = item("personal-index:old")
        val next = item("personal-index:next")
        val enriched = next.copy(backdropUrl = "https://fixture.test/b.jpg")
        assertSame(next, libraryHero(next.id, next, listOf(old), old, old))
        assertSame(enriched, libraryHero(next.id, next, listOf(old, enriched), null, old))
        assertSame(old, libraryHero(old.id, next, listOf(old, enriched), enriched, enriched))
    }

    @Test fun symbolicHlsCallbacksUseTheLiveSiteForKeysAndSegments() {
        val alias = "http://127.0.0.1:-1/proxy?do=jar&siteKey=approved&part="
        val manifest = "#EXTM3U\n#EXT-X-KEY:METHOD=AES-128,URI=\""+alias+"key\"\n#EXTINF:6,\n"+alias+"1\n"
        NativeFongMiProxy("approved", { params ->
            arrayOf(200, "video/mp2t", ByteArrayInputStream(params.getValue("part").toByteArray()))
        }, null).use { proxy ->
            val text = requireNotNull(NativeFongMiHls.rewrite(manifest, "approved", proxy))
            assertFalse(text.contains(":-1"))
            val lines = text.lines()
            val key = lines[1].substringAfter("URI=\"").substringBefore('"')
            assertEquals("key", URI.create(key).toURL().readText())
            assertEquals("1", URI.create(lines[3]).toURL().readText())
            for (invalid in listOf(alias.replace("approved", "foreign"), alias + "k&session=old",
                    alias.replace("proxy?", "private?"), alias + "k&__herrin_media=other")) {
                assertNull(NativeFongMiHls.rewrite("#EXTM3U\n"+invalid, "approved", proxy))
            }
        }
    }

    @Test fun seasonWithMissingEpisodeBeatsAnotherUnseasonedLine() {
        fun ep(id: Int, label: String) = PlaybackEpisode(id, label, listOf(PlaybackLine("a", "高清", "fixture")))
        val previous = DetailPlaybackSelection.route(listOf(ep(1, "S03E04")), 1, "a")
        val route = DetailPlaybackSelection.select(listOf(ep(2, "第4集"), ep(3, "S03E01")), previous)
        assertEquals(3, route?.episode?.number)
    }

    @Test fun nanoHttpdResponseHlsIsUnpackedRewrittenAndEscapedForMedia3OkHttp() {
        val playlist = "#EXTM3U\n" +
            "#EXT-X-TARGETDURATION:6\n" +
            "#EXTINF:6.0,\n" +
            "http://127.0.0.1:9978/proxy?do=jar&siteKey=approved&seg=1&header={\"User-Agent\":\"TV\"}\n" +
            "#EXTINF:6.0,\n" +
            "https://cdn.example.com/path with spaces/seg[1].ts?k=a|b&h={\"x\":\"1\"}\n" +
            "#EXT-X-ENDLIST\n"
        val segHits = AtomicInteger()
        NativeFongMiProxy("approved", { params ->
            if ("1" == params["seg"]) {
                segHits.incrementAndGet()
                arrayOf(200, "video/mp2t", ByteArrayInputStream(byteArrayOf(0x47, 1, 2)))
            } else {
                val raw = NanoHTTPD.newFixedLengthResponse(
                    NanoHTTPD.Response.Status.OK,
                    "text/plain",
                    playlist
                )
                arrayOf<Any>(raw)
            }
        }, null).use { proxy ->
            val conn = (URI.create(proxy.siteUrl()).toURL().openConnection() as HttpURLConnection).apply {
                connectTimeout = 3000; readTimeout = 3000
            }
            try {
                assertEquals(200, conn.responseCode)
                assertTrue(
                    "Expected normalized HLS MIME, got ${conn.contentType}",
                    conn.contentType.orEmpty().contains("mpegurl", ignoreCase = true)
                )
                val body = conn.inputStream.readBytes().toString(StandardCharsets.UTF_8)
                assertTrue(body.startsWith("#EXTM3U"))
                assertFalse("Stale 9978 loopback URL must be rewritten", body.contains(":9978/"))
                val lines = body.lines().filter { it.startsWith("http://") || it.startsWith("https://") }
                assertEquals(2, lines.size)
                assertTrue(lines[0].startsWith(proxy.baseUrl()))
                assertEquals(
                    "https://cdn.example.com/path%20with%20spaces/seg%5B1%5D.ts?k=a%7Cb&h=%7B%22x%22:%221%22%7D",
                    lines[1]
                )
                // Verify both rewritten segment URLs are strictly RFC-3986 valid URIs
                URI(lines[0])
                URI(lines[1])
                // Verify rewritten local segment actually streams through the live session
                val segConn = (URI.create(lines[0]).toURL().openConnection() as HttpURLConnection).apply {
                    connectTimeout = 3000; readTimeout = 3000
                }
                try {
                    assertEquals(200, segConn.responseCode)
                    assertArrayEquals(byteArrayOf(0x47, 1, 2), segConn.inputStream.readBytes())
                } finally { segConn.disconnect() }
                assertEquals(1, segHits.get())
            } finally { conn.disconnect() }
        }
    }

    @Test fun gzippedOctetStreamHlsRewritesAndCrossSiteIllegalCharsStillReject() {
        val manifest = "#EXTM3U\n#EXTINF:4.0,\nhttps://cdn.example.com/clip 1.ts?sig=a|b\n#EXT-X-ENDLIST\n"
        val gz = ByteArrayOutputStream().apply {
            GZIPOutputStream(this).use { it.write(manifest.toByteArray(StandardCharsets.UTF_8)) }
        }.toByteArray()
        NativeFongMiProxy("approved", {
            arrayOf(200, "application/octet-stream", ByteArrayInputStream(gz), mapOf("Content-Encoding" to "gzip"))
        }, null).use { proxy ->
            val conn = (URI.create(proxy.siteUrl()).toURL().openConnection() as HttpURLConnection).apply {
                connectTimeout = 3000; readTimeout = 3000
            }
            try {
                assertEquals(200, conn.responseCode)
                val body = conn.inputStream.readBytes().toString(StandardCharsets.UTF_8)
                assertTrue(body.contains("https://cdn.example.com/clip%201.ts?sig=a%7Cb"))
            } finally { conn.disconnect() }

            // Cross-site loopback with unencoded JSON header must STILL be rejected
            val bad = "#EXTM3U\nhttp://127.0.0.1:9978/proxy?do=jar&siteKey=foreign&header={\"k\":\"v\"}\n"
            assertNull(NativeFongMiHls.rewrite(bad, "approved", proxy))
        }
    }

    @Test fun bilingualMultiSeasonAndBracketedTvTitlesMatchWhileBlockingSpinoffs() {
        val breakingBad = HerrinFilmIdentity(1396, "tv", listOf("绝命毒师", "Breaking Bad"), 2008)
        fun tvHit(title: String, year: String = "2008", type: String = "tv") =
            HerrinSourceMovie(
                "site", HerrinSourceType.TVBOX_SPIDER,
                Film("bb-$title", title, "", "美剧", year, "", R.drawable.photofilm_orbit, spiderVodId = "v1"),
                type
            )

        assertEquals(SourceRelevance.CONFIRMED, HerrinSourceRelevance.classify(breakingBad, tvHit("绝命毒师 Breaking Bad")))
        assertEquals(SourceRelevance.CONFIRMED, HerrinSourceRelevance.classify(breakingBad, tvHit("绝命毒师 / Breaking Bad", year = "2013")))
        assertEquals(SourceRelevance.CONFIRMED, HerrinSourceRelevance.classify(breakingBad, tvHit("绝命毒师(Breaking Bad) [4K/HDR]")))
        assertEquals(SourceRelevance.CONFIRMED, HerrinSourceRelevance.classify(breakingBad, tvHit("绝命毒师 第一季-第五季 (2008-2013)", year = "2013")))
        assertEquals(SourceRelevance.CONFIRMED, HerrinSourceRelevance.classify(breakingBad, tvHit("绝命毒师(美剧) S01-S05 英语中字", year = "2013")))
        assertEquals(SourceRelevance.CONFIRMED, HerrinSourceRelevance.classify(breakingBad, tvHit("绝命毒师 [全5季] 【夸克4K原盘】", year = "2012", type = "")))
        assertEquals(SourceRelevance.CONFIRMED, HerrinSourceRelevance.classify(breakingBad, tvHit("绝命毒师", year = "2013")))

        val remake = tvHit("绝命毒师", year = "2013")
        assertEquals(SourceRelevance.POSSIBLE, HerrinSourceRelevance.classify(breakingBad,
            remake.copy(film = remake.film.copy(tmdbTvId = 99999))))
        // Spinoffs and unrelated sequels must NOT become CONFIRMED
        assertNotEquals(SourceRelevance.CONFIRMED, HerrinSourceRelevance.classify(breakingBad, tvHit("绝命毒师 El Camino", year = "2019")))
        assertNotEquals(SourceRelevance.CONFIRMED, HerrinSourceRelevance.classify(breakingBad, tvHit("续命之徒：绝命毒师电影", year = "2019", type = "movie")))

        assertNotEquals(SourceRelevance.CONFIRMED, HerrinSourceRelevance.classify(breakingBad, tvHit("绝命毒师 / El Camino")))
        assertNotEquals(SourceRelevance.CONFIRMED, HerrinSourceRelevance.classify(breakingBad, tvHit("绝命毒师(外传 S02)")))

        // The Last of Us multi-season & bilingual variants
        val tlou = HerrinFilmIdentity(100088, "tv", listOf("最后生还者", "The Last of Us"), 2023)
        assertEquals(SourceRelevance.CONFIRMED, HerrinSourceRelevance.classify(tlou, tvHit("最后生还者 第一季 The Last of Us S01", year = "2023")))
        assertEquals(SourceRelevance.CONFIRMED, HerrinSourceRelevance.classify(tlou, tvHit("最后生还者(美剧) 全2季 [4K/杜比视界]", year = "2025")))

        // Existing movie strictness remains intact
        val movieTarget = HerrinFilmIdentity(1, "movie", listOf("奥德赛", "The Odyssey"), 2026)
        fun movieHit(title: String, year: String = "2026") =
            HerrinSourceMovie(
                "site", HerrinSourceType.TVBOX_SPIDER,
                Film("m-$title", title, "", "电影", year, "", R.drawable.photofilm_orbit, spiderVodId = "v2"),
                "movie"
            )
        assertEquals(SourceRelevance.POSSIBLE, HerrinSourceRelevance.classify(movieTarget, movieHit("奥德赛：归来")))
        assertEquals(SourceRelevance.POSSIBLE, HerrinSourceRelevance.classify(movieTarget, movieHit("奥德赛", year = "1997")))
        assertEquals(SourceRelevance.CONFIRMED, HerrinSourceRelevance.classify(movieTarget, movieHit("奥德赛 The Odyssey [4K/HDR]")))
    }
}
