package tv.herrin.app

import org.junit.Assert.*
import org.junit.Test

class Subtitle73Test {
    private val media = SubtitleRelease("月球","Moon","Moon.2009.S02E04.Extended.WEB-DL.x265-ORBIT",2009,
        173,2,4,5400000L,23.976f)
    private fun sub(s: String, lang: String = "zh-en") =
        OnlineSubtitleCandidate(s,s,lang,"srt","https://example.org/fixture.srt","fixture")

    @Test fun identityAndEditionOutrankWrongPopularBilingualResults() {
        val wrong = sub("月球 2009 S01E04 BluRay theatrical 25fps 中英双语")
        val titleOnly = sub("Moon 双语")
        val correct = sub("Moon 2009 S02E04 WEB-DL x265-ORBIT Extended 23.976fps 01:30:00 tmdb-173","zh")
        val sorted = OnlineSubtitleSearch.rankCandidates(listOf(wrong,titleOnly,correct),2,4,media)
        assertTrue(sorted[0].precise)
        assertEquals(correct.title,sorted.first().title)
        assertEquals("Exclude other seasons and ambiguous releases before ranking",1,sorted.size)
        assertFalse(SubtitleMatching.evaluate(media,titleOnly).precise)
        assertFalse(SubtitleMatching.evaluate(media,wrong).precise)
        assertTrue(SubtitleMatching.evaluate(media,correct).score > SubtitleMatching.evaluate(media,wrong).score)
        assertFalse(SubtitleMatching.evaluate(media.copy(durationMs=4800000),correct).precise)
        assertFalse(SubtitleMatching.evaluate(media.copy(tmdb=123),correct).precise)
        assertFalse(SubtitleMatching.evaluate(media.copy(file="Moon.Directors.Cut.BluRay"),correct).precise)
    }
    @Test fun offsetsUseMediaTimeAndKeysDoNotCrossFilmsOrEditions() {
        assertEquals(19_500_000L,SubtitleKey.positionUs(20000,500))
        assertEquals(20_100_000L,SubtitleKey.positionUs(20000,-100))
        assertNotEquals(SubtitleKey.digest("a","bc"),SubtitleKey.digest("ab","c"))
        val film = Film("work","title","","电影","2020","",1)
        val video = PlaybackMedia("https://example.org/film.mp4")
        fun key(f: Film, e: Int, l: String) = video.withSubtitleIdentity(f,e,l,"source","node","test").subtitleScope
        val base = key(film,1,"a")
        assertNotEquals(base,key(film.copy(id="other"),1,"a"))
        assertNotEquals(base,key(film,2,"a"))
        assertNotEquals(base,key(film,1,"b"))
        assertNotEquals(SubtitleKey.digest(base,"s1"),SubtitleKey.digest(base,"s2"))
    }
}
