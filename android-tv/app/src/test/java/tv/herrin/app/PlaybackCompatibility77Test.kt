package tv.herrin.app

import com.fongmi.android.tv.player.VideoBufferProgress
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import tv.herrin.app.nativeplayback.NativeFongMiProxy
import tv.herrin.app.nativeplayback.NativeFongMiRoute
import java.io.ByteArrayInputStream
import java.net.URL

class PlaybackCompatibility77Test {
    private fun body(value: Any) = JSONObject().put("url", value).toString()

    @Test fun ownedRangePastTwoGiBPreservesLengthAndReportsPrematureEof() {
        var bytes = byteArrayOf(4, 5, 6)
        NativeFongMiProxy("range", { error("unexpected callback") }, null).use { proxy ->
            proxy.ownedMedia = object : NativeFongMiProxy.OwnedMedia {
                override fun bind(source: String, site: String, capability: String) = "fixture"
                override fun child(id: String, site: String, capability: String, reference: String): String? = null
                override fun clear() = Unit
                override fun open(id: String, site: String, capability: String, head: Boolean,
                                  headers: Map<String, String>): Array<Any> {
                    assertEquals("bytes=20906576638-", headers["range"])
                    return arrayOf(206, "video/x-matroska", ByteArrayInputStream(bytes),
                        mapOf("Content-Range" to "bytes 20906576638-20906576640/20906576641"))
                }
            }
            val url = "http://127.0.0.1:${proxy.port()}/proxy?siteKey=range&__herrin_media=fixture&session=${proxy.sessionToken()}"
            val request = okhttp3.Request.Builder().url(url).header("Range", "bytes=20906576638-").build()
            val client = okhttp3.OkHttpClient()
            client.newCall(request).execute().use { response ->
                assertEquals(206, response.code)
                assertEquals(3L, response.body!!.contentLength())
                assertArrayEquals(bytes, response.body!!.bytes())
            }
            bytes = byteArrayOf(4)
            client.newCall(request).execute().use { response ->
                assertEquals(206, response.code)
                assertThrows(java.io.IOException::class.java) { response.body!!.bytes() }
            }
        }
    }

    @Test fun aSymbolicPortNeverOpensAListenerOrBypassesSiteOrSession() {
        NativeFongMiProxy("a", { p ->
            assertEquals("p+q=x",p["v"])
            arrayOf(200,"video/mp4",ByteArrayInputStream("ok".toByteArray()))
        }, null).use { proxy ->
            val suffix = "/proxy?do=jar&siteKey=a&v=p%2Bq%3Dx"
            fun route(v: String) = NativeFongMiRoute.playerContent(body(v), "a", proxy)
            for (port in listOf("-1","port")) {
                val raw = "http://127.0.0.1:" + port + suffix
                assertNull(NativeFongMiRoute.url(raw, "a", proxy))
                val address = JSONObject(requireNotNull(route(raw))).getString("url")
                assertTrue(NativeFongMiRoute.isNativeProxy(address))
                assertEquals("ok",URL(address).readText())
                assertNull(route(raw + "&session=other"))
                assertNull(route(raw + "&__herrin_media=y"))
                assertNull(route(raw.replace("siteKey=a","siteKey=b")))
                assertNull(route(raw.replace("siteKey=a&","")))
                assertNull(route(raw.replace("/proxy?", "/movie.mp4?")))
                assertNull(route(raw.replace("do=jar&","")))
                assertNull(route(raw.replace("/proxy?", "/proxy/../proxy?")))
                proxy.renewPlaybackCapability()
                assertNull(route(address))
            }
            for (port in listOf("-2","abc","%2d1","+12","port@localhost:-1"))
                assertNull(route("http://127.0.0.1:" + port + suffix))
        }
    }

    @Test fun labelsAndStructuredListsPreserveAllAddressesAndRejectUntrustedRows() {
        NativeFongMiProxy("a", { null }, null).use { proxy ->
            val remote = "https://media.example/1.mkv?p=a%2Bb+z"
            val local = "http://localhost:port/proxy?do=jar&siteKey=a&v=7"
            fun convert(data: JSONArray) = NativeFongMiRoute.playerContent(body(data),"a",proxy)
            for (data in listOf(
                JSONArray().put("").put(remote).put(1080).put(local),
                JSONArray().put(JSONObject().put("n","4K").put("v",remote))
                    .put(JSONObject().put("name","HD").put("url",local))
            )) {
                val array = JSONObject(requireNotNull(convert(data))).getJSONArray("url")
                assertTrue((0 until array.length()).any { array.optString(it) == remote })
                assertTrue(NativeFongMiRoute.isNativeProxy(array.getString(array.length()-1)))
            }
            val bad = "http://127.0.0.1:port/proxy?do=jar&siteKey=b"
            for (data in listOf(JSONArray().put(remote).put("HD").put(bad),
                    JSONArray().put("HD").put(""),JSONArray().put("").put("file:///private"),
                    JSONArray().put(JSONObject().put("url",remote).put("header",JSONObject())),
                    JSONArray().put(JSONObject().put("v",remote).put("url",bad)),
                    JSONArray().put(remote).put(JSONObject.NULL))) assertNull(convert(data))
            val shape = NativeFongMiRoute.routeShape(body(JSONArray().put("4K").put(bad)),proxy)
            assertEquals("ARRAY_LOCAL_PLACEHOLDER_PROXY",shape)
        }
    }

    @Test fun noProgressKeepsOriginalDeadlineAndProgressOnlyExtendsOnce() {
        val progress = VideoBufferProgress()
        progress.begin(2000)
        assertFalse(progress.takeExtension(2000))
        progress.videoSelected()
        assertTrue(progress.takeExtension(2000))
        progress.frame()
        assertFalse(progress.takeExtension(8000))
        progress.begin(0)
        assertFalse(progress.takeExtension(0))
        progress.frame()
        assertTrue(progress.takeExtension(0))
        progress.begin(1000)
        assertTrue(progress.takeExtension(1900))
        assertFalse(progress.takeExtension(4000))
    }

    @Test fun noBlindHevcRelabelForProfileFive() {
        assertFalse(PlaybackVideoSupport.compatibleBase("dvhe.05.06",false,emptyList()))
        assertTrue(PlaybackVideoSupport.missingNotice("video/dolby-vision","dvhe.05.06",false).contains("Profile 5"))
        assertFalse(PlaybackVideoSupport.missingNotice("video/dolby-vision","dvhe.08.06",false).contains("Profile 5"))
        assertTrue(PlaybackVideoSupport.missingNotice("video/dolby-vision","dvhe.05.06",true).contains("受保护"))
        assertFalse(PlaybackTermination.notice("PARSE_INVALID_RESULT",null).contains("暂时无法播放"))
    }
}
