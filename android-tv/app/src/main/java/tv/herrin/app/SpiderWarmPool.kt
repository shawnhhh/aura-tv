package tv.herrin.app

import com.github.catvod.crawler.Spider
import dalvik.system.DexClassLoader
import tv.herrin.app.nativeplayback.NativeFongMiProxy

/**
 * Bounded LRU warm pool for initialized Spider site instances within the same
 * authorized configuration session. Keeps per-site Spider instance, isolated HTTP
 * cookie host (SpiderHttpSessionHost), Local storage, and authority distinct per
 * site, while allowing instant reuse when switching across 30+ sites instead of
 * destroying and re-initializing on every site hop.
 */
internal class SpiderWarmPool(private val maxEntries: Int = MAX_SLOTS) {
    data class SlotKey(val sessionKey: String, val originSecret: String)

    data class SiteSlot(
        val key: SlotKey,
        val site: TvBoxSite,
        val jar: String?,
        val spider: Spider,
        val authority: SpiderFilmAuthority,
        val httpHost: SpiderHttpSessionHost,
        val proxy: NativeFongMiProxy,
        val ownsProxy: Boolean,
        val loader: DexClassLoader? = null,
        val scriptRuntime: FongMiScriptRuntimes? = null,
        val networkTrace: AutoCloseable? = null,
        var vipFlags: List<String> = emptyList(),
        var jsonParsers: List<TvBoxJsonParse> = emptyList(),
        var playbackParsers: List<TvBoxPlaybackParser> = emptyList(),
        var siteHeaders: Map<String, String> = emptyMap(),
        var siteClick: String = ""
    ) {
        fun release(closeProxy: Boolean, unregister: Boolean) {
            val tasks = mutableListOf<() -> Unit>()
            if (closeProxy) tasks += { proxy.close() }
            else if (unregister) tasks += { proxy.unregisterSite(site.key) }
            tasks += { SpiderRuntimeCompat.dispose(spider) }
            tasks += { scriptRuntime?.close(); Unit }
            tasks += { httpHost.clear(); Unit }
            tasks += { networkTrace?.close(); Unit }
            SpiderRuntimeCompat.cleanup(tasks)
        }
    }

    private val entries = object : LinkedHashMap<SlotKey, SiteSlot>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<SlotKey, SiteSlot>?): Boolean {
            return size > maxEntries
        }
    }

    @Synchronized
    fun get(key: SlotKey): SiteSlot? = entries[key]

    @Synchronized
    fun findBySite(siteKey: String, originSecret: String): SiteSlot? =
        entries.values.firstOrNull { it.site.key == siteKey && it.key.originSecret == originSecret }

    // No existing Spider, native runtime or listener may be replaced while
    // a search holds a reference to a slot. Different JARs stay exclusive.
    @Synchronized
    fun permitsSibling(site: TvBoxSite, jar: String, grant: String, proxy: NativeFongMiProxy): Boolean =
        entries.isNotEmpty() && entries.size < maxEntries && entries.values.all {
            it.jar == jar && it.key.originSecret == grant && it.proxy === proxy && it.loader != null &&
                it.site.key != site.key && it.site.spiderApi != site.spiderApi
        }

    @Synchronized
    fun loadedJar(jar: String, grant: String): SiteSlot? = entries.values.lastOrNull {
        it.jar == jar && it.key.originSecret == grant && it.loader != null && it.proxy.port() > 0
    }

    // The first site to open a proxy may leave the LRU before its siblings.
    // The last user closes it, even when that slot didn't create it.
    fun releaseEvicted(slot: SiteSlot) {
        val remaining = synchronized(this) { entries.values.filter { it.proxy === slot.proxy } }
        slot.release(closeProxy = remaining.isEmpty(), unregister = remaining.none { it.site.key == slot.site.key })
    }

    @Synchronized
    fun put(slot: SiteSlot): SiteSlot? {
        var evicted: SiteSlot? = null
        val previous = entries[slot.key]
        if (previous != null && previous !== slot) {
            evicted = previous
        } else if (previous == null && entries.size >= maxEntries) {
            val eldestKey = entries.keys.firstOrNull()
            if (eldestKey != null) evicted = entries.remove(eldestKey)
        }
        entries[slot.key] = slot
        return evicted
    }

    @Synchronized
    fun size(): Int = entries.size

    @Synchronized
    fun drainAll(): List<SiteSlot> {
        val snapshot = entries.values.toList()
        entries.clear()
        return snapshot
    }

    companion object {
        const val MAX_SLOTS = 48
    }
}
