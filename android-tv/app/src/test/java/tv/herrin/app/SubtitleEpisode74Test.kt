package tv.herrin.app

import java.io.ByteArrayOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import org.junit.Assert.*
import org.junit.Test

class SubtitleEpisode74Test {
    private fun sub(name: String, filename: String = "record.srt") = OnlineSubtitleCandidate(
        name, name, "zh", "srt", "https://example.org/$filename", "fixture")
    private fun film(label: String, episodeLabel: String?, source: String = "tmdb-tv-58") =
        Film(source, "长标题".repeat(13),"Short title","剧集","2026","",1,9,
            playbackEpisodes = listOf(PlaybackEpisode(24,"第24集",listOf(
                PlaybackLine("a", "线路 A", "local", episodeTitle = "S01E03"),
                PlaybackLine("b", label, "local", episodeTitle = episodeLabel)))))
    private fun select(show: Film, line: String = "b") = PlaybackMedia("https://example.org/a.mp4")
        .withSubtitleIdentity(show,24,line,"cat",null,"diagnostic")

    @Test fun selectedLineCoordinatesWinOverItemOrderAndVersionNumbers() {
        val show = film("第二季","第4集")
        val b = select(show)
        assertEquals(2,b.subtitleSeason)
        assertEquals(4,b.subtitleEpisode)
        assertEquals("第2季 第4集",SubtitleEpisode.suffix(b.displayTitle,b.subtitleSeason,b.subtitleEpisode))
        assertEquals(3,select(show,"a").subtitleEpisode)
        assertEquals(1,select(show,"a").subtitleSeason)
        val movie = select(film("第2季","S02E04","tmdb-movie-58"))
        assertFalse(movie.subtitleEpisodeUnresolved)
        assertTrue(select(film("第二季","S01E04")).subtitleEpisodeUnresolved)
        assertTrue(select(film("第二季","S02E04-E05")).subtitleEpisodeUnresolved)
        assertNull(movie.subtitleSeason)
        assertNull(movie.subtitleEpisode)
        assertEquals("",SubtitleEpisode.suffix("标题",null,null))
        assertEquals("第4集",SubtitleEpisode.suffix("片名 第二季",2,4))
        assertEquals("",SubtitleEpisode.suffix("片名 S02E04",2,4))
        assertEquals("特别篇 第4集",SubtitleEpisode.suffix("片名",0,4))
        assertEquals(1,select(film("默认","04")).subtitleSeason)
        assertEquals(4,select(film("默认","04")).subtitleEpisode)
        assertEquals(0,select(film("默认","S00E04")).subtitleSeason)
    }

    @Test fun searchRequiresExactSeasonAndEpisodeAndNeverFallsBackToOtherEpisodes() {
        val yes = listOf("星辰.S02E04.1080p","星辰 s2.ep04", "星辰 2x04 字幕", "星辰 第二季 第四集",
            "星辰 第02季第004话", "星辰 第2季04集", "StarsS02E04", "Stars.S02E04-10bit", "Stars Season 2 Episode 4", "星辰 Ｓ０２Ｅ０４").map { sub(it) }
        val no = listOf("星辰 S01E04", "星辰 2x04-06", "星辰 S02E40", "星辰 S2E04E05", "星辰 S02E04-06",
            "星辰 S02E04 S03E04","星辰 2x03", "星辰 04", "星辰 E04", "星辰 第四集",
            "星辰", "星辰 第2季", "星辰 第2季 全集", "星辰 S02E04 1080p S02E05").map { sub(it) }
        val items = no + sub("星辰 S02E04","other.S02E05.srt") + yes
        val result = OnlineSubtitleSearch.rankCandidates(items,2,4)
        assertEquals(yes.map { it.id }.toSet(), result.map { it.id }.toSet())
        assertTrue(result.all { it.selectedEpisode==4 && it.selectedSeason==2 })
        assertTrue(OnlineSubtitleSearch.rankCandidates(no,2,4).isEmpty())
        assertEquals(1,OnlineSubtitleSearch.rankCandidates(listOf(sub("星辰","Stars.S02E04.zh.srt")),2,4).size)
        assertTrue(OnlineSubtitleSearch.rankCandidates(listOf(sub("星辰","sub?tag=S02E04")),2,4).isEmpty())
        assertEquals(items.size,OnlineSubtitleSearch.rankCandidates(items,null,null).size)
    }

    @Test fun bilingualQueriesIncludeEpisodeAndNoTitleOnlySeriesQuery() {
        val queries = OnlineSubtitleSearch.buildQueries("星辰","Stars",2,4)
        assertTrue("星辰 S02E04" in queries)
        assertTrue("Stars S02E04" in queries)
        assertFalse(queries.any { it=="星辰" || it=="Stars" })
        assertEquals(listOf("星辰","Stars"),OnlineSubtitleSearch.buildQueries("星辰","Stars"))
    }

    @Test fun earlyContentFailuresCarryPhaseAndCauseOnly() {
        SpiderPlaybackEvidence.clear()
        try {
            SpiderPlaybackEvidence.workerFailure(SecurityException("sensitive"))
            SpiderPlaybackEvidence.enteringContent()
            SpiderPlaybackEvidence.workerFailure(java.lang.reflect.InvocationTargetException(
                java.net.SocketTimeoutException("sensitive")))
            SpiderPlaybackEvidence.structure("{}")
            SpiderPlaybackEvidence.workerFailure(UnsatisfiedLinkError("sensitive"))
            val report = SpiderPlaybackEvidence.snapshot().toString()
            assertTrue(report.contains("WORKER_PREPARE_SECURITY"))
            assertTrue(report.contains("WORKER_CONTENT_TIMEOUT"))
            assertTrue(report.contains("WORKER_RESOLVE_JNI"))
            assertFalse(report.contains("sensitive"))
        } finally { SpiderPlaybackEvidence.clear() }
    }

    @Test fun noticeUsesOnlyHostTextWhenPluginMessageIsPrivate() {
        val reason = "NATIVE_PROXY_ROUTE_REJECTED (INVALID_PROXY_PATH) private-information"
        val code = PlaybackTermination.sourceCode(reason,"SPIDER_RESOLUTION_REJECTED")
        assertEquals("此来源的本机播放路径暂不支持",PlaybackTermination.notice(code,reason))
        assertEquals("暂时无法播放",PlaybackTermination.notice("OTHER","private-information"))
    }

    @Test fun zipNeverPrefersAnotherEpisodesChineseFileOverRequestedEpisode() {
        fun archive(vararg names: String): ByteArray {
            val out = ByteArrayOutputStream()
            ZipOutputStream(out).use { zip ->
                for (name in names) {
                    zip.putNextEntry(ZipEntry(name))
                    zip.write(name.toByteArray())
                    zip.closeEntry()
                }
            }
            return out.toByteArray()
        }
        val items = archive("Movie.S02E03.简中.ass","Movie.S02E04.en.srt","未标注.srt")
        assertEquals("Movie.S02E04.en.srt",OnlineSubtitleSearch.extractIfZip(items,"srt",2,4)!!.first.decodeToString())
        assertNull(OnlineSubtitleSearch.extractIfZip(items,"srt",2,5))
        assertNull(OnlineSubtitleSearch.extractIfZip(archive("Movie.S01E04.srt"),"srt",2,4))
        assertNotNull(OnlineSubtitleSearch.extractIfZip(archive("zh.srt"),"srt",2,4))
        assertNull(OnlineSubtitleSearch.extractIfZip(archive("first.srt","second.srt"),"srt",2,4))
    }
}
