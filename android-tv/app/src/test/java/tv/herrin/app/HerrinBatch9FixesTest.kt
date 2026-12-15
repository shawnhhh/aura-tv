package tv.herrin.app

import com.fongmi.android.tv.player.VideoBufferProgress
import com.github.catvod.Runtime as CatVodRuntime
import com.github.catvod.utils.Notify
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import org.junit.Assert.*
import org.junit.Test
import tv.herrin.app.nativeplayback.NativeFongMiHls
import tv.herrin.app.nativeplayback.NativeFongMiProxy
import java.io.ByteArrayInputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

class HerrinBatch9FixesTest {

    @Test
    fun catVodNotifyRoutesThroughRuntimeToastSuppression() {
        val captured = mutableListOf<String?>()
        CatVodRuntime.setToast { captured += it }
        try {
            Notify.show("此資源失敗")
            Notify.show("transient" as CharSequence)
            Notify.show(0)
            Notify.show(null, "ctx-msg")
            Notify.show("dur-msg", 1)
            Notify.dismiss()
            Notify.progress(null)
            assertEquals(listOf("此資源失敗", "transient", null, "ctx-msg", "dur-msg"), captured)
        } finally {
            CatVodRuntime.setToast(null)
        }
    }

    @Test
    fun hlsSupportsLargePlaylistsQuirkyHeadersAndBinaryMislabelledStreams() {
        NativeFongMiProxy("siteA", { params ->
            when (params["mode"]) {
                "pngts" -> {
                    val payload = ByteArray(2048).also {
                        it[0] = 0x89.toByte(); it[1] = 'P'.code.toByte(); it[2] = 'N'.code.toByte(); it[3] = 'G'.code.toByte()
                        it[10] = 0x00; it[11] = 0x47
                    }
                    arrayOf(200, "application/vnd.apple.mpegurl", ByteArrayInputStream(payload))
                }
                "bin" -> {
                    val payload = ByteArray(4096) { i -> ((i * 31) and 0xFF).toByte() }.also { it[0] = 0x01; it[1] = 0x02; it[2] = 0x00 }
                    arrayOf(200, "application/x-mpegurl", ByteArrayInputStream(payload))
                }
                "large" -> {
                    val sb = StringBuilder("#EXTM3U\n#EXT-X-VERSION:3\n#EXT-X-TARGETDURATION:4\n")
                    repeat(2200) { i ->
                        sb.append("#EXTINF:4.000,\nhttps://cdn.example.com/path/segment_").append(i)
                            .append(".ts?auth_key=abcdef0123456789abcdef0123456789&token=xyz9876543210\n")
                    }
                    sb.append("#EXT-X-ENDLIST\n")
                    val bytes = sb.toString().toByteArray()
                    assertTrue("Large playlist should exceed old 256 KiB cap", bytes.size > 256 * 1024)
                    arrayOf(200, "application/vnd.apple.mpegurl", ByteArrayInputStream(bytes))
                }
                "noheader" -> {
                    val body = "#EXT-X-VERSION:3\n#EXTINF:4.0,\nhttps://cdn.example.com/a.ts\n#EXT-X-ENDLIST\n"
                    arrayOf(200, "application/vnd.apple.mpegurl", ByteArrayInputStream(body.toByteArray()))
                }
                "commentplain" -> {
                    val body = "# mirror banner\n#EXTM3U\n#EXTINF:4.0,\nhttps://cdn.example.com/b.ts\n#EXT-X-ENDLIST\n"
                    arrayOf(200, "text/plain", ByteArrayInputStream(body.toByteArray()))
                }
                else -> arrayOf(404, "text/plain", ByteArrayInputStream(ByteArray(0)))
            }
        }, null).use { proxy ->
            for (mode in listOf("pngts", "bin", "large", "noheader", "commentplain")) {
                val conn = URL(proxy.siteUrl() + "&mode=" + mode).openConnection() as HttpURLConnection
                try {
                    assertEquals("mode=$mode must succeed with HTTP 200", 200, conn.responseCode)
                    val bytes = conn.inputStream.readBytes()
                    assertTrue("mode=$mode must return non-empty payload", bytes.isNotEmpty())
                    if (mode == "noheader" || mode == "commentplain") {
                        assertTrue(bytes.decodeToString().startsWith("#EXTM3U\n"))
                    }
                } finally {
                    conn.disconnect()
                }
            }
            assertEquals("HLS_HEADER_INVALID", NativeFongMiHls.rejectionCode("PRIVATE"))
            assertNotNull(NativeFongMiHls.normalizeHeader("# comment line\n#EXTM3U\n#EXTINF:4,\nseg.ts"))
        }
    }

