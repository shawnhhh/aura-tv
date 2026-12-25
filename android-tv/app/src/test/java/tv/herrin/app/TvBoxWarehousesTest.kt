package tv.herrin.app

import org.junit.Assert.*
import org.junit.Test

class TvBoxWarehousesTest {
    @Test fun booleanWarehouseFlagsPreserveIndependentSearchAndRuntimeConsentForAll50Sites() {
        val root = "https://example.test/box.json"
        val sites = (0 until 50).joinToString(",") { n ->
            val api = if (n < 25) "https://example.test/provider/$n" else "csp_Fixture$n"
            """{"key":"k$n","name":"n$n","api":"$api","searchable":${n >= 18}}"""
        }
        val md5 = "a".repeat(32)
        val cfg = TvBoxConfigParser.parse("""{"spider":"./shared.jar;md5;$md5","sites":[$sites]}""", root) as TvBoxConfig.Single
        fun counts(consent: String) = cfg.sites.groupingBy {
            HerrinDiscoveryNodes.eligibility(it, cfg, root, TvBoxSpiderPolicy.Grants(root, emptySet(), root, consent))
        }.eachCount()
        assertEquals(18, counts("").getValue(HerrinDiscoveryNodes.Eligibility.SEARCH_DISABLED))
        assertEquals(7, counts("").getValue(HerrinDiscoveryNodes.Eligibility.CMS))
        assertEquals(25, counts("").getValue(HerrinDiscoveryNodes.Eligibility.RUNTIME_UNAPPROVED))
        assertEquals(25, counts(requireNotNull(cfg.spiderJar)).getValue(HerrinDiscoveryNodes.Eligibility.PINNED_JAVA))
    }

    @Test fun exactWarehouseGrantsSurviveScriptApprovalAndKeepForeignOrChangedCodeOut() {
        val root = "https://example.test/list"
        val warehouse = "https://example.test/box"
        val jar = "https://example.test/plugin;md5;" + "a".repeat(32)
        val java = TvBoxSite("Java", true, spiderApi = "csp_Example")
        val script = TvBoxSite("Script", true, scriptApi = "https://example.test/script.js", key = "script")
        val config = TvBoxConfig.Single(listOf(java, script), emptyList(), true, spiderJar = jar)
        val key = requireNotNull(TvBoxSpiderPolicy.grantKey(root, warehouse, jar))
        val scriptKey = requireNotNull(TvBoxSpiderPolicy.grantKey(root, warehouse, TvBoxSpiderPolicy.runtimeIdentity(script, config)))
        val grants = TvBoxSpiderPolicy.Grants(root, setOf(key, scriptKey))
        fun eligible(site: TvBoxSite, owner: TvBoxConfig.Single = config, origin: String = warehouse) =
            HerrinDiscoveryNodes.eligibility(site, owner, origin, grants)
        assertEquals(HerrinDiscoveryNodes.Eligibility.PINNED_JAVA, eligible(java))
        assertEquals(HerrinDiscoveryNodes.Eligibility.APPROVED_SCRIPT, eligible(script))
        assertEquals(HerrinDiscoveryNodes.Eligibility.RUNTIME_UNAPPROVED, eligible(java, origin = "$warehouse/other"))
        assertEquals(HerrinDiscoveryNodes.Eligibility.RUNTIME_UNAPPROVED, eligible(java, config.copy(spiderJar = jar.replace("a".repeat(32), "b".repeat(32)))))
        assertEquals(HerrinDiscoveryNodes.Eligibility.INACTIVE_SCRIPT, eligible(script.copy(extension = "different")))
        assertEquals(HerrinDiscoveryNodes.Eligibility.SEARCH_DISABLED, eligible(java.copy(searchable = 0)))
        assertEquals(HerrinDiscoveryNodes.Eligibility.RUNTIME_UNPINNED, eligible(java, config.copy(spiderJar = jar.substringBefore(';'))))
        assertFalse(TvBoxSpiderPolicy.Grants(root, emptySet(), root, jar).approves(warehouse, jar))
    }

