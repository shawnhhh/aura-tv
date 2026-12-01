package tv.herrin.app

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class PersonalProjectionSyncTest {
    @Test fun confirmedWorksUnifyAcrossConnectionsButConflictingCorrectionsStaySeparate() {
        fun row(id: String, folder: String, tmdb: Int) = JSONObject().put("id", id).put("name", "$id.mkv")
            .put("title", "影视").put("folder", folder).put("type", "tv").put("season", 1).put("episode", 1)
            .put("work_key", "named").put("tmdb", tmdb)
        val result = PersonalMediaProjection.Accumulator().apply {
            add(listOf(row("a", "nas", 91), row("b", "webdav", 91)))
            add(listOf(row("c", "webdav", 92)))
        }.browseFilms()
        assertEquals(2, result.size)
        assertEquals(setOf("personal-file:a", "personal-file:b"), result.single { it.indexedTmdbKey == "tmdb-tv-91" }
            .playbackEpisodes.single().lines.map(PlaybackLine::id).toSet())
    }

    @Test fun folderEvidenceGroupsSeparateSeasonDirectoriesAndKeepsPartiallyMatchedWorkTogether() {
        val first = PersonalStoragePolicy.parse("01.mkv", "影视/无职转生第一季合集")
        val second = PersonalStoragePolicy.parse("01.mkv", "影视/无职转生第二季高清")
        assertEquals("无职转生", first.title)
        assertEquals(1, first.season)
        assertEquals(2, second.season)
        assertEquals(first.workKey("tv"), second.workKey("tv"))
        fun row(id: String, name: PersonalStoragePolicy.Name) = JSONObject().put("id", id).put("name", "01.mkv")
            .put("folder", "shared").put("type", "tv").put("title", name.title)
            .put("season", name.season).put("episode", name.episode).put("work_key", name.workKey("tv"))
        val result = PersonalMediaProjection.Accumulator().apply {
            add(listOf(row("one", first)))
            add(listOf(row("two", second).put("tmdb", 10).put("poster", "https://image.tmdb.org/t/p/w500/test.jpg")))
        }.browseFilms().single()
        assertEquals(listOf("S1E1", "S2E1"), result.playbackEpisodes.map(PlaybackEpisode::title))
        assertNotNull(result.artworkUrl)
        val shelves = HerrinMyLibrary.shelves(emptyList(), emptyList(), listOf(result), emptySet())
        assertEquals(listOf("剧集"), shelves.map { it.title })
        assertEquals("流浪地球2", PersonalStoragePolicy.parse("流🌊浪🌍地球2.mkv", "MOV").title)
        assertEquals("沙丘第二部", PersonalStoragePolicy.parse("video.mkv", "影视资源/欧美电影/2024/沙丘第二部/4K杜比视界").title)
        assertEquals(1, PersonalStoragePolicy.parse("[Group] 01 [1080P].mkv",
            "影视/[字幕组] Mushoku Tensei S02").episode)
    }
    @Test fun animatedMovieAndSeriesWithSameTmdbNumberCannotBecomeVersionsOfOneWork() {
        fun row(id: String, type: String) = JSONObject().put("id",id).put("name","$id.mkv")
            .put("title",id).put("tmdb",42).put("type","anime")
            .put("metadata",JSONObject().put("identityType",type).toString())
        val films = PersonalMediaProjection.films(listOf(row("film","movie"),row("series","tv")))
        assertEquals(2, films.size)
        assertEquals(setOf("personal-index:film","personal-index:series"),films.map { it.id }.toSet())
        assertTrue(films.all { it.playbackEpisodes.single().lines.size == 1 })
    }
    @Test fun versionsShareOneFilmButKeepEveryOriginalFileIdAndEpisode() {
        fun row(id: String, episode: Int) = JSONObject().put("id", id).put("name", "$id.mkv")
            .put("title", "Example").put("tmdb", 42).put("type", "tv").put("season", 2).put("episode", episode)
        val film = PersonalMediaProjection.films(listOf(row("file-a",1),row("file-b",1),row("file-c",2))).single()
        assertEquals(2, film.playbackEpisodes.size)
        assertEquals(setOf("personal-file:file-a", "personal-file:file-b"), film.playbackEpisodes.first().lines.map { it.id }.toSet())
        assertEquals("personal-index:file-c", film.playbackEpisodes.last().lines.single().uri)
        assertEquals(2, PersonalMediaProjection.films(listOf(row("a",1),row("b",1).put("season",3))).size)
    }
    @Test fun unrecognizedFilesAreNeverMergedBySimilarFilename() {
        val rows = listOf("a","b").map { JSONObject().put("id",it).put("name","Unknown").put("title","Unknown").put("type","video") }
        assertEquals(2,PersonalMediaProjection.films(rows).size)
    }
    @Test fun onlyDueFoldersNeedNetworkAndOfflineClockChangesCannotStrandSync() {
        assertTrue(PersonalSyncPolicy.due(0,100))
        assertFalse(PersonalSyncPolicy.due(100,101))
        assertTrue(PersonalSyncPolicy.due(100,100 + PersonalSyncPolicy.INTERVAL_MS))
        assertTrue(PersonalSyncPolicy.due(100,99))
    }
    @Test fun parentAndSeasonCanIdentifyBareEpisodeFilesWithoutRenaming() {
        val claim = PersonalStoragePolicy.parse("S02E03.1080p.mkv", "Shows/Example Show (2024)/Season 2")
        assertEquals("Example Show",claim.title)
        assertEquals(2024,claim.year)
        assertEquals(2,claim.season)
        assertEquals(3,claim.episode)
    }
    @Test fun pagedProjectionMergesVersionsAcrossBoundariesAndRetainsDifferentSeasons() {
        fun row(id: String, season: Int, episode: Int) = JSONObject().put("id",id).put("name","$id.mkv")
            .put("title","Example").put("type","tv").put("tmdb",42).put("season",season).put("episode",episode)
        val pages = listOf(listOf(row("a",1,1),row("b",2,1)),listOf(row("c",1,1),row("d",1,2)))
        val projection = PersonalMediaProjection.Accumulator()
        pages.forEach(projection::add)
        val films = projection.films()
        assertEquals(2,films.size)
        val seasonOne = films.single { it.id == "personal-index:a" }
        assertEquals(listOf(1,2),seasonOne.playbackEpisodes.map { it.number })
        assertEquals(listOf("personal-file:a","personal-file:c"),seasonOne.playbackEpisodes.first().lines.map { it.id })
        assertEquals("personal-index:d",seasonOne.playbackEpisodes.last().lines.single().uri)
        assertEquals("personal-index:b",films.single { it.id != seasonOne.id }.id)
    }
}
