package tv.herrin.app

import org.junit.Assert.*
import org.junit.Test

class StablePersonalPlaylistTest {
    private fun offer(id: String, season: Int? = 2, episode: Int? = 3) = HerrinSourceMovie("personal:connection",
        HerrinSourceType.NAS, Film(id, "Fixture", "file-$id", "剧集", "2026", "", 1),
        "tv", season = season, episode = episode)
    private fun build(items: List<HerrinSourceMovie>, signature: String = "old") =
        HerrinPersonalPlaylistBuilder.createStable(items) {
            PlaybackResult.Ready(PlaybackMedia("https://example.invalid/${it.film.id}?signature=$signature"))
        }
    @Test fun all445IndexedEpisodesPreserveTheirOwnFileAndSeason() {
        val rows = (0 until 445).map { offer("item-$it", it / 20 + 1, it % 20 + 1) }
        val list = HerrinPersonalPlaylistBuilder.createStable(rows) {
            PlaybackResult.Ready(PlaybackMedia("personal-index:" + it.film.id))
        }
        assertEquals(445, list.episodes.size)
        assertEquals(rows.map { "personal-index:" + it.film.id }.toSet(), list.mediaByLine.values.map { it.uri }.toSet())
        assertEquals(445, list.episodes.map { it.number }.distinct().size)
    }

    @Test fun stableFileRouteSurvivesReorderingAndTemporaryUrlChanges() {
        val a = offer("a"); val b = offer("b")
        val first = build(listOf(a,b))
        val second = build(listOf(b,a), "new")
        val route = first.mediaByLine.entries.single { it.value.uri.contains("/a?") }.key
        assertTrue(second.mediaByLine.getValue(route).uri.contains("/a?"))
        assertEquals(first.mediaByLine.keys, second.mediaByLine.keys)
        assertFalse(route.contains("signature"))
        assertEquals("S2E3", second.episodes.single().title)
    }
    @Test fun unmarkedTvFilesNeverBecomeFabricatedSeasonOneEpisodeOneOrOneMergedEpisode() {
        val playlist = build(listOf(offer("a", null, null), offer("b", null, null)))
        assertEquals(2, playlist.episodes.size)
        assertEquals(listOf("版本 1", "版本 2"), playlist.episodes.map { it.title })
        assertEquals(setOf("a", "b"), playlist.mediaByLine.values.map {
            it.uri.substringBefore('?').substringAfterLast('/')
        }.toSet())
        assertTrue(playlist.episodes.all { it.lines.size == 1 })
        assertNull(SeasonEpisodes.fromFilm(Film("fixture", "Fixture", "", "剧集", "2026", "", 1,
            playbackEpisodes = playlist.episodes), allowSingleSeason = true))
    }
    @Test fun sameLineLabelsAcrossDifferentFilesDoNotDeduplicateRealVersions() {
        val playlist = build(listOf(offer("a"), offer("b")))
        assertEquals(2, playlist.episodes.single().lines.size)
        assertEquals(1, playlist.episodes.single().lines.map { it.title }.distinct().size)
        assertEquals(2, playlist.episodes.single().lines.map { it.id }.distinct().size)
    }

    @Test fun explicitSpecialsKeepSeasonZeroAndDistinctVersionRoutes() {
        val playlist = HerrinPersonalPlaylistBuilder.createStable(
            listOf(offer("a", 0, 2).copy(resolutionClaim = 2160), offer("b", 0, 2))) {
            PlaybackResult.Ready(PlaybackMedia("personal-index:${it.film.id}"))
        }
        val episode = playlist.episodes.single()
        assertEquals("S0E2", episode.title)
        assertEquals(listOf("版本 1 · 4K", "版本 2"), episode.lines.map { it.title })
        assertEquals(2, playlist.mediaByLine.size)
        assertTrue(episode.lines.none { it.title.contains("file-") })
        assertEquals(0, SeasonEpisodes.explicitEpisode(episode.title, allowSpecials = true)?.first)
    }
}
