package tv.herrin.app

import androidx.compose.runtime.snapshots.Snapshot
import okhttp3.OkHttpClient
import okhttp3.Request
import org.junit.Assert.*
import org.junit.Test
import tv.herrin.app.nativeplayback.NativeFongMiProxy
import tv.herrin.app.nativeplayback.NativeFongMiRoute
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.nio.charset.Charset
import java.nio.charset.StandardCharsets
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * Unit tests for Batch 7 real-device fixes (v0.4.71-alpha):
 * - Cloud-drive / TV season relevance matching (Wanougege & Spider hits)
 * - NativeFongMiRoute external Unicode URLs, // URLs, and parse=1 + playUrl prefix
 * - NativeFongMiProxy binary payload safety and transient IOException retry
 * - Duration-adaptive RemoteHoldSeek speed & buffering-resilient duration retention
 * - PlaybackBackGate first-Back prompt & double-Back exit window
 * - OnlineSubtitleSearch query building, Xunlei/SubtitleCat parsing, ZIP + GBK->UTF-8, SSRF guard
 * - SkipIntroDetector MKV EBML chapter parser, IntroDB JSON parser, chapter keywords, fromFilm
 * - FocusIdTracker zero-snapshot-invalidation tracking
 */
class HerrinBatch7FixesTest {

    @Test fun cloudDriveTagsAndWholeSeriesSeasonMatchWanougegeHits() {
        val tvTarget = HerrinFilmIdentity(100088, "tv", listOf("最后生还者", "The Last of Us"), 2023)
        fun tvHit(title: String, year: String = "2023", type: String = "tv") =
            HerrinSourceMovie("wogg", HerrinSourceType.TVBOX_SPIDER,
                Film("wogg-$title", title, "", "剧集", year, "", R.drawable.photofilm_orbit, spiderVodId = "v1"), type)

        // Cloud-drive and quality suffixes stripped cleanly
        assertEquals("最后生还者", ArtworkTitle.searchQuery("最后生还者 【夸克4K原盘】 中英双字"))
        assertEquals(SourceRelevance.CONFIRMED, HerrinSourceRelevance.classify(tvTarget, tvHit("最后生还者 第一季 [4K]")))
        assertEquals(SourceRelevance.CONFIRMED, HerrinSourceRelevance.classify(tvTarget, tvHit("最后生还者 S02", year = "2025")))
        assertEquals(SourceRelevance.CONFIRMED, HerrinSourceRelevance.classify(tvTarget, tvHit("最后生还者 全2季 【夸克】", year = "2025")))
        // Generic cloud bucket type (empty/unknown) should not reject a TV hit
        assertEquals(SourceRelevance.CONFIRMED, HerrinSourceRelevance.classify(tvTarget, tvHit("最后生还者 第一季", type = "")))

        // Movie strictness remains intact: sequels and wrong years never become CONFIRMED
        val movieTarget = HerrinFilmIdentity(1, "movie", listOf("奥德赛", "The Odyssey"), 2026)
        fun movieHit(title: String, year: String = "2026") =
            HerrinSourceMovie("site", HerrinSourceType.TVBOX_SPIDER,
                Film("vod-$title", title, "", "电影", year, "", R.drawable.photofilm_orbit, spiderVodId = "v2"), "movie")
        assertEquals(SourceRelevance.CONFIRMED, HerrinSourceRelevance.classify(movieTarget, movieHit("奥德赛 【夸克网盘】 60帧")))
        assertEquals(SourceRelevance.POSSIBLE, HerrinSourceRelevance.classify(movieTarget, movieHit("奥德赛：归来")))
        assertEquals(SourceRelevance.POSSIBLE, HerrinSourceRelevance.classify(movieTarget, movieHit("奥德赛", year = "1997")))
    }

    @Test fun nativeRouteAcceptsUnicodeQueryProtocolRelativeAndParsePlayUrlWhileBlockingLoopback() {
        val proxy = NativeFongMiProxy("siteA", { arrayOf(200, "text/plain", ByteArrayInputStream(ByteArray(0))) }, null)
        try {
            val unicodeUrl = "https://cdn.example.com/play.m3u8?name=最后生还者[4K]|hdr=1"
            assertEquals(unicodeUrl, NativeFongMiRoute.url(unicodeUrl, "siteA", proxy))

            val protoRel = NativeFongMiRoute.playerContent("""{"url":"//cdn.example.com/live/stream.m3u8","parse":0}""", "siteA", proxy)
            assertNotNull(protoRel)
            assertTrue(protoRel!!.contains("https://cdn.example.com/live/stream.m3u8"))

            val parseWithPlayUrl = NativeFongMiRoute.playerContent(
                """{"url":"opaque-token-123","parse":1,"jx":0,"playUrl":"https://parser.example.com/?url="}""",
                "siteA", proxy
            )
            assertNotNull("parse=1 with external playUrl prefix must pass through for ParseJob", parseWithPlayUrl)

            // Foreign loopback remains strictly blocked
            assertNull(NativeFongMiRoute.url("http://127.0.0.1:9999/secret", "siteA", proxy))
            assertNull(NativeFongMiRoute.url("http://localhost:8080/proxy?a=1", "siteA", proxy))
        } finally {
            proxy.stop()
        }
    }

