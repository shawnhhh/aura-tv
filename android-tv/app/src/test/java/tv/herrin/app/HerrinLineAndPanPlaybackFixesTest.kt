package tv.herrin.app

import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.*
import org.junit.Test

/** Regression unit tests for single-row real line names and remote pan redirect probing. */
class HerrinLineAndPanPlaybackFixesTest {
    @Test fun discoveryRouteLabelPrefersRealProviderLineNameWithNumberedFallback() {
        val movie = HerrinSourceMovie(
            "wogg", HerrinSourceType.TVBOX_SPIDER,
            Film("spider-wogg-1", "Sample", "", "电影", "2026", "", 1, spiderVodId = "v1"), "movie"
        )
        val node = HerrinSourceDiscovery.Node("wogg", "玩偶哥哥", HerrinSourceType.TVBOX_SPIDER, { listOf(movie) }, { null })
        val hit = HerrinSourceDiscovery.Hit(
            key = "wogg:v1",
            node = node,
            movie = movie,
            episodes = listOf(
                HerrinSourceDiscovery.EpisodeLayout(
                    1, "正片",
                    listOf(
                        "spider-0" to "优汐智1",
                        "spider-1" to "夸父原2",
                        "spider-2" to "线路",
                        "spider-3" to "   "
                    )
                )
            )
        )
        assertEquals("优汐智1", discoveryRouteLabel(hit, "spider-0", 0))
        assertEquals("夸父原2", discoveryRouteLabel(hit, "spider-1", 1))
        assertEquals("线路 3", discoveryRouteLabel(hit, "spider-2", 2))
        assertEquals("线路 4", discoveryRouteLabel(hit, "spider-3", 3))
        assertEquals("线路 5", discoveryRouteLabel(hit, "missing", 4))
    }

    @Test fun hasDiscoveryVisibleRoutesSuppressesDuplicateLegacyLineRowWhenReady() {
        val movie = HerrinSourceMovie(
            "wogg", HerrinSourceType.TVBOX_SPIDER,
            Film("spider-wogg-1", "Sample", "", "电影", "2026", "", 1, spiderVodId = "v1"), "movie"
        )
        val node = HerrinSourceDiscovery.Node("wogg", "玩偶哥哥", HerrinSourceType.TVBOX_SPIDER, { listOf(movie) }, { null })
        val hit = HerrinSourceDiscovery.Hit(
            key = "wogg:v1",
            node = node,
            movie = movie,
            episodes = listOf(HerrinSourceDiscovery.EpisodeLayout(1, "正片", listOf("spider-0" to "优汐无限1")))
        )
        val pending = HerrinSourceDiscovery.Snapshot(
            "r1", 1, hits = listOf(hit),
            routes = listOf(HerrinSourceDiscovery.Route("wogg", "wogg:v1", "spider-0"))
        )
        assertFalse(hasDiscoveryVisibleRoutes(null, null, null))
        assertFalse(hasDiscoveryVisibleRoutes(pending, "wogg:v1", "wogg"))
        val ready = pending.copy(detailed = setOf("wogg:v1"))
        assertTrue(hasDiscoveryVisibleRoutes(ready, "wogg:v1", "wogg"))
        val personalNode = HerrinSourceDiscovery.Node(
            "wogg", "玩偶哥哥", HerrinSourceType.NAS, { listOf(movie) }, { null },
            bundledPersonalLayout = true
        )
        val personalReady = ready.copy(hits = listOf(hit.copy(node = personalNode)))
        assertFalse(hasDiscoveryVisibleRoutes(personalReady, "wogg:v1", "wogg"))
    }

    @Test fun remoteRedirectPreservesRefererWhileStrippingOriginBoundCredentials() = runBlocking {
        val originalHeaders = mapOf(
            "Referer" to "https://pan.quark.cn/",
            "Cookie" to "secret=1",
            "Authorization" to "Bearer secret",
            "User-Agent" to "HerrinTest"
        )
        val remoteRedirected = HerrinRemoteMediaProbe.redirectHeaders(originalHeaders, personal = false)
        assertEquals("https://pan.quark.cn/", remoteRedirected["Referer"])
        assertEquals("HerrinTest", remoteRedirected["User-Agent"])
        assertNull(remoteRedirected["Cookie"])
        assertNull(remoteRedirected["Authorization"])

        val personalRedirected = HerrinRemoteMediaProbe.redirectHeaders(originalHeaders, personal = true)
        assertNull(personalRedirected["Referer"])
        assertNull(personalRedirected["Cookie"])
        assertNull(personalRedirected["Authorization"])
        assertEquals("HerrinTest", personalRedirected["User-Agent"])

        MockWebServer().use { server ->
            server.enqueue(
                MockResponse().setResponseCode(206)
                    .setHeader("Content-Type", "video/mp4")
                    .setHeader("Content-Range", "bytes 0-15/4096")
                    .setBody("0123456789ABCDEF")
            )
            server.start()
            val probe = HerrinRemoteMediaProbe.forSelectedPlayback(
                authorizeLocal = { true },
                evidence = { _, _ -> }
            )
            val (result, prepared) = probe.prepareRemote(
                PlaybackMedia(server.url("/edge/stream.mp4").toString(), originalHeaders)
            )
            assertEquals(HerrinRemoteMediaProbe.Result.MEDIA, result)
            assertNotNull(prepared)
            assertEquals("https://pan.quark.cn/", prepared!!.headers["Referer"])
        }
    }
}
