package tv.herrin.app

import java.io.ByteArrayInputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import tv.herrin.app.nativeplayback.NativeFongMiProxy
import tv.herrin.app.nativeplayback.NativeFongMiRoute

class AddressAndSubtitle74Test {
    @Test fun canonicalAndResourceProxyDispatchOnTheActualAndroidRuntime() {
        val calls = AtomicInteger()
        NativeFongMiProxy("approved", { args ->
            assertEquals("a+b=c&d", args["part"])
            assertEquals("bytes=1-3", args["range"])
            calls.incrementAndGet()
            arrayOf(206, "video/mp4", ByteArrayInputStream(byteArrayOf(1,2,3)),
                mapOf("Content-Range" to "bytes 1-3/4"))
        }, null).use { proxy ->
            for (path in listOf("/proxy","/proxy/","/proxy/video.mp4","/proxy.m3u8")) {
                val url = proxy.baseUrl().replace("/proxy?", "$path?") +
                    "?do=jar&siteKey=approved&part=a%2Bb%3Dc%26d"
                val json = JSONObject().put("url",url).toString()
                val parsed = requireNotNull(NativeFongMiRoute.playerContent(json,"approved",proxy))
                val bound = JSONObject(parsed).getString("url")
                assertTrue(NativeFongMiRoute.isNativeProxy(bound))
                assertEquals(NativeFongMiRoute.Health.READY,NativeFongMiRoute.probe(bound,"approved"))
                val http = URL(bound).openConnection() as HttpURLConnection
                try {
                    http.setRequestProperty("Range","bytes=1-3")
                    assertEquals(206,http.responseCode)
                    assertArrayEquals(byteArrayOf(1,2,3),http.inputStream.use { it.readBytes() })
                } finally { http.disconnect() }
                proxy.renewPlaybackCapability()
                assertNull(NativeFongMiRoute.url(bound,"approved",proxy))
            }
            assertEquals(4,calls.get())
            assertNull(NativeFongMiRoute.url("http://127.0.0.1:9978/arbitrary?do=jar","approved",proxy))
        }
    }

    @Test fun onlineSearchFiltersBeforeDedupAndReturnsNoUnrelatedFallback() = runBlocking {
        MockWebServer().use { server ->
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    if (request.path?.startsWith("/oracle?") != true) return MockResponse().setBody("")
                    // Documentation-only public IP for file metadata. No download or external request.
                    return MockResponse().setBody("""{"data":[
                        {"cid":"same","name":"Show.S02E03.srt","url":"https://192.0.2.1/shared.srt","ext":"srt"},
                        {"cid":"same","name":"Show.S02E04.srt","url":"https://192.0.2.1/shared.srt","ext":"srt"},
                        {"cid":"wrong","name":"Show.S01E04.srt","url":"https://192.0.2.1/wrong.srt","ext":"srt"},
                        {"cid":"pack","name":"Show.S02全集","url":"https://192.0.2.1/pack.zip","ext":"zip"}
                    ]}""")
                }
            }
            server.start()
            suspend fun find(ep: Int) = OnlineSubtitleSearch.search("剧集","Show",2,ep,
                server.url("/oracle").toString(),server.url("/").toString())
            assertEquals("Show.S02E04.srt",find(4).single().title)
            assertTrue(find(5).isEmpty())
        }
    }
}
