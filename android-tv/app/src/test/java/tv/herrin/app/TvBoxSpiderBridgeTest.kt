package tv.herrin.app

import com.github.catvod.utils.RuntimeModule
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.lang.reflect.InvocationTargetException

class TvBoxSpiderBridgeTest {
    private val site = TvBoxSite("测试站", true, key = "video", spiderApi = "csp_Demo")

    @Test fun missingProviderTypeIsNotMovieEvidenceAndDetailCanCorrectIt() {
        val row = """{"list":[{"vod_id":"1","vod_name":"穹顶之上","vod_year":"2026"}]}"""
        val spider = SpiderVodCodec.listing(row, site).single()
        val request = HerrinFilmIdentity(343700, "tv", listOf("穹顶之上"), 2026)
        val listed = SpiderIpc.readFilm(SpiderIpc.film(spider))
        assertTrue(listed.providerCategoryMissing)
        val offer = HerrinSourceMovie("node", HerrinSourceType.TVBOX_SPIDER,
            listed, TvBoxCategories.offerType(listed, request.mediaType))
        assertTrue(HerrinFilmIdentityMatch.matches(request, offer))
        assertFalse(HerrinFilmIdentityMatch.matches(request.copy(names = listOf("穹顶之下")), offer))
        assertEquals("tv", TvBoxCategories.offerType(TvBoxVodCodec.decode(row).single(), "tv"))
        val series = SpiderVodCodec.detail("""{"list":[{"vod_id":"1","type_name":"欧美剧"}]}""", listed)
        assertEquals("剧集", TvBoxCategories.checkedDetail(request, offer, series).film.category)
        val movie = SpiderVodCodec.detail("""{"list":[{"vod_id":"1","type_name":"动作电影"}]}""", listed)
        assertEquals("movie", TvBoxCategories.offerType(movie, "tv"))
        for (wrong in listOf(movie, series.copy(year = "1999"))) {
            try { TvBoxCategories.checkedDetail(request, offer, wrong); fail("conflicting detail") }
            catch (e: SourceCandidateFailure) { assertEquals(SourceSearchOutcome.NO_MATCH, e.outcome) }
        }
    }

    @Test fun unlabelledUrlsNeverInheritQualityFromThePreviousUrl() {
        val first = "https://video.example/2160p/movie.m3u8"
        val second = "https://video.example/preview.m3u8"
        val result = SpiderVodCodec.player("""{"url":["$first","$second"]}""", false) as PlaybackResult.Ready
        assertEquals(first, result.media.uri)
        assertEquals(listOf(second), result.media.alternateUris)
    }

    @Test fun originBoundCredentialsExcludeForeignAlternativeUrls() {
        val result = SpiderVodCodec.player("""{"url":["260p","https://video.example/preview.m3u8",
            "2160p","https://foreign.example/4k.m3u8","1080p","https://video.example/full.m3u8"],
            "header":{"Cookie":"fixture"}}""", false) as PlaybackResult.Ready
        assertEquals("https://video.example/full.m3u8", result.media.uri)
        assertEquals(listOf("https://video.example/preview.m3u8"), result.media.alternateUris)
        assertFalse(result.media.safeNotFoundFallback)
    }

    @Test fun usesHighestExplicitVariantWithPortableUserAgentOnly() {
        val raw = """{"url":["260p","https://preview.example/v.mp4","4K","https://cdn.example/v.mp4"],"header":{"user-agent":"fixture"}}"""
        val ready = SpiderVodCodec.player(raw, false) as PlaybackResult.Ready
        assertEquals("https://cdn.example/v.mp4", ready.media.uri)
        assertTrue(ready.media.headers.any { it.key.equals("User-Agent", true) && it.value == "fixture" })
        val bounded = SpiderVodCodec.player(raw.replace("user-agent", "Cookie"), false) as PlaybackResult.Ready
        assertEquals("https://preview.example/v.mp4", bounded.media.uri)
    }

    @Test fun `reflection errors surface the actual failing Spider dependency`() {
        val nested = InvocationTargetException(IllegalStateException("guard initialization unavailable"))
        assertEquals("IllegalStateException：guard initialization unavailable",
            SpiderFailureDetails.message(nested))
    }

