package tv.herrin.app

import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okio.Buffer
import org.junit.Assert.*
import org.junit.Test
import java.io.File

/** Actual original media bytes over loopback; not a third-party source claim. */
class P0SelectedPersonalPlaybackTest {
    @Test fun coldConnectionCanFinishWithinSelectedPlaybackBudgetWithoutReplay() = runBlocking {
        val video = File("src/androidTest/assets/synthetic.mp4").readBytes()
        MockWebServer().use { server ->
            server.start()
            server.enqueue(MockResponse().setResponseCode(206).setHeader("Content-Type", "video/mp4")
                .setHeader("Content-Range", "bytes 0-1023/${video.size}")
                .setHeadersDelay(1900, java.util.concurrent.TimeUnit.MILLISECONDS)
                .setBody(Buffer().write(video, 0, 1024)))
            val selected = verifySelectedPersonalMedia(PlaybackMedia(server.url("/cold.mp4").toString()))
            assertTrue(selected is PlaybackResult.Ready)
            assertEquals(1, server.requestCount)
        }
    }

    @Test fun selectedPersonalFileVerifiesHeadersAndBytesInOneRangeRequest()=runBlocking {
        val video=File("src/androidTest/assets/synthetic.mp4").readBytes()
        MockWebServer().use { server ->
            server.start()
            server.enqueue(MockResponse().setHeader("Content-Type","video/mp4").setBody(Buffer().write(video)))
            val media=PlaybackMedia(server.url("/owned.mp4").toString(),headers=mapOf("Authorization" to "fixture-only"),allowHttpRedirects=true)
            assertEquals(media,(verifySelectedPersonalMedia(media) as PlaybackResult.Ready).media)
            assertEquals(1,server.requestCount)
            assertEquals("bytes=0-1023",server.takeRequest().getHeader("Range"))
        }
    }
    @Test fun extensionlessMediaReusesTheObservedFormatAfterByteValidation() = runBlocking {
        val video = File("src/androidTest/assets/synthetic.mp4").readBytes()
        MockWebServer().use { server ->
            server.start()
            server.enqueue(MockResponse().setHeader("Content-Type", "video/mp4").setBody(Buffer().write(video)))
            val original = PlaybackMedia(server.url("/extensionless").toString())
            val selected = verifySelectedPersonalMedia(original) as PlaybackResult.Ready
            assertEquals(original.copy(declaredMime = PlaybackFormatRetry.MP4), selected.media)
            assertEquals(1, server.requestCount)
            assertEquals("bytes=0-1023", server.takeRequest().getHeader("Range"))
        }
    }

    @Test fun authorizedLocalRedirectReusesOnlyTheSameOriginAndValidatesTheFinalBytes() = runBlocking {
        val video = File("src/androidTest/assets/synthetic.mp4").readBytes()
        MockWebServer().use { origin -> MockWebServer().use { unrelated ->
            origin.start()
            unrelated.start()
            unrelated.enqueue(MockResponse().setResponseCode(404))
            origin.enqueue(MockResponse().setResponseCode(307).setHeader("Location", "/video.mp4"))
            origin.enqueue(MockResponse().setHeader("Content-Type", "video/mp4").setBody(Buffer().write(video)))
            origin.enqueue(MockResponse().setResponseCode(307).setHeader("Location", unrelated.url("/private.mp4")))
            val start = PlaybackMedia(origin.url("/start.mp4").toString(), headers = mapOf("Authorization" to "fixture"))
            val ready = verifySelectedPersonalMedia(start) as PlaybackResult.Ready
            assertEquals(origin.url("/video.mp4").toString(), ready.media.uri)
            listOf(origin.takeRequest(), origin.takeRequest()).forEach {
                assertEquals("fixture", it.getHeader("Authorization"))
                assertEquals("bytes=0-1023", it.getHeader("Range"))
            }
            assertTrue(verifySelectedPersonalMedia(start) is PlaybackResult.Unavailable)
            assertEquals(0, unrelated.requestCount)
        } }
    }

    @Test fun successfulHeadersCannotPromoteAnHtmlLoginBodyToPersonalPlayback()=runBlocking {
        MockWebServer().use { server ->
            server.start()
            server.enqueue(MockResponse().setHeader("Content-Type","video/mp4").setBody("<html>expired login</html>"))
            val media=PlaybackMedia(server.url("/owned.mp4?token=private-fixture").toString(),allowHttpRedirects=true)
            val result=verifySelectedPersonalMedia(media)
            assertTrue(result is PlaybackResult.Unavailable)
            assertFalse((result as PlaybackResult.Unavailable).reason.contains("private-fixture"))
            assertEquals(1,server.requestCount)
        }
    }
}
