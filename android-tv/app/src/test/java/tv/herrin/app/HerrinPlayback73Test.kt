package tv.herrin.app

import okhttp3.Request
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import tv.herrin.app.nativeplayback.NativeFongMiProxy
import tv.herrin.app.nativeplayback.NativeFongMiRoute
import java.io.ByteArrayInputStream
import java.net.HttpURLConnection
import java.net.URL

class HerrinPlayback73Test {
    @Test fun signedValuesSurviveRouteAndIpcButExpiredCapabilitiesNeverEnterCache() {
        val signed = "a%2Bb%3D%26c%252F" + "z".repeat(2500)
        NativeFongMiProxy("ok", { args ->
            assertEquals("a+b=&c%2F" + "z".repeat(2500), args["id"])
            assertEquals("bytes=1-3", args["range"])
            arrayOf(206, null, ByteArrayInputStream(byteArrayOf(1,2,3)), mapOf("Content-Range" to "bytes 1-3/4"))
        }, null).use { proxy ->
            val alias = "proxy:///?do=jar&siteKey=ok&id=$signed&"
            val uri = requireNotNull(NativeFongMiRoute.url(alias, "ok", proxy))
            assertEquals(uri, TvBoxUrl.media(uri,true))
            assertNull(TvBoxUrl.normalize(uri,true))
            val conn = URL(uri).openConnection() as HttpURLConnection
            conn.setRequestProperty("Range", "bytes=1-3")
            assertEquals(206, conn.responseCode)
            assertEquals("bytes 1-3/4", conn.getHeaderField("Content-Range"))
            assertArrayEquals(byteArrayOf(1,2,3), conn.inputStream.use { it.readBytes() })
            conn.disconnect()
            val cache = PlaybackResolutionCache()
            cache.put(PlaybackResolutionCache.Key("o","ok","v",1,"l",1,""), PlaybackMedia(uri))
            assertEquals(0, cache.size())
            proxy.renewPlaybackCapability()
            assertNull(NativeFongMiRoute.url(uri,"ok",proxy))
            assertEquals("SESSION_EXPIRED", NativeFongMiRoute.rejection(JSONObject().put("url",uri).toString(),"ok",proxy))
            assertEquals("NO_MEDIA", NativeFongMiRoute.rejection("""{"url":"","msg":"private"}""","ok",proxy))
            assertNull(NativeFongMiRoute.url(alias + "siteKey=other","ok",proxy))
        }
    }

    @Test fun subtitleAliasUsesOnlyThisSessionAndKnownFormatsSurviveIpc() {
        NativeFongMiProxy("ok", { arrayOf(200,"text/vtt",ByteArrayInputStream(byteArrayOf(1))) }, null).use { proxy ->
            val alias = "proxy://do=jar&siteKey=ok&part=captions"
            val raw = """{"url":"proxy://do=jar&siteKey=ok&part=media","subs":[
                {"url":"$alias","format":"vtt","lang":"zh"},
                {"url":"proxy://do=jar&siteKey=foreign","format":"srt"},
                {"url":"file:///private.srt","format":"srt"}]}"""
            fun resolve(source: String): PlaybackMedia {
                val bound = requireNotNull(NativeFongMiRoute.playerContent(source,"ok",proxy))
                val media = (SpiderVodCodec.player(bound,true) as PlaybackResult.Ready).media
                return (SpiderIpc.readPlayback(SpiderIpc.playback(media),true) as PlaybackResult.Ready).media
            }
            val track = resolve(raw).subtitles.single()
            assertEquals("text/vtt",track.mimeType)
            assertTrue(NativeFongMiRoute.isNativeProxy(track.uri))
            val cache = PlaybackResolutionCache()
            cache.put(PlaybackResolutionCache.Key("o","ok","v",1,"l",1,""),
                PlaybackMedia("https://original.invalid/film",subtitles=listOf(track)))
            assertEquals(0,cache.size())
            proxy.renewPlaybackCapability()
            assertTrue(resolve(raw.replace(alias,track.uri)).subtitles.isEmpty())
            assertNotEquals(track.uri,resolve(raw).subtitles.single().uri)
        }
    }