    @Test fun `init follows pinned reference loader and propagates failed bootstrap`() {
        val harmless = InvocationTargetException(IllegalStateException("optional bootstrap unavailable"))
        assertEquals(harmless.targetException, SpiderInitPolicy.blocking(harmless))
        assertEquals(null, SpiderInitPolicy.blocking(ClassNotFoundException("optional Init")))
        val missing = RuntimeModule.MissingException(RuntimeModule.QUICKJS)
        assertEquals(missing, SpiderInitPolicy.blocking(InvocationTargetException(missing)))
    }

    @Test fun `site metadata retains external jar and extension without execution`() {
        val parsed = TvBoxConfigParser.parse("""
            {"spider":"https://example.org/plugin.jpg;md5;0123456789abcdef0123456789abcdef",
             "sites":[{"key":"video","name":"测试站","type":3,"api":"csp_Demo",
             "ext":{"siteUrl":"https://example.org/"}}]}
        """.trimIndent(), "https://example.org/tv") as TvBoxConfig.Single
        assertEquals("csp_Demo", parsed.sites.single().spiderApi)
        assertEquals("video", parsed.sites.single().key)
        assertTrue(parsed.sites.single().extension.contains("siteUrl"))
        assertTrue(parsed.spiderJar!!.contains(";md5;"))
    }

    @Test fun `spider home becomes stable film with opaque vod id`() {
        val film = SpiderVodCodec.listing("""{"list":[{"vod_id":"ID?x=1&y=2", "vod_name":"影集"}]}""", site).single()
        assertEquals("ID?x=1&y=2", film.spiderVodId)
        assertEquals("影集", film.title)
        assertTrue(film.playbackEpisodes.isEmpty())
    }

    @Test fun `spider detail preserves opaque identifiers rather than rejecting non HTTP`() {
        val film = SpiderVodCodec.listing("""{"list":[{"vod_id":"37","vod_name":"影片"}]}""", site).single()
        val detailed = SpiderVodCodec.detail("""{"list":[{"vod_play_from":"A${'$'}${'$'}${'$'}B",
             "vod_play_url":"第一集${'$'}token-A#第二集${'$'}token-B${'$'}${'$'}${'$'}正片${'$'}opaque-id"}]}""", film)
        assertEquals(2, detailed.playbackEpisodes.size)
        assertEquals("token-A", detailed.playbackEpisodes[0].lines[0].uri)
        assertEquals("第一集", detailed.playbackEpisodes[0].title)
        assertEquals("第二集", detailed.playbackEpisodes[1].title)
        assertEquals("opaque-id", detailed.playbackEpisodes[0].lines[1].uri)
        assertEquals("B", detailed.playbackEpisodes[0].lines[1].title)
        assertEquals(listOf("第一集", "第二集"), detailed.playbackEpisodes.episodesOnLine("spider-0").map { it.title })
        val restored = SpiderIpc.readFilm(SpiderIpc.film(detailed))
        val alternate = restored.playbackEpisodes.episodesOnLine("spider-1").single()
        assertEquals("正片", alternate.title)
        assertEquals("opaque-id", alternate.lines.single().uri)
    }

    @Test fun `spider detail enriches missing poster and metadata without changing opaque identifiers`() {
        val original = SpiderVodCodec.listing("""{"list":[{"vod_id":"opaque-3","vod_name":"真实影视"}]}""", site).single()
        assertEquals(null, original.artworkUrl)
        val enriched = SpiderVodCodec.detail("""{"list":[{
            "vod_pic":"https://images.example.org/actual-cover.webp",
            "vod_year":"2026", "vod_remarks":"更新至十二集", "type_name":"电视剧",
            "vod_play_from":"原画", "vod_play_url":"第一集${'$'}token?sig=a${'$'}b#第二集${'$'}token-2"
        }]}""", original)
        assertEquals("opaque-3", enriched.spiderVodId)
        assertEquals("https://images.example.org/actual-cover.webp", enriched.artworkUrl)
        assertEquals("2026", enriched.year)
        assertEquals("更新至十二集", enriched.subtitle)
        assertEquals("剧集", enriched.category)
        assertEquals("第一集", enriched.playbackEpisodes[0].title)
        assertEquals("token?sig=a${'$'}b", enriched.playbackEpisodes[0].lines.single().uri)
        assertEquals("第二集", enriched.playbackEpisodes[1].title)
    }

    @Test fun `invalid detail artwork cannot replace a verified listing poster`() {
        val original = SpiderVodCodec.listing("""{"list":[{
            "vod_id":"1", "vod_name":"影片", "vod_pic":"https://images.example.org/original.jpg"
        }]}""", site).single()
        val enriched = SpiderVodCodec.detail("""{"list":[{
            "vod_pic":"javascript:alert(1)", "vod_play_url":"only-opaque-id"
        }]}""", original)
        assertEquals(original.artworkUrl, enriched.artworkUrl)
        assertEquals("第 1 集", enriched.playbackEpisodes.single().title)
        assertEquals("only-opaque-id", enriched.playbackEpisodes.single().lines.single().uri)
    }