    @Test fun redirectedRelativeWarehousesAndJarsKeepTheirRealOrigin() {
        val origin = "https://config.example/actual/config.json"
        val list = TvBoxConfigParser.parse("""{"urls":[{"name":"Relative","url":"../box.json"}]}""",origin) as TvBoxConfig.Warehouses
        assertEquals("https://config.example/box.json",list.entries.single().url)
        val single = TvBoxConfigParser.parse("""{"spider":"./engine.jar;md5;original","sites":[{"name":"Java","api":"csp_Real"},{"name":"Script","api":"./rule.js"}]}""",origin) as TvBoxConfig.Single
        assertEquals("https://config.example/actual/engine.jar;md5;original",single.spiderJar)
        assertEquals("csp_Real",single.sites.first().spiderApi)
        assertNull(single.sites.first().apiUrl)
        assertEquals("https://config.example/actual/rule.js",single.sites.last().scriptApi)
    }
    @Test fun manualWarehouseConsentIsExplicitAndFormatErrorsAreNotReportedAsHttpDenial(): Unit = kotlinx.coroutines.runBlocking {
        val repo = TvBoxConfigRepository()
        assertTrue((repo.load("not a URL", true) as TvBoxConfig.Error).reason.startsWith("WAREHOUSE_URL_INVALID"))
        assertTrue((repo.load("http://www.饭太硬.net/tv", false) as TvBoxConfig.Error).reason.startsWith("WAREHOUSE_HTTP_NOT_ALLOWED"))
        okhttp3.mockwebserver.MockWebServer().use { server ->
            repeat(2) { server.enqueue(okhttp3.mockwebserver.MockResponse().setBody("""{"sites":[{"name":"原创节点","api":"csp_Fixture"}]}""")) }
            server.start()
            val url = server.url("/tv").toString()
            assertTrue(repo.loadUserWarehouse(url) is TvBoxConfig.Single)
            assertTrue(repo.load(url, true) is TvBoxConfig.Single)
            assertEquals(2, server.requestCount)
            repeat(2) { val request = server.takeRequest(); assertNull(request.getHeader("Authorization")); assertNull(request.getHeader("Cookie")) }
        }
    }

    @Test fun autoProbeReservesTimeForSpiderAfterSeveralCmsTimeouts() {
        assertEquals(6_000L, TvBoxAutoScanPolicy.timeoutMs(0, 0, true, false))
        assertEquals(3_000L, TvBoxAutoScanPolicy.timeoutMs(9_000, 9_000, true, false))
        assertNull(TvBoxAutoScanPolicy.timeoutMs(12_000, 12_000, true, false))
        assertEquals(20_000L, TvBoxAutoScanPolicy.timeoutMs(12_000, 12_000, true, true))
        assertEquals(5_000L, TvBoxAutoScanPolicy.timeoutMs(40_000, 12_000, true, true))
        assertNull(TvBoxAutoScanPolicy.timeoutMs(45_000, 12_000, true, true))
    }

    @Test fun autoProbeWithoutSpiderUsesCmsBudgetWithoutRepeatedNativeCrash() {
        assertEquals(6_000L, TvBoxAutoScanPolicy.timeoutMs(20_000, 20_000, false, false))
        assertTrue(TvBoxAutoScanPolicy.isSpiderProcessCrash("站点：Spider 子进程异常退出；主界面仍可使用"))
        assertFalse(TvBoxAutoScanPolicy.isSpiderProcessCrash("Spider 下载返回 HTTP 404"))
        assertFalse(TvBoxAutoScanPolicy.isSpiderProcessCrash("Spider 网络读取超时"))
    }

    @Test fun lastWorkingSpiderSiteIsTriedBeforeSlowCmsSites() {
        val cms = (1..9).map { TvBoxSite("CMS $it", false,
            apiUrl = "https://example.org/cms/$it", key = "cms$it") }
        val spider = TvBoxSite("影视", true, key = "movie", spiderApi = "csp_Real")
        val config = TvBoxConfig.Single(cms + spider, emptyList(), true,
            spiderJar = "https://example.org/engine.jar;md5;0123456789abcdef0123456789abcdef")
        val id = TvBoxAutoSites.identity(spider, config.spiderJar)
        val ordered = TvBoxAutoSites.candidates(config, id)
        assertEquals("movie", ordered.first().key)
        assertEquals(9, ordered.size) // The 9th CMS is outside the bounded fallback.
        assertEquals(1, ordered.count { it.key == "movie" })
        assertEquals("cms1", ordered[1].key)
    }

