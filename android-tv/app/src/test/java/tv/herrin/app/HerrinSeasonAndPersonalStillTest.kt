package tv.herrin.app

import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class HerrinSeasonAndPersonalStillTest {

    private fun testNode(id: String = "spider:cheese", name: String = "奶酪") =
        HerrinSourceDiscovery.Node(
            id = id,
            name = name,
            type = HerrinSourceType.TVBOX_SPIDER,
            search = { emptyList() },
            details = { HerrinSourceDiscovery.Detail(it.film) },
            cacheFingerprint = "fp:$id"
        )

    private fun testHit(
        node: HerrinSourceDiscovery.Node,
        vodId: String,
        title: String,
        year: String = "",
        episodeCount: Int = 8,
        lineId: String = "line-0",
        lineLabel: String = "专线",
        episodeTitlePrefix: String = "第",
        episodeTitleSuffix: String = "集",
        explicitEpisodeTitles: List<String>? = null,
        titleSeason: Int? = SeasonEpisodes.extractTitleSeason(title),
        yearHint: Int? = year.toIntOrNull()
    ): HerrinSourceDiscovery.Hit {
        val film = Film(
            id = "spider-$vodId",
            title = title,
            subtitle = "",
            category = "纪录片",
            year = year,
            synopsis = "",
            artwork = 0,
            episodes = episodeCount,
            spiderVodId = vodId
        )
        val movie = HerrinSourceMovie(
            sourceId = node.id,
            sourceType = node.type,
            film = film,
            mediaType = "tv"
        )
        val eps = (1..episodeCount).map { num ->
            val label = explicitEpisodeTitles?.getOrNull(num - 1)
                ?: "$episodeTitlePrefix${"%02d".format(num)}$episodeTitleSuffix"
            HerrinSourceDiscovery.EpisodeLayout(
                number = num,
                title = label,
                lines = listOf(lineId to lineLabel),
                lineEpisodeTitles = mapOf(lineId to label)
            )
        }
        return HerrinSourceDiscovery.Hit(
            key = "${node.id}:$vodId",
            node = node,
            movie = movie,
            episodes = eps,
            relevance = SourceRelevance.CONFIRMED,
            reference = vodId,
            titleSeason = titleSeason,
            yearHint = yearHint
        )
    }

    @Test
    fun documentarySeriesOfferTypeMatchesTvWithoutBreakingSingleDocFilm() {
        val multiEpDoc = Film(
            id = "vod-1",
            title = "克拉克森的农场 第四季",
            subtitle = "",
            category = "纪录片",
            year = "2025",
            synopsis = "",
            artwork = 0,
            episodes = 8
        )
        assertEquals("tv", ArtworkTitle.identify(multiEpDoc).mediaType)
        assertEquals("tv", TvBoxCategories.offerType(multiEpDoc, "tv"))

        val singleEpSeasonDoc = multiEpDoc.copy(episodes = 1, title = "克拉克森的农场 第一季")
        assertEquals("tv", ArtworkTitle.identify(singleEpSeasonDoc).mediaType)
        assertEquals("tv", TvBoxCategories.offerType(singleEpSeasonDoc, "tv"))

        val singleDocFilm = Film(
            id = "vod-2",
            title = "徒手攀岩",
            subtitle = "",
            category = "纪录片",
            year = "2018",
            synopsis = "",
            artwork = 0,
            episodes = 1
        )
        assertNull(ArtworkTitle.identify(singleDocFilm).mediaType)
        assertEquals("movie", TvBoxCategories.offerType(singleDocFilm, "movie"))

        val identity = HerrinFilmIdentity(
            tmdbId = 117648,
            mediaType = "tv",
            names = listOf("克拉克森的农场", "Clarkson's Farm"),
            year = 2021
        )
        val missingCatOffer = HerrinSourceMovie(
            sourceId = "spider:test",
            sourceType = HerrinSourceType.TVBOX_SPIDER,
            film = multiEpDoc.copy(category = "", providerCategoryMissing = true),
            mediaType = "tv"
        )
        val detail = TvBoxCategories.checkedDetail(identity, missingCatOffer, multiEpDoc)
        assertEquals(multiEpDoc.id, detail.film.id)
    }

    @Test
    fun seasonEpisodesSupportsChineseNumeralsVarietyTermsEmbeddedFilenamesAndDefaultSeason() {
        assertEquals(1 to 1, SeasonEpisodes.explicitEpisode("第一季 第01集"))
        assertEquals(3 to 2, SeasonEpisodes.explicitEpisode("第三季第02期"))
        assertEquals(4 to 8, SeasonEpisodes.explicitEpisode("第4季 第8期"))
        assertEquals(3 to 1, SeasonEpisodes.explicitEpisode("Clarksons.Farm.S03E01.2160p.WEB-DL.mkv"))
        assertEquals(2 to 5, SeasonEpisodes.explicitEpisode("克拉克森的农场 第二季第05集 4K"))
        // Negative cases stay null
        assertNull(SeasonEpisodes.explicitEpisode("第2季可能第5集"))
        assertNull(SeasonEpisodes.explicitEpisode("S02E0abc"))
        assertNull(SeasonEpisodes.explicitEpisode("第0季第1集"))
        assertNull(SeasonEpisodes.explicitEpisode("Clarksons.Farm.S01-S04.2160p"))
        assertNull(SeasonEpisodes.explicitEpisode("S01E01-S01E08"))

        // Title season extraction
        assertEquals(4, SeasonEpisodes.extractTitleSeason("克拉克森的农场 第四季 [4K]"))
        assertEquals(3, SeasonEpisodes.extractTitleSeason("克拉克森的农场第3季 2024"))
        assertEquals(2, SeasonEpisodes.extractTitleSeason("克拉克森的农场第二季 全8集"))
        assertEquals(3, SeasonEpisodes.extractTitleSeason("Clarkson's Farm Season 3"))
        assertNull(SeasonEpisodes.extractTitleSeason("克拉克森的农场 全4季"))
        assertNull(SeasonEpisodes.extractTitleSeason("克拉克森的农场 第1-4季"))
        assertNull(SeasonEpisodes.extractTitleSeason("克拉克森的农场"))
        assertTrue(SeasonEpisodes.isMultiSeasonTitle("克拉克森的农场 全4季"))
        assertFalse(SeasonEpisodes.isMultiSeasonTitle("克拉克森的农场 第四季"))

        // defaultSeason maps plain episode labels to real season without mutating source numbers
        val line = PlaybackLine("line-0", "专线", "https://legal.example.test/s4e1.m3u8")
        val film = Film(
            id = "vod-s4",
            title = "克拉克森的农场 第四季",
            subtitle = "",
            category = "纪录片",
            year = "2025",
            synopsis = "",
            artwork = 0,
            playbackEpisodes = listOf(
                PlaybackEpisode(1, "第01集", listOf(line)),
                PlaybackEpisode(2, "第02期", listOf(line))
            )
        )
        val layout = SeasonEpisodes.fromFilm(film, allowSingleSeason = true, defaultSeason = 4)
        assertNotNull(layout)
        assertEquals(listOf(4), layout!!.sections.map { it.number })
        assertEquals(listOf(1, 2), layout.sections.single().episodes.map { it.number })
        assertEquals(
            PlaybackRequest("vod-s4", 2, "line-0"),
            SeasonPlayback.target(film, layout.find(4, 2)!!, line)
        )
    }

    @Test
    fun nodeSeasonProjectionGroupsPerSeasonHitsInAscendingOrderAndInfersPremiereSeasonOne() {
        val node = testNode()
        val hitS4 = testHit(node, "v4", "克拉克森的农场 第四季", year = "2025", episodeCount = 8)
        val hitS3 = testHit(node, "v3", "克拉克森的农场 第三季", year = "2024", episodeCount = 8)
        val hitS2 = testHit(node, "v2", "克拉克森的农场 第二季", year = "2023", episodeCount = 8)
        val hitS1Bare = testHit(node, "v1", "克拉克森的农场", year = "2021", episodeCount = 8, titleSeason = null)
        // Provider returned newest first (S4, S3, S2, S1)
        val hits = listOf(hitS4, hitS3, hitS2, hitS1Bare)

        val preferred = NodeSeasonProjection.preferredInitialHit(hits, isMovie = false, targetPremiereYear = 2021)
        assertEquals(hitS1Bare.key, preferred?.key)

        val plan = NodeSeasonProjection.build(hits, hitS3.key, isMovie = false, targetPremiereYear = 2021)
        assertTrue(plan.hasMultiHitSeasons)
        assertEquals(listOf(1, 2, 3, 4), plan.tabs.map { it.season })
        assertEquals(listOf("第1季", "第2季", "第3季", "第4季"), plan.tabs.map { it.label })
        assertEquals(3, plan.activeHitSeason)
        assertEquals(1, plan.hitSeasons[hitS1Bare.key])
        assertEquals(4, plan.hitSeasons[hitS4.key])

        // Duplicate route labels are disambiguated only for non-movie hits with explicit season
        assertEquals("专线", NodeSeasonProjection.routeLabel(hitS3, "line-0", 0, duplicateLabelCount = 1, hitSeason = 3))
        assertEquals("第3季 · 专线", NodeSeasonProjection.routeLabel(hitS3, "line-0", 0, duplicateLabelCount = 2, hitSeason = 3))
        assertEquals("专线", NodeSeasonProjection.routeLabel(hitS3, "line-0", 0, duplicateLabelCount = 2, hitSeason = 3, isMovie = true))
        assertEquals("专线", NodeSeasonProjection.routeLabel(hitS1Bare, "line-0", 1, duplicateLabelCount = 2, hitSeason = null))
    }

    @Test
    fun personalMediaProjectionSetsTmdbTvIdForAnimeAndTmdbDetailRestoresTmdbTvId() = runBlocking {
        val row = JSONObject()
            .put("id", "personal-1")
            .put("connection", "webdav-1")
            .put("folder", "/Anime/FamilyGuy")
            .put("path", "/Anime/FamilyGuy/S01E01.mkv")
            .put("name", "Family.Guy.S01E01.1080P.mkv")
            .put("type", "anime")
            .put("title", "恶搞之家")
            .put("year", "1999")
            .put("synopsis", "overview")
            .put("season", 1)
            .put("episode", 1)
            .put("tmdb", 1434)
            .put("poster", "https://image.tmdb.org/t/p/w500/p.jpg")
            .put("metadata", JSONObject().put("backdrop", "https://image.tmdb.org/t/p/w1280/b.jpg").toString())

        val projected = PersonalMediaProjection.films(listOf(row))
        assertEquals(1, projected.size)
        assertEquals("tmdb-tv-1434", projected.single().indexedTmdbKey)
        assertEquals(1434, projected.single().tmdbTvId)

        val stub = Film(
            id = "tmdb-tv-60948",
            title = "十二猴子",
            subtitle = "",
            category = "剧集",
            year = "2015",
            synopsis = "",
            artwork = 0,
            metadataSource = null,
            tmdbTvId = null
        )
        val discovery = HerrinTmdbDiscovery(fetcher = ArtworkJsonFetcher { _, _ ->
            """{"id":60948,"name":"十二猴子","overview":"Time travel","poster_path":"/p.jpg","backdrop_path":"/b.jpg","credits":{"cast":[],"crew":[]}}"""
        })
        val enriched = discovery.detail(stub, "test-token")
        assertNotNull(enriched)
        assertEquals("TMDB", enriched!!.metadataSource)
        assertEquals(60948, enriched.tmdbTvId)
    }

    @Test
    fun playbackProgressReportPolicyPreservesPausedSeekOnDisposeWithoutSavingErrorsOrUnreadyStreams() {
        assertEquals(
            12_000L,
            PlaybackProgressReportPolicy.positionToReport(
                hasError = false,
                playbackState = androidx.media3.common.Player.STATE_BUFFERING,
                everReady = true,
                rawPositionMs = 12_000L,
                durationMs = 18_000L,
                allowBufferingAfterReady = true
            )
        )
        assertNull(
            PlaybackProgressReportPolicy.positionToReport(
                hasError = false,
                playbackState = androidx.media3.common.Player.STATE_BUFFERING,
                everReady = true,
                rawPositionMs = 12_000L,
                durationMs = 18_000L,
                allowBufferingAfterReady = false
            )
        )
        assertNull(
            PlaybackProgressReportPolicy.positionToReport(
                hasError = false,
                playbackState = androidx.media3.common.Player.STATE_BUFFERING,
                everReady = false,
                rawPositionMs = 12_000L,
                durationMs = 18_000L,
                allowBufferingAfterReady = true
            )
        )
        assertNull(
            PlaybackProgressReportPolicy.positionToReport(
                hasError = true,
                playbackState = androidx.media3.common.Player.STATE_BUFFERING,
                everReady = true,
                rawPositionMs = 12_000L,
                durationMs = 18_000L,
                allowBufferingAfterReady = true
            )
        )
        assertNull(
            PlaybackProgressReportPolicy.positionToReport(
                hasError = false,
                playbackState = androidx.media3.common.Player.STATE_BUFFERING,
                everReady = true,
                rawPositionMs = 12_000L,
                durationMs = 0L,
                allowBufferingAfterReady = true
            )
        )
        assertEquals(
            18_000L,
            PlaybackProgressReportPolicy.positionToReport(
                hasError = false,
                playbackState = androidx.media3.common.Player.STATE_READY,
                everReady = true,
                rawPositionMs = 20_000L,
                durationMs = 18_000L,
                allowBufferingAfterReady = false
            )
        )
    }
}