    @Test
    fun bufferProgressGrantsSingleBoundedGraceWhenMediaBytesTransfer() {
        val progress = VideoBufferProgress()
        progress.begin(0L)
        assertFalse("Dead stream with 0 bytes must time out at 15s", progress.takeExtension(0L))

        progress.bytesLoaded(16_384L)
        assertFalse("Tiny header trickle below 64 KiB must not extend", progress.takeExtension(0L))

        progress.bytesLoaded(60_000L)
        assertTrue("Active download >= 64 KiB grants one bounded grace interval", progress.takeExtension(0L))
        assertFalse("Grace interval must never repeat infinitely", progress.takeExtension(0L))
    }

    @Test
    fun subtitleFamilyMatchesAcrossEpisodeTitlesAndFiltersWrongShows() {
        val ep2 = "The.Studio.S01E02.The.Oner.1080p.WEB-DL.DDP5.1.H265-NTb.chs.eng.ass"
        val ep5 = "The.Studio.S01E05.The.War.1080p.WEB-DL.DDP5.1.H265-NTb.chs.eng.ass"
        val ep5Extended = "The.Studio.S01E05.The.War.Extended.1080p.WEB-DL.DDP5.1.H265-NTb.chs.eng.ass"
        val otherShow = "Severance.S01E05.Trojans.Horse.1080p.WEB-DL.DDP5.1.H265-NTb.chs.eng.ass"

        assertTrue(SubtitleEpisode.family(ep2).isNotEmpty())
        assertEquals("Same show/release with different episode titles must share family",
            SubtitleEpisode.family(ep2), SubtitleEpisode.family(ep5))
        assertNotEquals("Different cut must stay separate",
            SubtitleEpisode.family(ep2), SubtitleEpisode.family(ep5Extended))
        assertNotEquals("Different show must stay separate",
            SubtitleEpisode.family(ep2), SubtitleEpisode.family(otherShow))

        val release = SubtitleRelease("片厂风云", "The Studio", "The.Studio.S01E05.1080p.WEB-DL.mkv",
            2025, 247767, 1, 5, 2_550_000L, null)
        val right = OnlineSubtitleCandidate("xl:1", ep5, "zh-en", "ass", "https://example.org/a.ass", "迅雷",
            providerDurationMs = 2_552_000L, providerScore = 2.5)
        val wrongDuration = OnlineSubtitleCandidate("xl:2", "The.Studio.S01E05.WEB-DL.srt", "zh", "srt", "https://example.org/b.srt", "迅雷",
            providerDurationMs = 1_200_000L)
        val wrongShow = OnlineSubtitleCandidate("xl:3", otherShow, "zh-en", "ass", "https://example.org/c.ass", "迅雷")

        val ranked = OnlineSubtitleSearch.rankCandidates(listOf(wrongShow, wrongDuration, right), 1, 5, release)
        assertEquals("Wrong same-script show must be filtered out", 2, ranked.size)
        assertEquals(right.id, ranked.first().id)

        // Cross-episode complementary Chinese matching (zh-en -> zh on same provider, never to en/und)
        val pref = SubtitleMemory.Online("xl", "zh-en", "", SubtitleEpisode.family(ep2))
        val zhOnlyEp5 = OnlineSubtitleCandidate("xl:4",
            "The.Studio.S01E05.The.War.1080p.WEB-DL.DDP5.1.H265-NTb.chs.eng.ass",
            "zh", "ass", "https://example.org/d.ass", "迅雷")
        val enOnlyEp5 = zhOnlyEp5.copy(id = "xl:5", language = "en")
        assertEquals(zhOnlyEp5, pref.match(release, listOf(enOnlyEp5, zhOnlyEp5), null))
        assertNull(pref.match(release, listOf(enOnlyEp5), null))

        // User-confirmed alias family (e.g. SubtitleMemory75Test "Test Show" + "Other.Release.S01E01.WEB-DL")
        // must still continue across episodes when family matches, while unrelated shows stay rejected.
        val aliasEp1 = "Other.Release.S01E01.WEB-DL"
        val aliasPref = SubtitleMemory.Online("xl", "zh", "", SubtitleEpisode.family(aliasEp1))
        val aliasRelease = SubtitleRelease("Test Show", "", "", null, null, 1, 2, null, null)
        val aliasEp2 = OnlineSubtitleCandidate("xl:test2", "Other.Release.S01E02.WEB-DL", "zh", "srt",
            "https://example.org/test.srt", "fixture", selectedSeason = 1, selectedEpisode = 2)
        val unrelatedEp2 = OnlineSubtitleCandidate("xl:bad2", "Unrelated.Show.S01E02.WEB-DL", "zh", "srt",
            "https://example.org/bad.srt", "fixture", selectedSeason = 1, selectedEpisode = 2)
        assertEquals(aliasEp2, aliasPref.match(aliasRelease, listOf(unrelatedEp2, aliasEp2), null))
        assertNull(aliasPref.match(aliasRelease, listOf(unrelatedEp2), null))
    }

