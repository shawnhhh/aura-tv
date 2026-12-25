package tv.herrin.app

import kotlinx.coroutines.runBlocking
import okhttp3.Request
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.net.InetAddress
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import java.util.zip.GZIPOutputStream

class HerrinPerfAndP1FixesTest {

    @Test fun preferIpv4DnsOrdersV4AheadOfV6AndPreservesV6Fallback() {
        val v6a = InetAddress.getByName("2400:52e0:1a01::907:1")
        val v4a = InetAddress.getByName("169.150.249.164")
        val v6b = InetAddress.getByName("2400:52e0:1a01::999:1")
        val v4b = InetAddress.getByName("169.150.249.165")

        val mixed = PosterHttpTransport.PreferIpv4Dns.order(listOf(v6a, v4a, v6b, v4b))
        assertEquals(listOf(v4a, v4b, v6a, v6b), mixed)

        val v6Only = PosterHttpTransport.PreferIpv4Dns.order(listOf(v6a, v6b))
        assertEquals(listOf(v6a, v6b), v6Only)

        val v4Only = PosterHttpTransport.PreferIpv4Dns.order(listOf(v4a, v4b))
        assertEquals(listOf(v4a, v4b), v4Only)
    }

    @Test fun browsePreloadPolicyCoversAllSixModulesIncludingVarietyAndDocumentary() {
        val ordered = BrowsePreloadPolicy.orderedPages(TmdbBrowsePage.HOME)
        assertEquals(6, ordered.size)
        assertEquals(TmdbBrowsePage.entries.toSet(), ordered.toSet())
        assertTrue(TmdbBrowsePage.VARIETY in ordered)
        assertTrue(TmdbBrowsePage.DOCUMENTARY in ordered)
        assertEquals(TmdbBrowsePage.HOME, ordered.last())
    }

    @Test fun posterRequestBudgetReservesForegroundLanesFromPrefetch() {
        val budget = PosterRequestBudget()
        assertEquals(6, budget.freeSlots(hero = false))
        assertEquals(2, budget.freeSlots(hero = true))

        // Prefetch can take at most 4 tile slots (leaving 2 reserved for foreground)
        var acquired = 0
        repeat(6) { if (budget.acquire(hero = false, prefetch = true) { false }) acquired++ }
        assertEquals(4, acquired)
        assertEquals(2, budget.freeSlots(hero = false))

        // Foreground tile requests can still immediately acquire the 2 reserved slots
        assertTrue(budget.acquire(hero = false, prefetch = false) { false })
        assertTrue(budget.acquire(hero = false, prefetch = false) { false })
        assertEquals(0, budget.freeSlots(hero = false))

        // Prefetch on hero can take 1 slot (leaving 1 reserved for active hero)
        assertTrue(budget.acquire(hero = true, prefetch = true) { false })
        assertFalse(budget.acquire(hero = true, prefetch = true) { false })
        assertTrue(budget.acquire(hero = true, prefetch = false) { false })

        repeat(6) { budget.release(hero = false) }
        repeat(2) { budget.release(hero = true) }
    }

    @Test fun singleUseHlsManifestIsReusedFromProbeWithoutSecondHttpGet() = runBlocking {
        MockWebServer().use { server ->
            val manifestBody = "\uFEFF\n#EXTM3U\n#EXT-X-VERSION:3\n#EXT-X-TARGETDURATION:6\n#EXTINF:6.0,\nseg0.ts\n#EXT-X-ENDLIST\n"
            // First GET succeeds (single-use signed token); second GET simulates anti-replay failure!
            server.enqueue(
                MockResponse().setResponseCode(200)
                    .setHeader("Content-Type", "application/vnd.apple.mpegurl")
                    .setBody(manifestBody)
            )
            server.enqueue(
                MockResponse().setResponseCode(200)
                    .setHeader("Content-Type", "application/vnd.apple.mpegurl")
                    .setBody("{\"error\":\"token_already_used\"}")
            )
            server.start()

            val url = server.url("/p1/ep1.m3u8?token=oneshot").toString()
            val probe = HerrinRemoteMediaProbe(authorizeLocal = { true })
            val (status, prepared) = probe.prepareRemote(PlaybackMedia(url, mapOf("Authorization" to "Bearer demo")))

            assertEquals(HerrinRemoteMediaProbe.Result.MEDIA, status)
            assertNotNull(prepared)
            assertNotNull("Verified HLS manifest should be captured", prepared!!.verifiedInitialManifest)
            assertEquals(1, server.requestCount)

            // ExoPlayer's first GET through SpiderMediaTransport reuses the verified manifest with ZERO extra HTTP call!
            val transportClient = SpiderMediaTransport(prepared).client()
            val resp = transportClient.newCall(Request.Builder().url(prepared.uri).get().build()).execute()
            resp.use {
                assertEquals(200, it.code)
                val served = it.body!!.string()
                assertTrue("Served manifest must start cleanly with #EXTM3U", served.startsWith("#EXTM3U\n"))
                assertTrue(served.contains("seg0.ts"))
            }
            assertEquals("Initial manifest reuse must not trigger a second HTTP GET", 1, server.requestCount)
        }
    }

