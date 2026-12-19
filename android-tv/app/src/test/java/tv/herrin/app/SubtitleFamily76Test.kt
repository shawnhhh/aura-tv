package tv.herrin.app

import org.junit.Assert.*
import org.junit.Test

class SubtitleFamily76Test {
    private val release = SubtitleRelease("本地片名","","WEB-DL",2025,null,1,7,2700000L,24f)
    private fun item(title: String, language: String = "zh-en", provider: String = "xl") =
        OnlineSubtitleCandidate("$provider:$title",title,language,"ass","https://example.org/sub.ass","fixture")
    private val chosen = item("Foreign.Series.S01E06.WEB-DL.双语")
    private val preference = SubtitleMemory.Online("xl","zh-en","",chosen.family())

    @Test fun matchesOnlyPreviousReleaseWhenProviderHasNoLocalizedTitleOrTmdb() {
        val next = item("Foreign Series S01E07 WEB-DL 双语")
        val basis = SubtitleMatching.evaluate(release,next)
        assertEquals(0,basis.evidence and 3)
        assertFalse(basis.precise)
        assertTrue(preference.family.matches(Regex("[a-f0-9]{64}")))
        assertFalse(preference.value().contains("Foreign"))
        val others = listOf(chosen, item("Wrong Show S01E07 WEB-DL 双语"),item("Foreign Series S02E07 WEB-DL 双语"),
            item(next.title,"en"),item(next.title,provider = "sc"),item(next.title + " S01E08"),item("S01E07"))
        assertNull(preference.match(release,others,null))
        val decision = preference.decide(release,others + next,null)
        assertEquals(SubtitleMemory.Reason.FAMILY,decision.reason)
        assertEquals(1,decision.familyCount)
        assertEquals(next,decision.candidate)
        assertFalse(next.precise)
        assertNull(preference.match(release.copy(file = "BluRay"),listOf(next),null))
        assertNull(preference.match(release,listOf(next.copy(downloadUrl="https://example.org/S01E09.srt")),null))
    }

    @Test fun distinguishesMissingEpisodeFromUnconfirmedGroupAndUnknownLanguage() {
        val next = item("Foreign Series S01E07 WEB-DL 双语")
        assertEquals(SubtitleMemory.Reason.EMPTY,preference.decide(release,listOf(chosen),null).reason)
        assertEquals(SubtitleMemory.Reason.GROUP,preference.copy(group = "other").decide(release,listOf(next),null).reason)
        assertEquals(SubtitleMemory.Reason.LANGUAGE,preference.decide(release,listOf(item(next.title,"und")),null).reason)
        assertEquals(SubtitleMemory.Reason.UNCONFIRMED,preference.copy(family = "").decide(release,listOf(next),null).reason)
        assertEquals(preference.base(),preference.copy(family = "").value())
        assertEquals(SubtitleMemory.Reason.CONFLICT,preference.decide(release.copy(file="BluRay"),listOf(next),null).reason)
    }

    @Test fun genericSeasonTagsAndLanguageAreInsufficientAndDifferentCutsStaySeparate() {
        for (label in listOf("S01E06","[Group] S01E07","S01E07.ass","WEB-DL S01E07 简体","Test Show S01E07-08"))
            assertEquals(label,"",SubtitleEpisode.family(label))
        assertEquals(SubtitleEpisode.family("飞行记录 第1季 第六集 简体"),
            SubtitleEpisode.family("飞行记录 第1季 第七集 简体"))
        assertNotEquals("",SubtitleEpisode.family("飞行记录 第1季 第六集 简体"))
        assertNotEquals(preference.family, item("Foreign.Series.S01E07.Extended.WEB-DL.双语").family())
    }
}
