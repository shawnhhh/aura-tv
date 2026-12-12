package tv.herrin.app

import org.junit.Assert.*
import org.junit.Test

/** Focused Batch 1-4 regressions: 3003 MIME probe, B2 snapshot, SVIP ranking, cache TTL, speed controller, personal version merge, TMDB merge, and HTTP pairing grace. */
class HerrinBatchP0FixesTest {
    @Test fun mediaProbePrefixDetectsBinaryContainersAndRejectsHtmlOrJson() {
        val mp4 = byteArrayOf(0, 0, 0, 24, 'f'.code.toByte(), 't'.code.toByte(), 'y'.code.toByte(), 'p'.code.toByte())
        assertEquals(PlaybackFormatRetry.MP4, MediaProbePrefix.detectMime(mp4, mp4.size))

        val mkv = byteArrayOf(0x1a, 0x45, 0xdf.toByte(), 0xa3.toByte(), 0x9f.toByte(), 0x42, 0x86.toByte(), 0x81.toByte())
        assertEquals(PlaybackFormatRetry.MKV, MediaProbePrefix.detectMime(mkv, mkv.size))

        val ts = ByteArray(189).also { it[0] = 0x47; it[188] = 0x47 }
        assertEquals(PlaybackFormatRetry.TS, MediaProbePrefix.detectMime(ts, ts.size))

        val bomHls = "\uFEFF  #EXTM3U\n#EXTINF:4,\nseg.ts\n".toByteArray(Charsets.UTF_8)
        assertEquals(PlaybackFormatRetry.HLS, MediaProbePrefix.detectMime(bomHls, bomHls.size))

        val dash = "<?xml version=\"1.0\"?><MPD type=\"static\"></MPD>".toByteArray(Charsets.UTF_8)
        assertEquals(PlaybackFormatRetry.DASH, MediaProbePrefix.detectMime(dash, dash.size))

        val html = "<!doctype html><html>error</html>".toByteArray(Charsets.UTF_8)
        assertNull(MediaProbePrefix.detectMime(html, html.size))

        val json = "{\"code\":500}".toByteArray(Charsets.UTF_8)
        assertNull(MediaProbePrefix.detectMime(json, json.size))

        assertEquals(PlaybackFormatRetry.MKV, PlaybackFormatRetry.declaredMime("video/x-matroska"))
        assertEquals(PlaybackFormatRetry.TS, PlaybackFormatRetry.declaredMime("m2ts"))
        assertEquals(PlaybackFormatRetry.WEBM, PlaybackFormatRetry.declaredMime("webm"))
        assertEquals(PlaybackFormatRetry.FLV, PlaybackFormatRetry.declaredMime("flv"))
    }

    @Test fun playbackAttemptSnapshotIsolatesExplicitCoordinateAndCacheKeepsBrackets() {
        val node = HerrinSourceDiscovery.Node("n1", "Line", HerrinSourceType.TVBOX_SPIDER, { emptyList() }, { null })
        val movie = HerrinSourceMovie("n1", HerrinSourceType.TVBOX_SPIDER,
            Film("f1", "Sample", "", "剧集", "2026", "", 0), "tv")
        val layout = listOf(HerrinSourceDiscovery.EpisodeLayout(
            number = 3,
            title = "第3集 [HDR]",
            lines = listOf("spider-1" to "原画|备用"),
            lineEpisodeTitles = mapOf("spider-1" to "S01E03")
        ))
        val hit = HerrinSourceDiscovery.Hit("k1", node, movie, episodes = layout, restored = false)
        val detailed = Film("f1", "Sample", "", "剧集", "2026", "", 0, playbackEpisodes = listOf(
            PlaybackEpisode(5, "重排第3集", listOf(PlaybackLine("spider-1", "原画|备用", "https://media.example/3.m3u8", episodeTitle = "S01E03")))
        ))
        val snapshot = PlaybackAttemptSnapshot("attempt-1", "f1", "n1", "k1", "spider-1", 3)
        val matched = snapshot.resolveEpisode(hit, detailed)
        assertNotNull(matched)
        assertEquals(5, matched!!.number)

        val mismatched = PlaybackAttemptSnapshot("attempt-2", "f1", "n1", "k1", "spider-1", 99)
        assertNull(mismatched.resolveEpisode(hit, detailed))

        assertEquals("第3集 [HDR]", HerrinDiscoveryCache.episodeLabel("第3集 [HDR]", 3))
        assertEquals("S01E03 | 1080P", HerrinDiscoveryCache.episodeLabel("S01E03 | 1080P", 3))
        assertEquals("原画|备用", HerrinDiscoveryCache.lineLabel("原画|备用"))
    }