    @Test
    fun discoverySweepsPrimarySpiderSitesBeforeSecondaryHitPrefetches() = runBlocking {
        val events = CopyOnWriteArrayList<String>()
        val lock = Mutex()
        fun film(site: String, vod: String) = Film(
            "f-$site-$vod", "Demo", "", "剧集", "2025", "", 1,
            spiderVodId = vod,
            spiderOrigin = SpiderFilmOrigin(site, "rt", "proof"),
            playbackEpisodes = listOf(PlaybackEpisode(1, "第1集", listOf(PlaybackLine("l1", "线路1", "https://example.org/$vod.m3u8"))))
        )
        val multiHit = HerrinSourceDiscovery.Node(
            "spider-a", "Site A", HerrinSourceType.TVBOX_SPIDER,
            search = {
                events += "search:a"
                listOf(
                    HerrinSourceMovie("spider-a", HerrinSourceType.TVBOX_SPIDER, film("a", "v1"), "tv"),
                    HerrinSourceMovie("spider-a", HerrinSourceType.TVBOX_SPIDER, film("a", "v2"), "tv"),
                    HerrinSourceMovie("spider-a", HerrinSourceType.TVBOX_SPIDER, film("a", "v3"), "tv")
                )
            },
            details = { offer ->
                events += "detail:${offer.film.spiderVodId}"
                HerrinSourceDiscovery.Detail(offer.film)
            }
        )
        val secondSite = HerrinSourceDiscovery.Node(
            "spider-b", "Site B", HerrinSourceType.TVBOX_SPIDER,
            search = {
                events += "search:b"
                listOf(HerrinSourceMovie("spider-b", HerrinSourceType.TVBOX_SPIDER, film("b", "b1"), "tv"))
            },
            details = { offer ->
                events += "detail:${offer.film.spiderVodId}"
                HerrinSourceDiscovery.Detail(offer.film)
            }
        )
        val discovery = HerrinSourceDiscovery()
        val finalCount = AtomicInteger(0)
        discovery.search("rev1", listOf(multiHit, secondSite), null, lock, spiderConcurrency = 1) { snap ->
            finalCount.set(snap.detailed.size)
        }
        assertEquals("All 4 hits across both sites must still finish detailing", 4, finalCount.get())
        assertTrue("Site B primary search must start before Site A secondary hit v2",
            events.indexOf("search:b") < events.indexOf("detail:v2"))
    }
}