    @Test fun nativeProxyPreservesBinaryStartingWithBraceAndRetriesTransientIoError() {
        val attempts = AtomicInteger(0)
        // 16-byte AES-128 key whose first byte happens to be '{' (0x7B) followed by non-printable binary bytes
        val binaryAesKey = byteArrayOf(
            0x7B, 0x01, 0x00, 0xFF.toByte(), 0x89.toByte(), 0x12, 0x03, 0x04,
            0xFE.toByte(), 0x7D, 0x00, 0x0A, 0x11, 0x22, 0x33, 0x44
        )
        val proxy = NativeFongMiProxy("pan", {
            if (attempts.incrementAndGet() == 1) throw IOException("transient reset")
            arrayOf(200, "application/octet-stream", ByteArrayInputStream(binaryAesKey))
        }, null)
        try {
            val url = "http://127.0.0.1:${proxy.port()}/proxy?do=key&session=${proxy.sessionToken()}&siteKey=pan"
            val client = OkHttpClient()
            client.newCall(Request.Builder().url(url).build()).execute().use { resp ->
                assertEquals(200, resp.code)
                assertArrayEquals(binaryAesKey, resp.body!!.bytes())
            }
            assertEquals("Transient IOException should retry once", 2, attempts.get())
        } finally {
            proxy.stop()
        }
    }

    @Test fun remoteHoldSeekPreservesShortClipContractAndAcceleratesBrisklyForMovies() {
        // Short clip (72s, PlayerHoldPreviewTest contract): 10s/s during initial 0.55s
        val shortSeek = RemoteHoldSeek()
        assertFalse(shortSeek.down(1, 0, 1_000L, 10_000L, 72_000L, 1_000L))
        assertTrue(shortSeek.down(1, 1, 1_100L, 10_000L, 72_000L, 1_000L))
        assertEquals(14_000L, shortSeek.preview(1_500L)) // 400ms * 10s/s = +4s

        // 2-hour movie: brisk base rate + fast smooth acceleration to >15 min in 4s
        val movieDuration = 7_200_000L
        val movieSeek = RemoteHoldSeek()
        assertFalse(movieSeek.down(1, 0, 1_000L, 60_000L, movieDuration, 1_000L))
        assertTrue(movieSeek.down(1, 1, 1_100L, 60_000L, movieDuration, 1_000L))
        // Even if player transiently reports 0 duration mid-buffer, hold retains movieDuration
        assertFalse(movieSeek.down(1, 2, 1_200L, 60_000L, 0L, 1_000L))
        val afterOneSec = movieSeek.preview(2_100L)!!
        val afterFourSec = movieSeek.preview(5_100L)!!
        assertTrue("Movie hold-seek should move briskly after 1s: $afterOneSec", afterOneSec - 60_000L >= 28_000L)
        assertTrue("Movie hold-seek should cover >12 min in 4s: $afterFourSec", afterFourSec - 60_000L >= 720_000L)
        assertEquals(afterFourSec, movieSeek.up(1, 5_100L, 60_000L, 0L, 1_000L))
    }

    @Test fun playbackBackGateShowsFirstPromptThenExitsOnSecondPressWithinWindow() {
        val gate = PlaybackBackGate()
        var closedTop = 0
        var prompts = 0
        var exits = 0

        gate.press(100L, 1_000L, { closedTop++ }, { prompts++ }, { exits++ })
        assertEquals(1, closedTop)
        assertEquals(1, prompts)
        assertEquals(0, exits)

        // Same physical downTime deduplicated
        gate.press(100L, 1_020L, { closedTop++ }, { prompts++ }, { exits++ })
        assertEquals(1, prompts)
        assertEquals(0, exits)

        // Second press after 2s window expires re-prompts instead of exiting
        gate.press(200L, 3_500L, { closedTop++ }, { prompts++ }, { exits++ })
        assertEquals(2, prompts)
        assertEquals(0, exits)

        // Rapid second press within 2s window exits cleanly
        gate.press(300L, 4_200L, { closedTop++ }, { prompts++ }, { exits++ })
        assertEquals(2, prompts)
        assertEquals(1, exits)
    }

