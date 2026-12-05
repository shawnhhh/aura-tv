package tv.herrin.app

import android.content.Context
import java.security.MessageDigest

class Preferences(context: Context) : FavoritesStore {
    @Volatile private var tokenCache: String? = null
    private val tokenVault = HerrinPersonalCredentialStore(context, "tmdb")
    private val prefs = context.getSharedPreferences("herrin", Context.MODE_PRIVATE)
    init {
        if (!prefs.getBoolean("cloud_removed_v1", false)) {
            HerrinPersonalCredentialStore(context, "cloud").clear()
            check(prefs.edit().remove("cloud_webdav_url").remove("cloud_allow_http").putBoolean("cloud_removed_v1", true).commit())
        }
    }
    // Retain the old offline-demo key and its contents; all remote favorites are
    // scoped to the canonical endpoint to avoid collisions between source IDs.
    private fun favoriteKey(scope: String): String {
        if (scope == "herrin-offline-demo") return "favorites"
        val digest = MessageDigest.getInstance("SHA-256").digest(scope.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
        return "favorites-$digest"
    }
    fun idsFor(scope: String): Set<String> = prefs.getStringSet(favoriteKey(scope), emptySet())!!.toSet()
    fun toggleFor(scope: String, id: String) {
        val next = idsFor(scope).toMutableSet()
        if (!next.add(id)) next.remove(id)
        prefs.edit().putStringSet(favoriteKey(scope), next).apply()
    }
    /** One-time best-effort copy of legacy global favorites into a migrated remote catalog. */
    fun preserveLegacyFavoritesFor(scope: String) {
        val key = favoriteKey(scope)
        if (!prefs.contains(key)) prefs.edit().putStringSet(key, ids()).commit()
    }
    override fun ids(): Set<String> = idsFor("herrin-offline-demo")
    override fun toggle(id: String) = toggleFor("herrin-offline-demo", id)
    /** Optional, user-entered licensed HTTPS catalog endpoint and playable test-media URL. */
    var catalogUrl: String
        get() = prefs.getString("catalog_url", "") ?: ""
        set(value) { prefs.edit().putString("catalog_url", value).apply() }
    var testMediaUrl: String
        get() = prefs.getString("test_media_url", "") ?: ""
        set(value) { prefs.edit().putString("test_media_url", value).apply() }
    /** Explicit user-supplied HTTPS IPTV M3U; never discovered or bundled. */
    var livePlaylistUrl: String
        get() = prefs.getString("live_playlist_url", "") ?: ""
        set(value) { prefs.edit().putString("live_playlist_url", value).apply() }
    var liveEpgUrl: String
        get() = prefs.getString("live_epg_url", "") ?: ""
        set(value) { prefs.edit().putString("live_epg_url", value).apply() }
    /** User-applied URL. Only a matching, explicitly applied Spider JAR may auto-run again. */
    var tvBoxWarehouseUrl: String
        get() = prefs.getString("tvbox_warehouse_url", "") ?: ""
        set(value) {
            prefs.edit().putString("tvbox_warehouse_url", TvBoxUrl.normalize(value, true) ?: value)
                .putString("tvbox_warehouse_display_url", value).apply()
        }
    val tvBoxWarehouseDisplayUrl: String
        get() = prefs.getString("tvbox_warehouse_display_url", null)
            ?.takeIf { TvBoxUrl.same(it, tvBoxWarehouseUrl) } ?: TvBoxUrl.display(tvBoxWarehouseUrl)
    /** Trust is scoped to the exact source URL and exact URL+MD5 JAR spec. */
    var tvBoxTrustedSpiderRootUrl: String
        get() = prefs.getString("tvbox_trusted_spider_root", "") ?: ""
        set(value) { prefs.edit().putString("tvbox_trusted_spider_root", value).apply() }
    var tvBoxTrustedSpiderJarSpec: String
        get() = prefs.getString("tvbox_trusted_spider_jar", "") ?: ""
        set(value) { prefs.edit().putString("tvbox_trusted_spider_jar", value).apply() }
    internal fun tvBoxRuntimeGrants(root: String) = TvBoxSpiderPolicy.Grants(root,
        prefs.getStringSet("tvbox_runtime_grants", emptySet()).orEmpty().toSet(),
        tvBoxTrustedSpiderRootUrl, tvBoxTrustedSpiderJarSpec)

    fun approveTvBoxRuntime(root: String, warehouse: String, runtime: String): Boolean {
        val key = TvBoxSpiderPolicy.grantKey(root, warehouse, runtime) ?: return false
        if (!TvBoxUrl.same(root, tvBoxWarehouseUrl)) return false
        val grants = tvBoxRuntimeGrants(root)
        val directJar = TvBoxSpiderPolicy.pinnedJar(runtime)?.takeIf { TvBoxUrl.same(root, warehouse) }
        val updateLegacyPair = directJar != null && (
            !TvBoxUrl.same(root, grants.legacyRoot) || directJar != TvBoxSpiderPolicy.pinnedJar(grants.legacyJar))
        if (key in grants.accepted && !updateLegacyPair) return false
        val edit = prefs.edit().putStringSet("tvbox_runtime_grants", grants.accepted + key)
        // Keep the original direct-warehouse consent readable across versions.
        // A child warehouse or a script must never overwrite the legacy pair.
        if (updateLegacyPair) edit.putString("tvbox_trusted_spider_root", root)
            .putString("tvbox_trusted_spider_jar", runtime)
        edit.apply()
        return true
    }
    /** Optimization hint only: never grants permission to execute a changed Spider JAR. */
    var tvBoxLastWorkingRootUrl: String
        get() = prefs.getString("tvbox_last_working_root", "") ?: ""
        set(value) { prefs.edit().putString("tvbox_last_working_root", value).apply() }
    var tvBoxLastWorkingSiteId: String
        get() = prefs.getString("tvbox_last_working_site_id", "") ?: ""
        set(value) { prefs.edit().putString("tvbox_last_working_site_id", value).apply() }
    /** Explicit preference; independent of automatic last-success health hints. */
    var tvBoxPreferredSiteId: String
        get() = prefs.getString("tvbox_preferred_site_id", "").orEmpty()
        set(value) { prefs.edit().putString("tvbox_preferred_site_id", value).apply() }
    var tvBoxPreferredRootId: String
        get() = prefs.getString("tvbox_preferred_root_id", "").orEmpty()
        set(value) { prefs.edit().putString("tvbox_preferred_root_id", value).apply() }
    internal fun preferSite(root: String, site: TvBoxSite, defaultJar: String?) {
        prefs.edit().putString("tvbox_preferred_root_id", SourceHealthIndex.digest(root))
            .putString("tvbox_preferred_site_id", TvBoxAutoSites.identity(site, defaultJar)).apply()
    }
    /** Last user-submitted live playlist URL; actual validated channels live in TvBoxLiveStore. */
    var tvBoxLiveSourceUrl: String
        get() = prefs.getString("tvbox_live_source_url", "") ?: ""
        set(value) { prefs.edit().putString("tvbox_live_source_url", value).apply() }
    /** Set only after a manual import: show already-approved offline channels on launch. */
    var tvBoxLiveActive: Boolean
        get() = prefs.getBoolean("tvbox_live_active", false)
        set(value) { prefs.edit().putBoolean("tvbox_live_active", value).apply() }
    var reducedMotion: Boolean
        get() = prefs.getBoolean("reduced_motion", false)
        set(value) { prefs.edit().putBoolean("reduced_motion", value).apply() }
    /** Legacy crop setting; the playback surface now always preserves the complete frame. */
    var playbackFillScreen: Boolean
        get() = prefs.getBoolean("playback_fill_screen", false)
        set(value) { prefs.edit().putBoolean("playback_fill_screen", value).apply() }
    /** Explicit personal WebDAV bridge URLs; no internet-wide NAS scanning. */
    var nasWebDavUrl: String
        get() = prefs.getString("nas_webdav_url", "") ?: ""
        set(value) { prefs.edit().putString("nas_webdav_url", value.trim()).apply() }
    var nasAllowHttp: Boolean
        get() = prefs.getBoolean("nas_allow_http", false)
        set(value) { prefs.edit().putBoolean("nas_allow_http", value).apply() }
    internal fun acceptPersistedToken(value: String) { tokenCache = TmdbTokenEntry.normalize(value) }
    fun invalidateTokenCache() { tokenCache = null }
    /** Optional personal TMDB API Read Access Token; empty disables metadata calls. */
    var tmdbReadToken: String
        get() {
            tokenCache?.let { return it }
            // The vault commits independently. A process death before the
            // old marker was persisted must not make its credentials invisible.
            val stored = tokenVault.loadPayload()
            val legacy = TmdbTokenEntry.normalize(prefs.getString("tmdb_read_token", "").orEmpty())
            if (stored != null) {
                if (legacy.isNotBlank()) prefs.edit().remove("tmdb_read_token").apply()
                return TmdbTokenEntry.normalize(stored.substringAfter('\u0000', "")).also { tokenCache = it }
            }
            if (legacy.isNotBlank() && tokenVault.save("", legacy)) {
                prefs.edit().remove("tmdb_read_token").putBoolean("tmdb_token_saved", true).commit()
                tokenCache = legacy
                return legacy
            }
            RuntimeDiagnostics.record("SETTINGS", "TMDB_CREDENTIAL_STATE",
                "LEGACY_PRESENT" to if (legacy.isNotBlank()) 1L else 0L,
                "VAULT_MARKER" to if (prefs.getBoolean("tmdb_token_saved", false)) 1L else 0L)
            return legacy.also { tokenCache = it }
        }
        set(value) {
            val normalized = TmdbTokenEntry.normalize(value)
            check(tokenVault.save("", normalized)) { "Credential storage unavailable" }
            tokenCache = normalized
            prefs.edit().remove("tmdb_read_token").putBoolean("tmdb_token_saved", true).apply()
        }
}