    @Test fun `player result accepts media url and bounded playback headers`() {
        val response = SpiderVodCodec.player("""{"parse":0,"url":"https://video.example/movie.m3u8",
          "header":{"Referer":"https://example.org/","User-Agent":"Test","Bad Header":"discard"}}""", false)
        assertTrue(response is PlaybackResult.Ready)
        val media = (response as PlaybackResult.Ready).media
        assertEquals("https://video.example/movie.m3u8", media.uri)
        assertEquals("https://example.org/", media.headers["Referer"])
        assertFalse(media.headers.containsKey("Bad Header"))
    }

    @Test fun `player supports CatVod quality pairs and VTT SRT sidecars without local paths`() {
        val result = SpiderVodCodec.player("""{
            "parse":0,
            "url":["不支持","javascript:alert(1)","高清","https://media.example.org/hi.m3u8"],
            "subs":[
              {"url":"https://media.example.org/zh.vtt","name":"简体中文","lang":"zh-CN","format":"text/vtt"},
              {"url":"https://media.example.org/sub.srt","name":"English","lang":"en","format":"application/x-subrip"},
              {"url":"file:///private.vtt","name":"本地不可用","lang":"en","format":"text/vtt"}
            ]
        }""", false)
        assertTrue(result is PlaybackResult.Ready)
        val media = (result as PlaybackResult.Ready).media
        assertEquals("https://media.example.org/hi.m3u8", media.uri)
        assertEquals(2, media.subtitles.size)
        assertEquals("zh-cn", media.subtitles[0].language)
        assertEquals("简体中文", media.subtitles[0].title)
        assertEquals("application/x-subrip", media.subtitles[1].mimeType)
        val acrossProcess = SpiderIpc.readPlayback(SpiderIpc.playback(media), false)
        assertEquals(media, (acrossProcess as PlaybackResult.Ready).media)
    }

    @Test fun `player upgrades the provider preview to a higher offered quality and preserves fallback`() {
        val chosen = SpiderVodCodec.player("""{
            "parse":0, "url":{"values":[
                {"n":"低画质","v":"http://video.example/low.m3u8"},
                {"n":"高清","v":"https://video.example/hd.m3u8"}
            ],"position":0}
        }""", false)
        assertEquals("https://video.example/hd.m3u8", (chosen as PlaybackResult.Ready).media.uri)
        val withHttp = SpiderVodCodec.player("""{
            "url":{"values":[
                {"n":"低画质","v":"http://video.example/low.m3u8"},
                {"n":"高清","v":"https://video.example/hd.m3u8"}
            ],"position":0}
        }""", true)
        assertEquals("https://video.example/hd.m3u8", (withHttp as PlaybackResult.Ready).media.uri)
        assertEquals(listOf("http://video.example/low.m3u8"), withHttp.media.alternateUris)
        assertTrue(withHttp.media.allowHttpRedirects)
        val decoded = SpiderIpc.readPlayback(SpiderIpc.playback(withHttp.media), true)
        assertEquals(withHttp.media, (decoded as PlaybackResult.Ready).media)
    }

    @Test fun `quality upgrades keep media credentials on the provider selected origin`() {
        val media = (SpiderVodCodec.player("""{
            "header":{"Cookie":"fixture"},
            "url":["200p","https://media.example.org/preview.m3u8",
                   "2160p","https://other.example.org/4k.m3u8",
                   "1080p","https://media.example.org/full.m3u8"]
        }""", false) as PlaybackResult.Ready).media
        assertEquals("https://media.example.org/full.m3u8", media.uri)
        assertEquals("fixture", media.headers["Cookie"])
        assertFalse(media.safeNotFoundFallback)
    }