    @Test fun onlineSubtitleSearchParsesProvidersTranscodesGbkUnpacksZipAndBlocksSsrf() {
        val queries = OnlineSubtitleSearch.buildQueries("最后生还者 【4K】", "The Last of Us", season = 1, episode = 3)
        assertTrue(queries.any { it.contains("S01E03") })
        assertTrue(queries.any { it.contains("最后生还者") })

        val xunleiJson = """
            {"data":[
              {"cid":"c1","name":"The.Last.of.Us.S01E03.简体双语.ass","ext":"ass","url":"https://sub.xunlei.com/ok.ass","languages":["zh-cn","en"]},
              {"cid":"c2","name":"The.Last.of.Us.S01E03.简体中文.srt","ext":"srt","url":"https://sub.xunlei.com/zh.srt","languages":["zh-cn"]},
              {"cid":"bad","name":"SSRF","ext":"srt","url":"http://127.0.0.1:8080/internal.srt"},
              {"cid":"bad2","name":"LAN","ext":"srt","url":"http://192.168.1.5/lan.srt"}
            ]}
        """.trimIndent()
        val parsedXunlei = OnlineSubtitleSearch.parseXunleiJson(xunleiJson)
        assertEquals(2, parsedXunlei.size)
        assertEquals("ass", parsedXunlei[0].format)
        assertEquals("zh-en", parsedXunlei[0].language)
        assertEquals("zh", parsedXunlei[1].language)

        val searchHtml = """<a href="/subs/12345/The-Last-of-Us-S01E03.html">The Last of Us S01E03</a>"""
        val pages = OnlineSubtitleSearch.parseSubtitleCatSearchHtml(searchHtml, "https://www.subtitlecat.com")
        assertEquals(1, pages.size)
        assertEquals("https://www.subtitlecat.com/subs/12345/The-Last-of-Us-S01E03.html", pages[0].first)

        val detailHtml = """
            <a href="/subs/12345/show-zh-CN.srt">Chinese</a>
            <a href="/subs/12345/show-fr.srt">French</a>
            <a href="/subs/12345/show-en.vtt">English</a>
        """.trimIndent()
        val catItems = OnlineSubtitleSearch.parseSubtitleCatDetailHtml(detailHtml, "https://www.subtitlecat.com", "Show")
        assertEquals(2, catItems.size)
        assertTrue(catItems.any { it.language == "zh" && it.format == "srt" })
        assertTrue(catItems.any { it.language == "en" && it.format == "vtt" })

        // ZIP extraction + GBK to UTF-8 conversion
        val srtChinese = "1\r\n00:00:01,000 --> 00:00:04,000\r\n你好世界，测试中文字幕显示正常。\r\n"
        val gbkBytes = srtChinese.toByteArray(Charset.forName("GB18030"))
        val zipOut = ByteArrayOutputStream()
        ZipOutputStream(zipOut).use { zos ->
            zos.putNextEntry(ZipEntry("episode.chs.srt"))
            zos.write(gbkBytes)
            zos.closeEntry()
        }
        val extracted = OnlineSubtitleSearch.extractIfZip(zipOut.toByteArray(), "srt")
        assertNotNull(extracted)
        assertEquals("srt", extracted!!.second)
        val utf8Text = String(OnlineSubtitleSearch.normalizeToUtf8(extracted.first), StandardCharsets.UTF_8)
        assertTrue("GBK subtitle must transcode cleanly to UTF-8: $utf8Text", utf8Text.contains("你好世界"))
    }

