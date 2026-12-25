package tv.herrin.app

import androidx.media3.common.*
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.URL
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import tv.herrin.app.nativeplayback.NativeFongMiProxy
import tv.herrin.app.nativeplayback.NativeFongMiRoute

class OwnedSpiderMedia75Test {
    @androidx.annotation.OptIn(markerClass = [androidx.media3.common.util.UnstableApi::class])
    @Test fun unsupportedIsDifferentFromUnselectedAndAudioOnlyIsNotAVideoFailure() {
        val video = Format.Builder().setSampleMimeType(MimeTypes.VIDEO_H265).setWidth(3840).setHeight(1608).build()
        val audio = Format.Builder().setSampleMimeType(MimeTypes.AUDIO_E_AC3).build()
        fun group(format: Format, selected: Boolean, support: Int) =
            Tracks.Group(TrackGroup(format),false,intArrayOf(support),booleanArrayOf(selected))
        val sound = group(audio,true,C.FORMAT_HANDLED)
        assertNull(PlaybackVideoSupport.unselected(Tracks(listOf(sound))))
        assertNull(PlaybackVideoSupport.unselected(Tracks(listOf(sound,group(video,true,C.FORMAT_EXCEEDS_CAPABILITIES)))))
        assertEquals(video,PlaybackVideoSupport.unselected(Tracks(listOf(sound,group(video,false,C.FORMAT_UNSUPPORTED_SUBTYPE)))))
        assertNull(PlaybackVideoSupport.unselected(Tracks.EMPTY))
    }

    @Test fun onlyTheApprovedListenerReceivesRequestsAndTheSessionExpires() {
        NativeFongMiProxy("fixture", { error("not a callback") }, null).use { host ->
            val codes = mutableListOf<String>()
            val relay = SpiderOwnedMedia(host) { codes += it }
            host.ownedMedia = relay
            host.registerSite("different") { null }
            fun bind(raw: String, site: String = "fixture"): String? {
                val json = JSONObject().put("url", raw).toString()
                return NativeFongMiRoute.playerContent(json, site, host)?.let { JSONObject(it).getString("url") }
            }
            MockWebServer().use { other ->
                other.start(InetAddress.getByName("127.0.0.1"), 0)
                val otherUrl = "http://127.0.0.1:" + other.port + "/file.mp4"
                assertNull(bind(otherUrl))
                MockWebServer().use { delayed ->
                    val thread = relay.captureAllowingAsyncBind("fixture") {
                        kotlin.concurrent.thread {
                            Thread.sleep(95)
                            delayed.start(InetAddress.getByName("127.0.0.1"), 0)
                        }
                    }
                    thread.join(2000)
                    assertFalse(thread.isAlive)
                    val target = "http://127.0.0.1:" + delayed.port + "/media.mp4"
                    assertNotNull(bind(target))
                    assertNull(bind(target, "different"))
                    assertNull(bind(otherUrl))
                }
                MockWebServer().use { server ->
                    relay.capture("fixture") { server.start(InetAddress.getByName("127.0.0.1"), 0) }
                    val root = "http://127.0.0.1:" + server.port
                    val raw = root + "/media/file.mp4?part=a%2Bb%3Dc%26d"
                    assertNull(bind(raw,"different"))
                    assertNull(bind(otherUrl))
                    assertNull(bind(root+"/file.mp4?session=foreign"))
                    val bound = requireNotNull(bind(raw)) { "Missing owned route " + codes }
                    assertFalse(bound.contains("file.mp4"))
                    val manifest = JSONObject().put("url",root + "/folder/index.m3u8?part=1")
                    assertEquals("m3u8",JSONObject(NativeFongMiRoute.playerContent(
                        manifest.toString(),"fixture",host)!!).getString("format"))
                    assertTrue(NativeFongMiRoute.isNativeProxy(bound))
                    assertEquals(NativeFongMiRoute.Health.READY, NativeFongMiRoute.probe(bound,"fixture"))
                    server.enqueue(MockResponse().setResponseCode(206).setHeader("Content-Range","bytes 1-3/4")
                        .setHeader("Content-Type","video/mp4").setBody("abc"))
                    val http = URL(bound).openConnection() as HttpURLConnection
                    try {
                        http.setRequestProperty("Range", "bytes=1-3")
                        http.setRequestProperty("Cookie","fixture=do-not-forward")
                        assertEquals(206,http.responseCode)
                        assertEquals("bytes 1-3/4",http.getHeaderField("Content-Range"))
                        assertEquals("abc",http.inputStream.bufferedReader().use { it.readText() })
                    } finally { http.disconnect() }
                    val request = server.takeRequest()
                    assertEquals("/media/file.mp4?part=a%2Bb%3Dc%26d",request.path)
                    assertEquals("bytes=1-3",request.getHeader("Range"))
                    assertNull(request.getHeader("Cookie"))
                    assertEquals(0,other.requestCount)
                    server.enqueue(MockResponse().setHeader("Content-Type","application/vnd.apple.mpegurl")
                        .setBody("#EXTM3U\n#EXTINF:4,\nseg.ts\n#EXT-X-ENDLIST\n"))
                    val playlist = URL(requireNotNull(bind(root+"/media/play"))).readText()
                    val segment = playlist.lineSequence().first { it.startsWith("http://") }
                    assertTrue(NativeFongMiRoute.isNativeProxy(segment))
                    server.enqueue(MockResponse().setBody("segment"))
                    assertEquals("segment",URL(segment).readText())
                    assertEquals("/media/play",server.takeRequest().path)
                    assertEquals("/media/seg.ts",server.takeRequest().path)
                    host.renewPlaybackCapability()
                    assertNull(NativeFongMiRoute.url(segment,"fixture",host))
                    assertEquals(NativeFongMiRoute.Health.HTTP_403,NativeFongMiRoute.probe(bound,"fixture"))
                    val replay = requireNotNull(bind(raw))
                    assertNotEquals(bound, replay)
                    server.enqueue(MockResponse().setBody("replay"))
                    assertEquals("replay", URL(replay).readText())
                    assertNull(bind(raw, "different"))
                    MockWebServer().use { ambiguous ->
                        relay.capture("fixture") {
                            SpiderOwnedMedia.concurrentSearch { ambiguous.start(InetAddress.getByName("127.0.0.1"), 0) }
                        }
                        assertNull(bind("http://127.0.0.1:" + ambiguous.port + "/private.mp4"))
                        assertTrue("LISTENER_UNATTRIBUTED" in codes)
                        assertEquals(0, ambiguous.requestCount)
                    }
                }
            }
        }
    }
}
