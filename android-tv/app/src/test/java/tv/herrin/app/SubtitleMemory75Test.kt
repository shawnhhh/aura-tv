package tv.herrin.app

import org.junit.Assert.*
import org.junit.Test

class SubtitleMemory75Test {
    @Test fun channelSurvivesSignedUrlAndEpisodeButNeverCrossesTitleSiteLineOrAccount() {
        fun media(id: String = "tmdb-tv-22", hit: String = "A", channel: String = "1",
                  account: String = "library1", ep: Int = 1, uri: String = "movie.mp4") =
            PlaybackMedia(uri).withSubtitleIdentity(
                Film(id,"Test Show","","剧集","2026","",1,5,
                    playbackEpisodes = listOf(PlaybackEpisode(ep,"第" + ep + "集",
                        listOf(PlaybackLine(channel,"Default",uri,personalConnection = account))))),
                ep,channel,"catalog",hit,"diagnostic")
        val initial = media()
        assertEquals(initial.subtitleChannel,media(ep=2).subtitleChannel)
        assertEquals(media(channel="personal-file:1").subtitleChannel,
            media(channel="personal-file:2",ep=2).subtitleChannel)
        assertEquals(initial.subtitleScope,media(uri="changed.mp4?rotating=1").subtitleScope)
        assertNotEquals(initial.subtitleScope,media(ep=2).subtitleScope)
        assertEquals(5,setOf(initial.subtitleChannel, media(id="tmdb-tv-21").subtitleChannel,
            media(hit="B").subtitleChannel,media(channel="2").subtitleChannel,
            media(account="library2").subtitleChannel).size)
    }

    @Test fun channelMatchesOnlyThisEpisodeAndChosenServiceAndLanguage() {
        val next = SubtitleRelease("Test Show","","WEB-DL",2026,null,1,2,null,null)
        fun item(title: String, provider: String = "xl", language: String = "zh-en") =
            OnlineSubtitleCandidate("$provider:$title",title,language,"srt","https://example.org/file.srt","fixture")
        val wanted = SubtitleMemory.Online("xl","zh-en","")
        val wrong = listOf(item("Test Show S01E01"),item("Test Show S02E02"),
            item("Test Show S01E02","sc"),item("Test Show S01E02",language="en"),
            item("Test Show S01E02 BluRay"),item("Other S01E02"),item("Test Show S01E02-03"))
        assertNull(wanted.match(next,wrong,null))
        val selected = item("Test Show S01E02 WEB-DL")
        assertEquals(selected,wanted.match(next,wrong + selected,null))
        assertNull(wanted.match(next,wrong,SubtitleKey.digest(wrong.first().id)))
        assertNull(wanted.copy(group = "another").match(next,listOf(selected),null))
        assertNull(wanted.match(next.copy(episode = null,season = null),listOf(item("Test Show")),null))
    }

    @Test fun nativeUsesMetadataRatherThanIndexAndRefusesAmbiguousAlternatives() {
        val wanted = SubtitleMemory.Native("embedded-zh","chs","original")
        val candidates = listOf(1 to wanted.copy(kind = "external-zh"),2 to wanted.copy(identity = "cht",track = "two"),
            3 to wanted.copy(track = "new"))
        assertEquals(3,SubtitleMemory.find(wanted,candidates))
        assertNull(SubtitleMemory.find(wanted,candidates + (4 to wanted.copy(track = "other"))))
        assertEquals(4,SubtitleMemory.find(wanted,candidates + (4 to wanted)))
        assertNull(SubtitleMemory.find(wanted,candidates.take(1)))
    }
}
