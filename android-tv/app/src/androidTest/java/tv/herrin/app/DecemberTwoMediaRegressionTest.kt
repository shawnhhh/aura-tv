package tv.herrin.app

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import tv.herrin.app.spiderdialog.AuthorizationPrompt

class DecemberTwoMediaRegressionTest {
    @Test fun removesAudioLayoutsAndSubtitleFoldersFromReleaseTitles() {
        val odyssey = PersonalStoragePolicy.parse("The.Odyssey.2026.DTS-HD.MA.5.1.2160p.mkv", "电影/内嵌")
        assertEquals("The Odyssey", odyssey.title)
        assertEquals(2026, odyssey.year)
        val parsed = PersonalStoragePolicy.parse("09.mkv", "动画/Family Guy/Season 10/内嵌")
        assertEquals("Family Guy", parsed.title)
        assertEquals(10, parsed.season)
        assertEquals(9, parsed.episode)
    }

    @Test fun presentsProviderInstructionsWithoutRepeatingPluginNotes() {
        assertEquals("请使用百度网盘扫码授权",
            AuthorizationPrompt.instruction("https://passport.baidu.com/qr?private=1", "扫描二维码（新DNS）"))
        assertEquals("请扫描二维码授权", AuthorizationPrompt.instruction("https://example.org/qr", "请扫码后按下确认"))
    }

    @Test fun oneIndexedWorkRetainsBothRealSeasonsAndConnectionNodes() {
        fun row(id: String, connection: String, season: Int, episode: Int) = JSONObject()
            .put("id", id).put("folder", connection).put("connection", connection)
            .put("work_key", "family guy").put("tmdb", 1434).put("type", "anime")
            .put("metadata", JSONObject().put("identityType", "tv").toString())
            .put("season", season).put("episode", episode).put("title", "恶搞之家").put("name", "$id.mkv")
        val film = PersonalMediaProjection.Accumulator().apply {
            add(listOf(row("s10e09", "one", 10, 9)))
            add(listOf(row("s22e02", "one", 22, 2), row("copy", "two", 22, 2)))
        }.browseFilms().single()
        assertEquals("tmdb-tv-1434", film.indexedTmdbKey)
        assertEquals("动漫", film.category)
        val local = PersonalMediaPlaybackEntry.from(film)!!.film
        val snapshot = PersonalMediaPlaybackEntry.snapshot(local, linkedMapOf("one" to "家庭NAS", "two" to "阿里"))!!
        assertEquals(listOf("家庭NAS", "阿里"), snapshot.readyHits.map { it.node.name })
        val layout = SeasonEpisodes.fromFilm(snapshot.readyHits.first().movie.film, allowSingleSeason = true)!!
        assertEquals(listOf(10, 22), layout.sections.map { it.number })
        assertEquals("personal-index:s22e02", layout.find(22, 2)!!.lines.single().uri)
    }
}