    @Test fun changedSpiderBinaryNeverReusesTheOldPreferenceOrTrust() {
        val spider = TvBoxSite("影视", true, key = "movie", spiderApi = "csp_Real")
        val firstJar = "https://example.org/engine.jar;md5;0123456789abcdef0123456789abcdef"
        val changedJar = "https://example.org/engine.jar;md5;fedcba9876543210fedcba9876543210"
        val cms = TvBoxSite("CMS", false, apiUrl = "https://example.org/cms", key = "cms")
        val oldId = TvBoxAutoSites.identity(spider, firstJar)
        val newConfig = TvBoxConfig.Single(listOf(cms, spider), emptyList(), true, spiderJar = changedJar)
        assertEquals(listOf("cms", "movie"), TvBoxAutoSites.candidates(newConfig, oldId).map { it.key })
        assertNotEquals(oldId, TvBoxAutoSites.identity(spider, changedJar))
        assertFalse(TvBoxSpiderPolicy.mayRun(false, "https://example.org/tv", changedJar,
            "https://example.org/tv", firstJar))
    }

    @Test fun stalePreferredSiteFallsBackToOriginalPriorityAndSkipsDuplicates() {
        val spider = TvBoxSite("片单测试", true, key = "list", spiderApi = "csp_List")
        val playable = TvBoxSite("电影站", true, key = "film", spiderApi = "csp_Film")
        val config = TvBoxConfig.Single(listOf(spider, playable), emptyList(), true)
        val candidates = TvBoxAutoSites.candidates(config, "expired-preference")
        assertEquals(listOf("film", "list"), candidates.map { it.key })
        val preferred = TvBoxAutoSites.identity(spider, config.spiderJar)
        assertEquals(listOf("list", "film"), TvBoxAutoSites.candidates(config, preferred).map { it.key })
    }

    @Test fun previouslyWorkingCmsSkipsEarlierSlowCmsOnNextLaunch() {
        val cms = (1..4).map { TvBoxSite("CMS $it", false,
            apiUrl = "https://example.org/api/$it", key = "cms$it") }
        val config = TvBoxConfig.Single(cms, emptyList(), false)
        val id = TvBoxAutoSites.identity(cms.last(), config.spiderJar)
        assertEquals(listOf("cms4", "cms1", "cms2", "cms3"),
            TvBoxAutoSites.candidates(config, id).map { it.key })
    }

    @Test fun spiderOnlyAutoRunsAfterApplyOrWithExactPreviouslyTrustedJar() {
        val source = "http://www.饭太硬.net/tv"
        val oldJar = "https://example.org/spider.jar;md5;0123456789abcdef0123456789abcdef"
        val newJar = "https://example.org/spider.jar;md5;fedcba9876543210fedcba9876543210"
        assertTrue(TvBoxSpiderPolicy.mayRun(true, source, newJar, "", ""))
        assertTrue(TvBoxSpiderPolicy.mayRun(false, source, oldJar, source, oldJar))
        assertFalse(TvBoxSpiderPolicy.mayRun(false, source, newJar, source, oldJar))
        assertFalse(TvBoxSpiderPolicy.mayRun(false, "https://another.example/tv", oldJar, source, oldJar))
        assertFalse(TvBoxSpiderPolicy.mayRun(false, source, oldJar, "", ""))
    }

    @Test fun acceptsChineseIdnAndRejectsNonNetworkAndCredentialUrls() {
        assertEquals("http://www.xn--sss604efuw.net/tv", TvBoxUrl.normalize("http://www.饭太硬.net/tv", true))
        assertNull(TvBoxUrl.normalize("http://www.饭太硬.net/tv"))
        assertEquals("https://example.com/catalog.json", TvBoxUrl.normalize("HTTPS://EXAMPLE.COM/catalog.json"))
        for (bad in listOf("file:///tmp/config", "javascript:alert(1)", "https://u:p@example.org/a",
                "https://example.org/#fragment", "https://example.org:invalid/a", "https://bad.example/a\\b")) {
            assertNull("unsafe URL $bad", TvBoxUrl.normalize(bad, true))
        }
    }

