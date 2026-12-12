package tv.herrin.app

import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger

class DecemberThreeLibraryTest {
    @Test fun snapshotKeepsTheLastCompletedGenerationWhenNextScanIsInterrupted() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val connection = UUID.randomUUID().toString()
        val index = PersonalMediaIndex(context)
        val id = index.folder(connection, "", "auto")
        fun count() = index.readableDatabase.rawQuery("SELECT COUNT(*) FROM published_media WHERE folder=?", arrayOf(id))
            .use { it.moveToFirst(); it.getInt(0) }
        try {
            val folder = index.folders(connection).single()
            index.record(folder, PersonalRemoteFile("Series/S01E01.mkv", false, 12, "a"), 1)
            assertEquals(0, count())
            assertTrue(index.waitingForFirstSnapshot(id))
            index.finish(id, 1)
            val first = index.folders(connection).single()
            assertTrue(index.publishFolder(first))
            index.state(id, "scanning")
            index.record(first, PersonalRemoteFile("Series/S01E02.mkv", false, 14, "b"), 2)
            assertFalse(index.publishFolder(first))
            assertEquals(1, count())
            index.finish(id, 2)
            assertFalse(index.publishFolder(first))
            assertTrue(index.publishFolder(index.folders(connection).single()))
            assertEquals(1, count())
            assertFalse(index.waitingForFirstSnapshot(id))
        } finally { index.removeFolder(id); index.close() }
    }

    @Test fun numbered1080VersionsFollowTheUniqueSeasonAndKeepEveryRealFile() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val connection = UUID.randomUUID().toString()
        val index = PersonalMediaIndex(context)
        val folderId = index.folder(connection, "", "auto")
        try {
            val folder = index.folders(connection).single()
            val title = "合成作品"
            val work = Film("tmdb-tv-943019", title, "", "剧集", "2026", "受控作品", 1)
            val files = (1..8).flatMap { number ->
                listOf("$title (2026)/1080p/%02d.mp4".format(number),
                    "$title (2026)/Season 01 - 2160p H265/S01E%02d.mkv".format(number))
            } + listOf("无关作品/1080p/01.mp4", "无关作品/1080p/02.mp4")
            index.recordBatch(folder, files.map { PersonalRemoteFile(it, false, 12, "fixture") }, 1)
            val raw = index.media(folderId)
            repeat(raw.length()) { i -> index.matched(raw.getJSONObject(i).getString("id"), work, 943019, "tv") }
            assertEquals(0, index.inferVersionCoordinates(folder)) // An unfinished scan cannot infer uniqueness.
            index.finish(folderId, 1)
            val complete = index.folders(connection).single()
            assertEquals(8, index.inferVersionCoordinates(complete))
            assertEquals(0, index.inferVersionCoordinates(complete))
            val grouped = index.mediaAfter().filter { it.optString("folder") == folderId }
                .partition { it.getString("path").startsWith(title) }
            assertTrue(grouped.second.all { !it.has("season") && !it.has("episode") })
            val projection = PersonalMediaProjection.Accumulator().apply { add(grouped.first) }
            val layout = SeasonEpisodes.fromFilm(projection.browseFilms().single(), allowSingleSeason = true)!!
            assertEquals((1..8).toList(), layout.sections.single().episodes.map { it.number })
            assertTrue(layout.sections.single().episodes.all { it.season == 1 && it.lines.size == 2 })
            assertEquals(16, layout.sections.single().episodes.flatMap { it.lines }.map { it.uri }.toSet().size)
        } finally { index.removeFolder(folderId); index.close() }
    }

    @Test fun multilingualSeasonFoldersMigrateAndGroup520Files(): Unit = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val index = PersonalMediaIndex(context)
        val connection = UUID.randomUUID().toString()
        val folderId = index.folder(connection, "", "auto")
        val folder = index.folders(connection).single()
        fun add(path: String) = index.record(folder, PersonalRemoteFile(path, false, 12, "fixture"), 1)
        fun series(title: String, english: String, count: Int) {
            repeat(count) { offset ->
                val season = offset / 20 + 1
                val episode = offset % 20 + 1
                add("$title/第 $season 季 - 1080p WEB-DL H264 AAC/" +
                    "$english S%02dE%02d - 第 $episode 集 - 1080p WEB-DL H264 AAC.mkv".format(season, episode))
            }
        }
        val projection = {
            var after = ""
            var count = 0
            val data = PersonalMediaProjection.Accumulator()
            while (true) {
                val rows = index.mediaAfter(after)
                if (rows.isEmpty()) break
                val own = rows.filter { it.optString("folder") == folderId }
                count += own.size
                data.add(own)
                after = rows.last().getString("id")
            }
            assertEquals(520, count)
            data.browseFilms()
        }
        try {
            series("恶搞之家 (1999)", "Family Guy", 445)
            series("【德剧】暗黑 三季全 4K SDR", "Dark", 26)
            series("[白莲花度假村][全3季][1080P]", "The White Lotus", 21)
            series("样本短剧", "Short Work", 16)
            series("瑞克和莫蒂 (2026)", "Rick and Morty", 10)
            add("电影/奥德S (2026)/2160p.REMUX.mkv")
            add("电影/另一部测试影片 (2025)/1080P.mkv")
            index.writableDatabase.execSQL("""UPDATE media SET title=name, work_key=NULL, identity_revision=7,
                scrape_next=8640000000000,scrape_code='SCRAPE_NO_MATCH' WHERE folder=?""", arrayOf(folderId))
            assertEquals(520, projection().size)
            assertEquals(200, index.refreshWorkLayout(folder))
            // Resume the committed partial migration with a fresh cursor.
            assertEquals(200, index.refreshWorkLayout(folder))
            assertEquals(120, index.refreshWorkLayout(folder))
            assertEquals(0, index.refreshWorkLayout(folder))
            val works = projection()
            assertEquals(7, works.size)
            val family = works.single { it.title == "恶搞之家" }
            assertEquals(445, family.playbackEpisodes.size)
            assertEquals("1999", family.year)
            assertTrue("Family Guy" in family.indexedSearchNames)
            assertEquals(445, family.playbackEpisodes.flatMap { it.lines }.map { it.uri }.toSet().size)
            assertNotNull(HerrinDetailSearch.identity(family, null)?.personalWorkKey)
            val searches = AtomicInteger()
            val details = AtomicInteger()
            val payload = JSONObject().put("id", 943001).put("name", "恶搞之家").put("original_name", "Family Guy")
                .put("media_type", "tv").put("first_air_date", "1999-01-31").put("overview", "合成元数据")
                .put("poster_path", "/fixture.jpg").put("genre_ids", JSONArray().put(16))
                .put("genres", JSONArray().put(JSONObject().put("id", 16).put("name", "动画")))
            val discovery = HerrinTmdbDiscovery(ArtworkJsonFetcher { url, _ ->
                if (url.contains("/search/multi")) {
                    val query = android.net.Uri.parse(url).getQueryParameter("query").orEmpty()
                    val related = query == "恶搞之家" || query == "Family Guy"
                    if (related) searches.incrementAndGet()
                    JSONObject().put("page", 1).put("total_pages", 1)
                        .put("results", if (related) JSONArray().put(payload) else JSONArray()).toString()
                } else if (url.contains("/tv/943001?")) {
                    details.incrementAndGet()
                    payload.toString()
                } else null
            })
            val scraper = PersonalMetadataScraper(index, discovery, "fixture", { "fixture" }, {})
            while (scraper.page(folder)) Unit
            val resolved = projection().single { it.title == "恶搞之家" }
            assertEquals("tmdb-tv-943001", resolved.indexedTmdbKey)
            assertEquals("动漫", resolved.category)
            assertEquals(445, resolved.playbackEpisodes.size)
            assertTrue(searches.get() in 1..4)
            assertEquals(1, details.get())
            android.util.Log.i("HerrinFixtureAudit",
                "files=520 projected_before=520 projected_after=${works.size} family_files=445 family_searches=${searches.get()} family_details=${details.get()}")
        } finally {
            index.removeFolder(folderId)
            index.close()
        }
    }
}