    @Test fun spiderVodCodecPrefersSvip4kAndRejectsForeignCookieFallback() {
        val ranked = SpiderVodCodec.player(
            """{"parse":0,"url":["720P 标清","https://cdn.example/720.m3u8","SVIP 4K 原画","https://cdn.example/4k.m3u8"]}""",
            allowHttp = false
        ) as PlaybackResult.Ready
        assertEquals("https://cdn.example/4k.m3u8", ranked.media.uri)
        assertEquals(listOf("https://cdn.example/720.m3u8"), ranked.media.alternateUris)

        val withCookie = SpiderVodCodec.player(
            """{"parse":0,"header":{"Cookie":"sid=secret","Referer":"https://app.example"},"url":["4K","https://a.example/4k.mp4","1080P","https://b.example/1080.mp4"]}""",
            allowHttp = false
        ) as PlaybackResult.Ready
        assertEquals("https://a.example/4k.mp4", withCookie.media.uri)
        assertTrue(withCookie.media.alternateUris.isEmpty())

        val refererOnly = SpiderVodCodec.player(
            """{"parse":0,"header":{"Referer":"https://app.example"},"url":["720P","https://a.example/720.mp4","4K 原画","https://b.example/4k.mp4"]}""",
            allowHttp = false
        ) as PlaybackResult.Ready
        assertEquals("https://b.example/4k.mp4", refererOnly.media.uri)
        assertEquals(listOf("https://a.example/720.mp4"), refererOnly.media.alternateUris)
    }

    @Test fun playbackResolutionCacheHonors90sTtlLruEvictionAndSiteInvalidation() {
        var now = 1_000L
        val cache = PlaybackResolutionCache(maxEntries = 2, ttlMs = 90_000L, clock = { now })
        val k1 = PlaybackResolutionCache.Key("https://root", "siteA", "vod1", 1, "spider-1", 1L, "tok1")
        val k2 = PlaybackResolutionCache.Key("https://root", "siteB", "vod2", 1, "spider-1", 1L, "tok1")
        val k3 = PlaybackResolutionCache.Key("https://root", "siteA", "vod3", 1, "spider-1", 1L, "tok1")
        cache.put(k1, PlaybackMedia("https://cdn.example/1.m3u8"))
        cache.put(k2, PlaybackMedia("https://cdn.example/2.m3u8"))
        assertNotNull(cache.get(k1))
        cache.put(k3, PlaybackMedia("https://cdn.example/3.m3u8"))
        assertNull(cache.get(k2)) // LRU evicted k2 after k1 was touched
        assertNotNull(cache.get(k1))
        now += 90_001L
        assertNull(cache.get(k1)) // Expired after 90s TTL
        cache.put(k3, PlaybackMedia("https://cdn.example/3.m3u8"))
        cache.invalidateBySite("siteA")
        assertEquals(0, cache.size())
    }

    @Test fun audioSpeedControllerTracksPassthroughPolicyAndOutputModeReset() {
        val controller = AudioSpeedController()
        assertTrue(controller.isPassthroughAllowed())
        assertEquals("UNKNOWN", controller.outputMode())
        controller.setAllowPassthrough(false)
        assertFalse(controller.isPassthroughAllowed())
        controller.setAllowPassthrough(true)
        assertTrue(controller.isPassthroughAllowed())
        controller.resetOutputMode()
        assertEquals("UNKNOWN", controller.outputMode())
    }

    @Test fun personalFilenameAndMetadataEnrichmentPreserveMultiQualityWorkAndRoutes() {
        val v4k = PersonalFilename.numberedVersion("root/末路兼职 4K/01.mkv")
        val v1080 = PersonalFilename.numberedVersion("root/末路兼职 1080P/01.mkv")
        assertNotNull(v4k)
        assertNotNull(v1080)
        assertEquals("末路兼职", PersonalFilename.versionWorkTitle(v4k!!.workFolder.substringAfterLast('/')))
        assertEquals("末路兼职", PersonalFilename.versionWorkTitle(v1080!!.workFolder.substringAfterLast('/')))

        val route = listOf(PlaybackEpisode(1, "第 1 集", listOf(PlaybackLine("l1", "4K", "https://media.example/1.mkv"))))
        val sparse = Film("tmdb-42", "Fallback", "第1集", "未知", "", "", 0, playbackEpisodes = route, spiderVodId = "vod-42")
        val official = Film("tmdb-42", "Official Title", "Official Sub", "剧集", "2026", "Full synopsis", 0,
            genres = listOf("剧情"), ratingValue = 8.4, ratingProvider = "TMDB", metadataSource = "TMDB", tmdbTvId = 42)
        val merged = FilmMetadataEnrichment.mergeOfficialDetails(sparse, official)
        assertEquals("Official Title", merged.title)
        assertEquals("Official Sub", merged.subtitle)
        assertEquals("剧集", merged.category)
        assertEquals("2026", merged.year)
        assertEquals(listOf("剧情"), merged.genres)
        assertEquals(8.4, merged.ratingValue!!, 0.01)
        assertEquals(42, merged.tmdbTvId)
        assertEquals(route, merged.playbackEpisodes)
        assertEquals("vod-42", merged.spiderVodId)
    }

    @Test fun configPairingSessionAllows15sPostConfirmClaimGraceThenExpires() {
        var now = 1_000L
        val session = ConfigPairingSession { now }
        assertTrue(session.request(session.pairing))
        now += 175_000L
        session.confirm()
        // Advance past the original 180s idle deadline, within 15s confirmation grace.
        now += 10_000L
        val token = session.claim(session.pairing)
        assertNotNull(token)
        assertTrue(session.authorized(token!!))

        var expiredClock = 1_000L
        val expiredSession = ConfigPairingSession { expiredClock }
        assertTrue(expiredSession.request(expiredSession.pairing))
        expiredClock += 175_000L
        expiredSession.confirm()
        expiredClock += 16_000L
        assertNull(expiredSession.claim(expiredSession.pairing))
    }
}