    @Test fun `unknown proxy default yields to a labelled full stream but not to a second preview`() {
        fun resolve(quality: String) = (SpiderVodCodec.player("""{
            "url":{"values":[{"n":"默认","v":"https://video.example/stream"},
                {"n":"$quality","v":"https://video.example/other.m3u8"}],"position":0}
        }""", false) as PlaybackResult.Ready).media.uri
        assertEquals("https://video.example/other.m3u8", resolve("1080p"))
        assertEquals("https://video.example/other.m3u8", resolve("原画"))
        assertEquals("https://video.example/stream", resolve("200p"))
        val result = org.json.JSONObject("""{"url":["200p","https://video.example/preview",
            "2160p","https://third.example/4k","1080p","https://video.example/full"]}""")
        assertEquals(listOf("https://video.example/full", "https://video.example/preview"),
            SpiderVodCodec.parsedUrls(result.get("url"), "", allowHttp = false, hasHeaders = true))
        assertEquals("https://video.example/preview",
            tv.herrin.app.fongmi.parse.Result.fromObject(result).url.v())
    }

    @Test fun `source summaries remove literal HTML entities`() {
        assertEquals("灵境行者 改编动画 & 原创",
            SourceText.synopsis("<p>灵境行者&nbsp;&amp;nbsp;改编动画 &amp; 原创</p>"))
    }

    @Test fun `prefer explicitly supplied high resolution backdrop`() {
        val film = SpiderVodCodec.listing("""{"list":[{"vod_id":"x","vod_name":"影片",
            "vod_pic":"https://site.example/cover.jpg",
            "vod_pic_slide":"https://site.example/hero.jpg"}]}""", site).single()
        assertEquals("https://site.example/hero.jpg", film.backdropUrl)
    }

    @Test fun `browser parsing flags block web parse even with direct-looking URL`() {
        assertTrue(SpiderVodCodec.player("""{"jx":1,"url":"https://example.org/watch"}""", false)
            is PlaybackResult.Unavailable)
        assertEquals("https://media.example.org/film.m3u8",
            (SpiderVodCodec.player("""{"parse":1,"url":"https://media.example.org/film.m3u8"}""", false)
                as PlaybackResult.Ready).media.uri)
    }

    @Test fun `player result cannot silently pass web page or http without consent`() {
        assertTrue(SpiderVodCodec.player("""{"parse":1,"url":"https://example.org/watch"}""", false) is PlaybackResult.Unavailable)
        assertTrue(SpiderVodCodec.player("""{"parse":0,"url":"http://example.org/film.mp4"}""", false) is PlaybackResult.Unavailable)
        assertTrue(SpiderVodCodec.player("""{"parse":0,"url":"http://example.org/film.mp4"}""", true) is PlaybackResult.Ready)
    }


    @Test fun `declared HLS allows signed extensionless media without enabling webpage parsing`() {
        val signed = SpiderVodCodec.player("""{
            "parse":1, "format":"application/vnd.apple.mpegurl",
            "url":"https://video.example.org/secure/play?id=42&sig=test"
        }""", false)
        assertTrue(signed is PlaybackResult.Ready)
        assertEquals("https://video.example.org/secure/play?id=42&sig=test",
            (signed as PlaybackResult.Ready).media.uri)
        assertEquals(PlaybackFormatRetry.HLS, signed.media.declaredMime)
        val webpage = SpiderVodCodec.player("""{
            "parse":1, "url":"https://video.example.org/secure/play?id=42"
        }""", false)
        assertTrue(webpage is PlaybackResult.Unavailable)
        assertTrue(SpiderVodCodec.player("""{
            "jx":1, "format":"text/html", "url":"https://video.example.org/watch"
        }""", false) is PlaybackResult.Unavailable)
    }

    @Test fun `spider playback accepts a single url array and direct url arrays`() {
        val one = SpiderVodCodec.player("""{
            "url":["https://video.example.org/primary.m3u8"]
        }""", false)
        assertEquals("https://video.example.org/primary.m3u8",
            (one as PlaybackResult.Ready).media.uri)
        val many = SpiderVodCodec.player("""{
            "url":["https://video.example.org/a.mp4","https://video.example.org/b.mp4"]
        }""", false)
        assertEquals(listOf("https://video.example.org/b.mp4"),
            (many as PlaybackResult.Ready).media.alternateUris)
    }

    @Test fun `catalog fallback visits film categories after empty home and failed category`() {
        val visited = mutableListOf<String>()
        val films = SpiderCatalogBrowser.browse(site,
            home = { """{"class":[{"type_id":"1","type_name":"片单"},
                {"type_id":"2","type_name":"电视剧"},{"type_id":"3","type_name":"电影"}]}""" },
            homeVideos = { "" }, category = { id ->
                visited += id
                if (id == "2") throw IllegalStateException("分类暂不可用")
                if (id == "3") """{"list":[{"vod_id":"film-3","vod_name":"真实目录条目"}]}"""
                else """{"list":[]}"""
            })
        assertEquals(listOf("2", "3"), visited)
        assertEquals("film-3", films.single().spiderVodId)
    }

