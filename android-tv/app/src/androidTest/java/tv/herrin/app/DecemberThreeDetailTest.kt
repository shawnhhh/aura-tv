package tv.herrin.app

import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class DecemberThreeDetailTest {
    @Test fun indexedWorkWithoutTmdbSearchesBothNodesAndReadiesOnlyConfirmedLayouts(): Unit = runBlocking {
        MockWebServer().use { server ->
            server.start()
            val displayed = Film("personal-work", "样本剧集", "", "剧集", "2020", "", R.drawable.photofilm_orbit,
                indexedWorkKey = "synthetic-work", indexedSearchNames = listOf("Fixture Series"))
            val identity = requireNotNull(HerrinDetailSearch.identity(displayed, null))
            assertNull(identity.tmdbId)
            assertNull(HerrinDetailSearch.identity(displayed.copy(title = "1080p 字幕", indexedSearchNames = emptyList()), null))
            val queries = java.util.concurrent.ConcurrentLinkedQueue<String>()
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    val url = requireNotNull(request.requestUrl)
                    queries.add(url.encodedPath)
                    val row = JSONObject().put("vod_name", displayed.title).put("vod_id", "episode-work")
                        .put("vod_year", displayed.year).put("type_name", "电视剧")
                    if (url.queryParameter("ids") != null) {
                        row.put("vod_play_from", "线路A\$\$\$线路B")
                        row.put("vod_play_url", "第1集\$https://fixture.example/one.m3u8\$\$\$第2集\$https://fixture.example/two.m3u8")
                    }
                    return MockResponse().setHeader("Content-Type", "application/json")
                        .setBody(JSONObject().put("list", JSONArray().put(row)).toString())
                }
            }
            val repo = TvBoxVodRepository()
            val nodes = listOf("a", "b").map { key ->
                val site = TvBoxSite("Node $key", false, server.url("/$key").toString(), key = key)
                val source = HerrinTvBoxCmsSource(site, repo, true)
                HerrinSourceDiscovery.Node(key, site.name, source.type,
                    search = { source.searchCandidates(identity) },
                    details = { offer ->
                        (source.details(offer) as? TvBoxVodDetailResult.Ready)?.let { HerrinSourceDiscovery.Detail(it.film) }
                    }, identity = identity)
            }
            var last: HerrinSourceDiscovery.Snapshot? = null
            HerrinSourceDiscovery().search("unmatched-personal", nodes, null, Mutex()) { last = it }
            val result = requireNotNull(last)
            assertEquals(setOf("a", "b"), result.selectableNodeIds)
            assertTrue(result.readyHits.all { it.episodes.isNotEmpty() })
            assertTrue(queries.containsAll(listOf("/a", "/b")))
            assertFalse(result.hasRemaining)
            assertEquals(HerrinDiscoveryCache.work(identity, "root"),
                HerrinDiscoveryCache.work(identity.copy(tmdbId = 99), "root"))
            android.util.Log.i("HerrinFixtureAudit",
                "detail_without_tmdb=true queried_nodes=${queries.toSet().size} ready_nodes=${result.selectableNodeIds.size}")
        }
    }
}
