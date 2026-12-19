package tv.herrin.app

import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.*
import org.junit.Test

class LanSourceImportTest {
    @Test fun runtimeReviewIsExactToSavedImportChildAndChecksum() {
        val context = androidx.test.platform.app.InstrumentationRegistry.getInstrumentation().targetContext
        val prefs = context.getSharedPreferences("herrin", 0)
        val before = prefs.all
        try {
            val store = LanSourceImport(context)
            val root = "https://controlled.invalid/root.json"
            val child = "https://controlled.invalid/child.json"
            val first = store.save(root)
            val jar = "https://controlled.invalid/runtime.jar;md5;" + "1".repeat(32)
            val sites = listOf(TvBoxSite("one", true, key = "one", spiderApi = "csp_Fixture"),
                TvBoxSite("two", true, key = "two", spiderApi = "csp_Fixture"),
                TvBoxSite("disabled", true, key = "disabled", spiderApi = "csp_Fixture", searchable = 0,
                    jar = jar.replace("1".repeat(32), "0".repeat(32))))
            val config = TvBoxConfig.Single(sites, emptyList(), true, spiderJar = jar)
            assertNull(store.runtimeConfirmation(first.id, child, config))
            assertTrue(store.activate(first.id))
            val review = requireNotNull(store.runtimeConfirmation(first.id, child, config))
            assertEquals(listOf(jar), review.pinnedJars)
            assertTrue(store.reviewRuntime(review, true))
            val grants = Preferences(context).tvBoxRuntimeGrants(root)
            assertTrue(grants.approves(child, jar))
            assertFalse(grants.approves(root, jar))
            assertEquals(2, HerrinDiscoveryNodes.executable(config, child, grants).size)
            val changed = jar.replace("1".repeat(32), "2".repeat(32))
            val nextReview = requireNotNull(store.runtimeConfirmation(first.id, child, config.copy(spiderJar = changed)))
            store.save("https://controlled.invalid/new.json")
            assertFalse(store.reviewRuntime(nextReview, true))
            assertFalse(Preferences(context).tvBoxRuntimeGrants(root).approves(child, changed))
        } finally {
            val edit = prefs.edit().clear()
            before.forEach { (key, value) -> when (value) {
                is String -> edit.putString(key, value)
                is Boolean -> edit.putBoolean(key, value)
                is Int -> edit.putInt(key, value)
                is Long -> edit.putLong(key, value)
                is Float -> edit.putFloat(key, value)
                is Set<*> -> { @Suppress("UNCHECKED_CAST") edit.putStringSet(key, value as Set<String>) }
            } }
            edit.commit()
        }
    }

    @Test fun failedCandidatePreservesWorkingRootAndTrustAndSuccessfulActivationSurvivesRestart() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val prefs = context.getSharedPreferences("herrin", 0)
        val before = prefs.all
        try {
            prefs.edit().putString("tvbox_warehouse_url", "https://original.invalid/box")
                .putString("tvbox_trusted_spider_root", "https://original.invalid/box")
                .putString("tvbox_trusted_spider_jar", "old.jar;md5;123").commit()
            val store = LanSourceImport(context)
            val url = AdditionalServiceConfigs.sourceAddress("http://www.饭太硬.net/tv")
            val pending = store.save(url)
            assertEquals(url, LanSourceImport(context).current()!!.url)
            assertEquals("SAVED", store.status(pending.id).getString("state"))
            store.update(pending.id, "FAILED", "SOURCE_HTTP_403")
            assertEquals("https://original.invalid/box", Preferences(context).tvBoxWarehouseUrl)
            assertEquals("old.jar;md5;123", Preferences(context).tvBoxTrustedSpiderJarSpec)
            val next = store.save("https://next.invalid/box")
            assertFalse("a stale import must not activate a newer submission", store.activate(pending.id))
            assertEquals("SUPERSEDED", store.status(pending.id).getString("state"))
            assertTrue(store.update(next.id, "AWAITING_SITE"))
            assertEquals("https://original.invalid/box", Preferences(context).tvBoxWarehouseUrl)
            assertTrue(store.activate(next.id))
            assertEquals("ACTIVE", LanSourceImport(context).status(next.id).getString("state"))
            assertEquals("https://next.invalid/box", Preferences(context).tvBoxWarehouseUrl)
            assertEquals("", Preferences(context).tvBoxTrustedSpiderJarSpec)
            assertTrue("Catalog completion may recognize the same committed import",store.isActive(next.id))
            assertFalse(store.isActive(pending.id))
            val replacement = store.save("https://replacement.invalid/box")
            assertFalse("A later phone submission revokes the old completion",store.isActive(next.id))
            assertFalse(store.isActive(replacement.id))
            assertEquals("https://next.invalid/box",Preferences(context).tvBoxWarehouseUrl)
        } finally {
            val edit = prefs.edit().clear()
            before.forEach { (k,v) -> when(v) {
                is String -> edit.putString(k,v); is Boolean -> edit.putBoolean(k,v)
                is Int -> edit.putInt(k,v); is Long -> edit.putLong(k,v); is Float -> edit.putFloat(k,v)
                is Set<*> -> { @Suppress("UNCHECKED_CAST") edit.putStringSet(k,v as Set<String>) }
            } }
            edit.commit()
        }
    }
    @Test fun failureStagesRemainDistinctAndNeverContainUserAddresses() {
        assertEquals("SOURCE_HTTP_403", LanSourceImport.failure("WAREHOUSE_HTTP_ERROR：配置读取 HTTP 403"))
        assertEquals("SOURCE_BODY_INVALID", LanSourceImport.failure("WAREHOUSE_FORMAT_INVALID：正文无效"))
        assertEquals("SOURCE_URL_INVALID", LanSourceImport.failure("WAREHOUSE_URL_INVALID：格式错误"))
        assertEquals("SOURCE_WAREHOUSE_PARSE_FAILED", LanSourceImport.failure("无法解析仓库"))
        assertEquals("SOURCE_HTTP_404", LanSourceImport.failure("WAREHOUSE_HTTP_ERROR：配置读取 HTTP 404"))
        assertEquals("SOURCE_TIMEOUT", LanSourceImport.failure("WAREHOUSE_TIMEOUT：配置读取超时"))
        assertEquals("SOURCE_FETCH_FAILED", LanSourceImport.failure("WAREHOUSE_DNS_ERROR：域名解析失败"))
    }
}