    @Test fun spiderMediaTransportNormalizesRawGzippedChildHlsPlaylistAndRequestsIdentity() {
        MockWebServer().use { server ->
            val variantPlaylist = "#EXTM3U\n#EXT-X-VERSION:3\n#EXTINF:4.0,\nchunk1.ts\n#EXT-X-ENDLIST\n"
            val gzipped = ByteArrayOutputStream().apply {
                GZIPOutputStream(this).use { it.write(variantPlaylist.toByteArray(Charsets.UTF_8)) }
            }.toByteArray()
            // Simulate broken CDN sending raw gzip bytes WITHOUT Content-Encoding: gzip header
            server.enqueue(
                MockResponse().setResponseCode(200)
                    .setHeader("Content-Type", "application/vnd.apple.mpegurl")
                    .setBody(okio.Buffer().write(gzipped))
            )
            server.start()

            val masterUrl = server.url("/p1/master.m3u8").toString()
            val variantUrl = server.url("/p1/variant.m3u8").toString()
            val media = PlaybackMedia(masterUrl, declaredMime = PlaybackFormatRetry.HLS, allowHttpRedirects = true)
            val client = SpiderMediaTransport(media).client()

            client.newCall(Request.Builder().url(variantUrl).get().build()).execute().use { resp ->
                assertEquals(200, resp.code)
                val body = resp.body!!.string()
                assertTrue("Raw gzipped variant playlist must be decoded to #EXTM3U", body.startsWith("#EXTM3U\n"))
                assertTrue(body.contains("chunk1.ts"))
            }
            val req = server.takeRequest()
            assertEquals("identity", req.getHeader("Accept-Encoding"))
        }
    }

    @Test fun spiderSearchRunInheritsAcrossChildThreadsAndCompletesCleanly() {
        val run = SpiderSearchRun()
        assertTrue(run.begin())
        val observed = AtomicReference<SpiderSearchRun?>()
        val latch = CountDownLatch(1)
        SpiderNetworkTrace.inSearch(run) {
            Thread {
                observed.set(SpiderNetworkTrace.currentSearch())
                latch.countDown()
            }.start()
            assertTrue(latch.await(2, TimeUnit.SECONDS))
        }
        assertSame("Child thread spawned inside search must inherit SpiderSearchRun", run, observed.get())
        assertNull("Outside inSearch currentSearch must be cleared", SpiderNetworkTrace.currentSearch())

        run.finish()
        assertTrue(run.done())
    }

    @Test
    fun pendingLineUpScrollInterceptsEarlyDpadDownWithoutStealingFocusedLine() {
        assertTrue(DetailRegionFocus.isLineTarget("detail-first-line"))
        assertTrue(DetailRegionFocus.isLineTarget("detail-line-2"))
        assertFalse(DetailRegionFocus.isLineTarget("detail-current-episode"))

        assertTrue(
            "Fast DPAD_DOWN while scrolling up to detached line row should route directly back to episodes",
            DetailRegionFocus.shouldInterceptPendingLineDown(
                screen = "detail",
                keyCode = android.view.KeyEvent.KEYCODE_DPAD_DOWN,
                isKeyDown = true,
                pendingJobActive = true,
                focusId = "detail-first-line",
                focusedTarget = "detail-current-episode"
            )
        )
        assertFalse(
            "Once line button itself has focus, DetailLineRow handles DPAD_DOWN directly",
            DetailRegionFocus.shouldInterceptPendingLineDown(
                screen = "detail",
                keyCode = android.view.KeyEvent.KEYCODE_DPAD_DOWN,
                isKeyDown = true,
                pendingJobActive = true,
                focusId = "detail-first-line",
                focusedTarget = "detail-first-line"
            )
        )
        assertFalse(
            "Inactive scroll job must never intercept DPAD_DOWN",
            DetailRegionFocus.shouldInterceptPendingLineDown(
                screen = "detail",
                keyCode = android.view.KeyEvent.KEYCODE_DPAD_DOWN,
                isKeyDown = true,
                pendingJobActive = false,
                focusId = "detail-first-line",
                focusedTarget = null
            )
        )
    }
}