    @Test fun healthHasIndependentConnectionsAndNeverFollowsOrRetriesDenial() {
        okhttp3.mockwebserver.MockWebServer().use { server ->
            server.start()
            val addr = "http://127.0.0.1:${server.port}/proxy?session=" + "x".repeat(32) + "&siteKey=ok"
            for ((code,expected) in listOf(204 to NativeFongMiRoute.Health.READY,
                204 to NativeFongMiRoute.Health.READY,403 to NativeFongMiRoute.Health.HTTP_403,
                302 to NativeFongMiRoute.Health.HTTP_OTHER,502 to NativeFongMiRoute.Health.HTTP_5XX)) {
                server.enqueue(okhttp3.mockwebserver.MockResponse().setResponseCode(code)
                    .setHeader("Location",server.url("/must-not-follow")))
                assertEquals(expected,NativeFongMiRoute.probe(addr,"ok"))
                val request = server.takeRequest()
                assertEquals(0,request.sequenceNumber)
                assertEquals("close",request.getHeader("Connection"))
                assertNull(request.getHeader("Cookie"))
                assertTrue(request.path!!.startsWith("/health?"))
            }
            assertEquals(5,server.requestCount)
            assertEquals(NativeFongMiRoute.Health.HTTP_403,NativeFongMiRoute.probe(addr,"other"))
            assertEquals(5,server.requestCount)
        }
    }

    @Test fun truncatedLocalHealthResponseIsRecheckedWithSameCapabilityOnlyOnce() {
        okhttp3.mockwebserver.MockWebServer().use { server ->
            server.start()
            val addr = "http://127.0.0.1:${server.port}/proxy?session=" + "x".repeat(32) + "&siteKey=ok"
            fun truncated() = okhttp3.mockwebserver.MockResponse()
                .setSocketPolicy(okhttp3.mockwebserver.SocketPolicy.DISCONNECT_AFTER_REQUEST)
            server.enqueue(truncated())
            server.enqueue(okhttp3.mockwebserver.MockResponse().setResponseCode(204))
            assertEquals(NativeFongMiRoute.Health.READY,NativeFongMiRoute.probe(addr,"ok"))
            assertTrue(server.takeRequest().path == server.takeRequest().path)
            server.enqueue(truncated())
            server.enqueue(truncated())
            assertEquals(NativeFongMiRoute.Health.IO_STREAM,NativeFongMiRoute.probe(addr,"ok"))
            assertEquals(4,server.requestCount)
        }
    }

    @Test fun callbackStatusIsNotReplacedByGatewayFailure() {
        NativeFongMiProxy("ok", { arrayOf(403,null,null) }, null).use { proxy ->
            val c = URL(proxy.siteUrl()).openConnection() as HttpURLConnection
            assertEquals(403,c.responseCode)
            assertEquals("callback",c.getHeaderField("X-TV-Proxy-Origin"))
            c.disconnect()
        }
    }

    @Test fun signedRefererNeverExportsCredentialsOrLocalCapabilitiesToCdn() {
        val url = "https://provider.invalid:9443/asset/private?session=local#fragment"
        val headers = mapOf("referer" to url, "Authorization" to "local")
        val worker = SpiderMediaTransport(PlaybackMedia("https://provider.invalid:9443/file",headers))
        val local = Request.Builder().url("https://provider.invalid:9443/segment").build()
        assertEquals(url,worker.scoped(local,true).header("Referer"))
        val cdn = local.newBuilder().url("https://cdn.invalid/segment").build()
        assertEquals("https://provider.invalid:9443/",worker.scoped(cdn,true).header("Referer"))
        for (ref in listOf("http://127.0.0.1/proxy?session=test","http://[::1]/",
            "https://name:private@provider.invalid/","file:///private")) {
            assertTrue(HerrinRemoteMediaProbe.redirectHeaders(mapOf("Referer" to ref),false).isEmpty())
        }
    }

    @Test fun cdnAndSegmentsOnlyInheritPortableHeadersAndMedia3Range() {
        val transport = SpiderMediaTransport(PlaybackMedia("https://one.example/video",
            mapOf("Cookie" to "test","X-Signed" to "test","Referer" to "https://one.example/",
                "User-Agent" to "Agent","Range" to "bytes=0-1","Host" to "wrong")))
        val req = Request.Builder().url("https://one.example/file").header("Range","bytes=10-").build()
        val first = transport.scoped(req,true)
        assertEquals("test",first.header("Cookie"))
        val next = transport.scoped(first.newBuilder().url("https://two.example/video").build(),true)
        assertNull(next.header("Cookie"))
        assertNull(next.header("Host"))
        assertNull(next.header("X-Signed"))
        assertEquals("bytes=10-", next.header("Range"))
        assertEquals("Agent",next.header("User-Agent"))
        assertEquals("https://one.example/",next.header("Referer"))
        assertNull(transport.scoped(first,false).header("Cookie"))
        assertThrows(java.io.IOException::class.java) {
            transport.scoped(req.newBuilder().url("http://127.0.0.1/proxy").build(),true)
        }
    }
}