    @Test fun parsesMultiwarehouseAndSkipsInvalidDuplicates() {
        val config = TvBoxConfigParser.parse("""{
          "urls": [
            {"name":"饭太硬", "url":"http://www.饭太硬.net/tv"},
            {"name":"测试仓", "url":"https://media.example.org/box.json"},
            {"name":"重复", "url":"https://media.example.org/box.json"},
            {"name":"危险文件", "url":"file:///sdcard/secret"},
            {"name":"空地址"}
          ]
        }""", "https://example.org/root") as TvBoxConfig.Warehouses
        assertEquals(2, config.entries.size)
        assertEquals(3, config.ignored)
        assertEquals("饭太硬", config.entries.first().name)
        assertTrue(config.entries.first().url.startsWith("http://www.xn--"))
    }

    @Test fun parsesSingleWarehouseWithoutExecutingExternalEngines() {
        val config = TvBoxConfigParser.parse("""{
          "spider":"https://evil.example.org/engine.jar",
          "sites": [{"key":"news", "name":"影视站", "api":"csp_A"}, {"name":"公开演示"}],
          "lives": [{"name":"我授权的直播", "url":"https://mine.example.org/tv.m3u"},
                    {"name":"不安全 HTTP", "url":"http://untrusted.example.org/tv.m3u"},
                    {"name":"聚合文本", "url":"https://other.example.org/live.txt"}]
        }""", "https://example.org/one") as TvBoxConfig.Single
        assertEquals(2, config.sites.size)
        assertTrue(config.hasExternalEngine)
        assertEquals("https://mine.example.org/tv.m3u", config.lives[0].playlistUrl)
        assertNull(config.lives[1].playlistUrl)
        assertNull(config.lives[2].playlistUrl)
    }

    @Test fun drpyJavascriptRulesAreNotMisidentifiedAsCmsCatalogs() {
        val config = TvBoxConfigParser.parse("""{"sites":[
            {"name":"JS站","api":"https://example.org/drpy2.min.js"},
            {"name":"CMS站","api":"http://example.org/api.php"},
            {"name":"爬虫站","api":"csp_Guard"}
        ]}""", "https://example.org") as TvBoxConfig.Single
        assertEquals("https://example.org/drpy2.min.js", config.sites[0].scriptApi)
        assertNull(config.sites[0].apiUrl)
        assertTrue(config.sites[0].needsAdapter)
        assertEquals("http://example.org/api.php", config.sites[1].apiUrl)
        assertEquals("csp_Guard", config.sites[2].spiderApi)
    }

    @Test fun recognizesHerrinCatalogButDoesNotConfuseOtherFormats() {
        val own = TvBoxConfigParser.parse("""{"version":1,"items":[{},{}]}""", "https://mine.example.org/catalog")
        assertEquals(2, (own as TvBoxConfig.HerrinCatalog).count)
        assertTrue(TvBoxConfigParser.parse("<html>blocked</html>", "https://example.org") is TvBoxConfig.Error)
        assertTrue(TvBoxConfigParser.parse("{}", "https://example.org") is TvBoxConfig.Error)
        assertTrue(TvBoxConfigParser.parse("""{"urls":"bad"}""", "https://example.org") is TvBoxConfig.Error)
    }

    @Test fun limitsEntriesToOneHundredAndTruncatesNames() {
        val body = (0 until 120).joinToString(",") { """{"name":"${"很".repeat(80)}", "url":"https://example.org/$it"}""" }
        val result = TvBoxConfigParser.parse("""{"urls":[$body]}""", "https://example.org") as TvBoxConfig.Warehouses
        assertEquals(100, result.entries.size)
        assertEquals(20, result.ignored)
        assertEquals(48, result.entries.first().name.length)
    }
    @Test fun initialSelectionKeepsDeclaredOrderAndNeverImpliesSpiderAuthorization() {
        val spider = TvBoxSite("First",true,key="first",spiderApi="csp_Fixture")
        val cms = TvBoxSite("Second",false,"https://cms.invalid/api",key="second")
        val config = TvBoxConfig.Single(listOf(spider,cms),emptyList(),true,spiderJar="https://jar.invalid/site.jar")
        assertSame(spider,TvBoxAutoSites.initialSelection(config,""))
        assertSame(cms,TvBoxAutoSites.initialSelection(config,TvBoxAutoSites.identity(cms,config.spiderJar)))
        assertFalse(TvBoxSpiderPolicy.mayRun(false,"https://root.invalid/box",config.spiderJar!!,"",""))
    }
}
