package tv.herrin.app

/**
 * Short-lived (90s TTL, max 16 entries) cache of verified Spider/CMS playback URLs
 * scoped strictly to (sourceOrigin, siteKey, vodId, episode, line, accountEpoch, proxySessionToken).
 * Never caches failed results, never pre-resolves unselected episodes, and never triggers
 * background authorization dialogs.
 */
internal class PlaybackResolutionCache(
    private val maxEntries: Int = MAX_ENTRIES,
    private val ttlMs: Long = DEFAULT_TTL_MS,
    private val clock: () -> Long = System::currentTimeMillis
) {
    data class Key(
        val sourceOrigin: String,
        val siteKey: String,
        val vodId: String,
        val episodeNumber: Int,
        val lineId: String,
        val accountEpoch: Long,
        val proxySessionToken: String
    )

    private data class Entry(val media: PlaybackMedia, val expiresAtMs: Long)

    private val entries = object : LinkedHashMap<Key, Entry>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Key, Entry>?): Boolean =
            size > maxEntries
    }

    @Synchronized
    fun get(key: Key): PlaybackMedia? {
        val now = clock()
        val entry = entries[key] ?: return null
        if (now >= entry.expiresAtMs) {
            entries.remove(key)
            return null
        }
        return entry.media
    }

    @Synchronized
    fun put(key: Key, media: PlaybackMedia) {
        // The UI process cannot prove that a capability in :spider is still live.
        // Re-resolve locally routed media, including any local alternate, after release.
        if (media.uri.isBlank() || (media.alternateUris + media.uri + media.subtitles.map { it.uri }).any {
                tv.herrin.app.nativeplayback.NativeFongMiRoute.isNativeProxy(it)
            }) return
        entries[key] = Entry(media, clock() + ttlMs)
    }

    @Synchronized
    fun invalidate(key: Key) {
        entries.remove(key)
    }

    @Synchronized
    fun invalidateBySite(siteKey: String) {
        entries.entries.removeAll { it.key.siteKey == siteKey }
    }

    @Synchronized
    fun clear() {
        entries.clear()
    }

    @Synchronized
    fun size(): Int = entries.size

    companion object {
        const val MAX_ENTRIES = 16
        const val DEFAULT_TTL_MS = 90_000L
    }
}