    @Test fun `catalog fallback survives first home exception`() {
        val films = SpiderCatalogBrowser.browse(site,
            home = { filter ->
                if (filter) throw IllegalArgumentException("home filter unsupported")
                """{"list":[{"vod_id":"backup","vod_name":"备用首页"}]}"""
            }, homeVideos = { "" }, category = { error("not needed") })
        assertEquals("备用首页", films.single().title)
    }

    @Test fun `empty home publishes a usable empty catalog after all ordered hooks`() {
        val calls = mutableListOf<String>()
        assertTrue(SpiderCatalogBrowser.browse(site,
            home = { filter -> calls += "home:$filter"; "" },
            homeVideos = { calls += "video"; "" }, category = { error("no categories") }).isEmpty())
        assertEquals(listOf("home:true", "video", "home:false"), calls)
    }

    @Test fun `home video hook always runs and takes precedence as in FongMi`() {
        val calls = mutableListOf<String>()
        val films = SpiderCatalogBrowser.browse(site,
            home = { calls += "home"; """{"list":[{"vod_id":"home","vod_name":"首页"}]}""" },
            homeVideos = { calls += "video"; """{"list":[{"vod_id":"video","vod_name":"推荐"}]}""" },
            category = { error("not needed") })
        assertEquals(listOf("home", "video"), calls)
        assertEquals("video", films.single().spiderVodId)
    }

    @Test fun `search distinguishes empty body from an explicit empty results list`() {
        assertEquals(0, SpiderVodCodec.searchRoot("""{"list":[]}""").getJSONArray("list").length())
        for ((payload, expected) in listOf("" to "SOURCE_EMPTY_RESPONSE", "no" to "SOURCE_RESPONSE_INVALID",
            "{}" to "SOURCE_INTERFACE_ERROR", """{"code":401}""" to "SOURCE_AUTH_REQUIRED",
            """{"code":403}""" to "SOURCE_ACCESS_DENIED", """{"code":419}""" to "SOURCE_SESSION_EXPIRED")) {
            try { SpiderVodCodec.searchRoot(payload); fail("must reject $expected") }
            catch (error: IllegalStateException) { assertTrue(error.message.orEmpty().startsWith(expected)) }
        }
    }

    @Test fun `FongMi first page dispatch reaches paginated-only Spider implementation`() {
        val paged = object : com.github.catvod.crawler.Spider() {
            override fun searchContent(key: String, quick: Boolean, pg: String): String {
                assertEquals("授权片名", key)
                assertFalse(quick)
                assertEquals("1", pg)
                return """{"list":[{"vod_id":"one","vod_name":"授权片名"}]}"""
            }
        }
        assertEquals("one", SpiderVodCodec.listing(paged.searchContent("授权片名", false), site).single().spiderVodId)
        paged.js.close()
    }

    @Test fun `only declared quick mode may follow a blank normal entry point`() {
        val calls=mutableListOf<Boolean>()
        val result=SpiderSearchInvocation.execute(true) { quick ->
            calls+=quick
            if(quick) """{"list":[{"vod_id":"authorized","vod_name":"授权片名"}]}""" else ""
        }
        assertEquals(listOf(false,true),calls)
        assertTrue(result.quick)
        assertEquals("authorized",SpiderVodCodec.listing(result.body,site).single().spiderVodId)
        for(body in listOf("""{"list":[]}""", """{"code":401}""", "invalid")) {
            var count=0
            val unchanged=SpiderSearchInvocation.execute(true) { count++; body }
            assertEquals(1,count)
            assertEquals(body,unchanged.body)
        }
        var count=0
        SpiderSearchInvocation.execute(false) { count++; "" }
        assertEquals(1,count)
    }

    @Test fun `native guard filename matches ABI specific library name`() {
        assertEquals("assets/ftyguard_v8.so", SpiderNativeLibraryPlan.assetForAbi("arm64-v8a"))
        assertEquals("assets/ftyguard_v7.so", SpiderNativeLibraryPlan.assetForAbi("armeabi-v7a"))
        assertEquals(null, SpiderNativeLibraryPlan.assetForAbi("x86_64"))
        assertEquals("libftyguard_v8.so",
            SpiderNativeLibraryPlan.filenameForAsset("assets/ftyguard_v8.so"))
    }
}