    @Test fun skipIntroDetectorParsesEbmlChaptersIntroDbAndFilmMetadata() {
        // Chapter keyword checks
        assertTrue(SkipIntroDetector.isIntroChapterName("Opening Credits"))
        assertTrue(SkipIntroDetector.isIntroChapterName("OP"))
        assertTrue(SkipIntroDetector.isIntroChapterName("片头曲"))
        assertFalse(SkipIntroDetector.isIntroChapterName("Previously On (Recap)"))
        assertFalse(SkipIntroDetector.isIntroChapterName("Ending Theme"))
        assertFalse(SkipIntroDetector.isIntroChapterName("片尾曲"))

        // IntroDB JSON parsing
        val seg1 = SkipIntroDetector.parseIntroDbJson("""{"start_sec": 5.5, "end_sec": 92.0}""")
        assertNotNull(seg1)
        assertEquals(5_500L, seg1!!.startMs)
        assertEquals(92_000L, seg1.endMs)
        assertEquals(IntroSegment.Source.COMMUNITY_DB, seg1.source)

        val seg2 = SkipIntroDetector.parseIntroDbJson("""{"intro":{"start_ms":0,"end_ms":88000}}""")
        assertNotNull(seg2)
        assertEquals(88_000L, seg2!!.endMs)
        assertNull("Too-short 2s intro should be rejected", SkipIntroDetector.parseIntroDbJson("""{"start_sec":0,"end_sec":2}"""))

        // Synthetic Matroska EBML Chapters blob: Chapter 1 "Opening" 0s..90s
        fun ebmlUInt(id: Byte, value: Long): ByteArray {
            val out = ByteArrayOutputStream()
            out.write(id.toInt() and 0xFF)
            val bytes = ByteArray(8) { idx -> ((value shr ((7 - idx) * 8)) and 0xFF).toByte() }
            out.write(0x88) // VINT size = 8
            out.write(bytes)
            return out.toByteArray()
        }
        fun ebmlElement(idBytes: ByteArray, payload: ByteArray): ByteArray {
            val out = ByteArrayOutputStream()
            out.write(idBytes)
            assertTrue(payload.size < 127)
            out.write(0x80 or payload.size)
            out.write(payload)
            return out.toByteArray()
        }
        val chapString = ebmlElement(byteArrayOf(0x85.toByte()), "Opening".toByteArray(StandardCharsets.UTF_8))
        val chapDisplay = ebmlElement(byteArrayOf(0x80.toByte()), chapString)
        val timeStart = ebmlUInt(0x91.toByte(), 10_000_000_000L) // 10s in ns
        val timeEnd = ebmlUInt(0x92.toByte(), 95_000_000_000L)   // 95s in ns
        val atomPayload = ByteArrayOutputStream().apply {
            write(timeStart); write(timeEnd); write(chapDisplay)
        }.toByteArray()
        val chapAtom = ebmlElement(byteArrayOf(0xB6.toByte()), atomPayload)
        val edition = ebmlElement(byteArrayOf(0x45, 0xB9.toByte()), chapAtom)
        val chapters = ebmlElement(byteArrayOf(0x10, 0x43, 0xA7.toByte(), 0x70), edition)

        val mkvIntro = SkipIntroDetector.parseEbmlChapters(chapters)
        assertNotNull("Synthetic EBML Chapters must detect Opening segment", mkvIntro)
        assertEquals(10_000L, mkvIntro!!.startMs)
        assertEquals(95_000L, mkvIntro.endMs)
        assertEquals(IntroSegment.Source.CHAPTER, mkvIntro.source)

        // SkipIntroMetadata.fromFilm
        val tvFilm = Film(
            id = "tmdb-tv-100088", title = "最后生还者", subtitle = "The Last of Us",
            category = "剧集", year = "2023", synopsis = "", artwork = 1, episodes = 9,
            tmdbTvId = 100088, imdbId = "tt3581920",
            playbackEpisodes = listOf(PlaybackEpisode(3, "S01E03", listOf(PlaybackLine("l1", "默认", "https://example.com/3.mp4"))))
        )
        val meta = SkipIntroMetadata.fromFilm(tvFilm, 3, "l1")
        assertTrue(meta.isSeries)
        assertEquals(100088, meta.tmdbId)
        assertEquals("tt3581920", meta.imdbId)
        assertEquals(1, meta.season)
        assertEquals(3, meta.episode)
    }

    @Test fun focusIdTrackerUpdatesWithoutComposeSnapshotInvalidation() {
        val tracker = FocusIdTracker("nav-home")
        var focus by tracker
        var snapshotReads = 0
        var snapshotWrites = 0
        val snapshot = Snapshot.takeMutableSnapshot(
            readObserver = { snapshotReads++ },
            writeObserver = { snapshotWrites++ }
        )
        try {
            snapshot.enter {
                assertEquals("nav-home", focus)
                focus = "card-1"
                focus = "card-2"
                assertEquals("card-2", focus)
                assertEquals("card-2", tracker.value)
            }
        } finally {
            snapshot.dispose()
        }
        assertEquals("FocusIdTracker must not register Compose Snapshot reads", 0, snapshotReads)
        assertEquals("FocusIdTracker must not trigger Compose Snapshot writes", 0, snapshotWrites)
    }
}
