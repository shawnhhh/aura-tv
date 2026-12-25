package tv.herrin.app

import org.junit.Assert.*
import org.junit.Test
import java.lang.reflect.InvocationTargetException

class SpiderRuntimeCompatTest {
    private val site = TvBoxSite("测试站点", true, key = "same", spiderApi = "csp_Demo",
        extension = "original", headers = mapOf("Authorization" to "old-secret"))

    @Test fun constructorRecoveryRequiresAnApprovedNonListeningSiblingOfTheSamePinnedJar() {
        val target = site.copy(key = "pan", spiderApi = "csp_Wogg")
        val jar = "https://example.org/demo.jar;md5;" + "a".repeat(32)
        val others = listOf(target, site.copy(key = "silent", searchable = 0),
            site.copy(key = "other", jar = jar.replace("demo", "other")),
            site.copy(key = "script", scriptApi = "script"),
            target.copy(key = "second"), site.copy(key = "outside"))
        val config = TvBoxConfig.Single(others.dropLast(1) + site, emptyList(), true, spiderJar = jar)
        assertNull(SpiderRuntimeCompat.constructorSibling(target, config, others))
        assertNull(SpiderRuntimeCompat.constructorSibling(site, config, others))
        assertNull(SpiderRuntimeCompat.constructorSibling(target, config.copy(spiderJar = ""), listOf(site)))
        assertEquals(site, SpiderRuntimeCompat.constructorSibling(target, config, others + site))
    }

    @Test fun bootstrapLoaderIsScopedEvenWhenConstructorThrows() {
        val original = Thread.currentThread().contextClassLoader
        val plugin = object : ClassLoader(original) {}
        val child = SpiderRuntimeCompat.withLoader(plugin) { Thread().contextClassLoader }
        assertSame(plugin, child)
        assertSame(original, Thread.currentThread().contextClassLoader)
        assertThrows(IllegalStateException::class.java) {
            SpiderRuntimeCompat.withLoader(plugin) { error("init rejected") }
        }
        assertSame(original, Thread.currentThread().contextClassLoader)
    }

    @Test fun sourceEditsInvalidateTheEntireCookieAndSpiderSession() {
        val key = SpiderRuntimeCompat.sessionKey("jar", site)
        assertEquals(64, key.length)
        assertFalse(key.contains("old-secret"))
        assertNotEquals(key, SpiderRuntimeCompat.sessionKey("jar", site.copy(extension = "updated")))
        assertNotEquals(key, SpiderRuntimeCompat.sessionKey("jar", site.copy(spiderApi = "csp_Other")))
        assertNotEquals(key, SpiderRuntimeCompat.sessionKey("jar", site.copy(headers = mapOf("Authorization" to "new-secret"))))
        assertEquals("Aa".hashCode(), "BB".hashCode())
        assertNotEquals(SpiderRuntimeCompat.sessionKey("Aa", site), SpiderRuntimeCompat.sessionKey("BB", site))
    }

    @Test fun nativeSelectionUsesTheProcessBitnessAndNeverFeedsArmToX86() {
        val abis = listOf("arm64-v8a", "armeabi-v7a")
        assertEquals("armeabi-v7a", SpiderRuntimeCompat.selectAbi(abis, false))
        assertEquals("arm64-v8a", SpiderRuntimeCompat.selectAbi(abis, true))
        assertNull(SpiderRuntimeCompat.selectAbi(listOf("arm64-v8a"), false))
        assertEquals(listOf("lib/x86_64/libdemo.so"), SpiderRuntimeCompat.nativeEntries(listOf(
            "lib/x86_64/libdemo.so", "lib/arm64-v8a/libdemo.so", "lib/x86_64/../libbad.so",
            "lib/x86_64/sub/libbad.so", "lib/x86_64/not-library"), "x86_64"))
    }

    @Test fun translatedArmProcessChoosesItsExecutingArchitectureInsteadOfImagePreference() {
        val image = listOf("x86_64", "x86", "arm64-v8a", "armeabi-v7a")
        assertEquals("arm64-v8a", SpiderRuntimeCompat.selectProcessAbi(image,true,"aarch64"))
        assertEquals("armeabi-v7a", SpiderRuntimeCompat.selectProcessAbi(image,false,"armv7l"))
        assertEquals("x86_64", SpiderRuntimeCompat.selectProcessAbi(image,true,"x86_64"))
        assertNull(SpiderRuntimeCompat.selectProcessAbi(listOf("x86_64"),true,"aarch64"))
        assertNull(SpiderRuntimeCompat.selectProcessAbi(image,false,"aarch64"))
    }

    @Test fun optionalInitializerCannotSwallowWrappedFatalRuntimeErrors() {
        val fatal = OutOfMemoryError("synthetic")
        assertSame(fatal, SpiderInitPolicy.blocking(InvocationTargetException(fatal)))
    }

    @Test fun cleanupContinuesAfterPluginAndLinkageFailures() {
        val completed = mutableListOf<Int>()
        SpiderRuntimeCompat.cleanup(listOf({ throw IllegalStateException("destroy") },
            { completed.add(2); Unit }, { throw UnsatisfiedLinkError("native") },
            { completed.add(4); Unit }))
        assertEquals(listOf(2, 4), completed)
    }

    @Test fun wrappedFailuresDoNotRevealRequestUrlsOrAuthorization() {
        val secret = "private-value"
        val message = SpiderFailureDetails.message(InvocationTargetException(IllegalStateException(
            "failed https://example.org/private?token=$secret Authorization: Bearer $secret")))
        assertTrue(message.startsWith("IllegalStateException"))
        assertFalse(message.contains(secret))
        assertFalse(message.contains("https://"))
        val cookie = SpiderRuntimeCompat.failure(IllegalStateException("Cookie: session=$secret"))
        assertFalse(cookie.contains(secret))
    }

    @Test fun ipcRoundTripPreservesOpaqueMediaIdentifiersAndSessionPermission() {
        val film = Film("id", "title", "sub", "Series", "2026", "synopsis", R.drawable.photofilm_orbit,
            spiderVodId = "vod?opaque=one", playbackEpisodes = listOf(
                PlaybackEpisode(120, "第 120 集", listOf(PlaybackLine("spider-2", "线路二", "id?a=1&b=2")))))
        val restored = SpiderIpc.readFilm(SpiderIpc.film(film))
        val declared = site.copy(searchable=0,quickSearch=1)
        assertEquals(declared,SpiderIpc.readSite(SpiderIpc.site(declared)))
        assertEquals(film.spiderVodId, restored.spiderVodId)
        assertEquals(film.playbackEpisodes, restored.playbackEpisodes)
        val media = PlaybackMedia("https://example.org/main", headers = mapOf("Cookie" to "session=value"),
            alternateUris = listOf("https://example.org/backup"), declaredMime = "application/x-mpegURL")
        val output = (SpiderIpc.readPlayback(SpiderIpc.playback(media), false) as PlaybackResult.Ready).media
        assertEquals(media.uri, output.uri)
        assertEquals(media.headers, output.headers)
        assertEquals(media.alternateUris, output.alternateUris)
    }
}
