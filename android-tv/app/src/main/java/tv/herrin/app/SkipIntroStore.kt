package tv.herrin.app

import android.content.Context
import org.json.JSONObject

internal data class IntroSegment(
    val startMs: Long,
    val endMs: Long,
    val source: Source
) {
    enum class Source { CHAPTER, COMMUNITY_DB, SERIES_MEMORY }

    val isValid: Boolean
        get() = startMs >= 0L && endMs > startMs &&
            (endMs - startMs) in 12_000L..300_000L &&
            startMs <= 480_000L
}

/**
 * Persists per-series remembered intro skip durations (Tier 3) and caches resolved
 * community intro timestamps (Tier 2) in private SharedPreferences.
 */
internal class SkipIntroStore(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences("herrin_skip_intro", Context.MODE_PRIVATE)

    fun saveSeriesIntro(seriesKey: String, endMs: Long, startMs: Long = 0L) {
        val cleanKey = seriesKey.trim()
        if (cleanKey.isBlank()) return
        val candidate = IntroSegment(startMs.coerceAtLeast(0L), endMs, IntroSegment.Source.SERIES_MEMORY)
        if (!candidate.isValid) return
        val payload = JSONObject()
            .put("startMs", candidate.startMs)
            .put("endMs", candidate.endMs)
            .put("updatedAt", System.currentTimeMillis())
        prefs.edit().putString("series:$cleanKey", payload.toString()).apply()
    }

    fun loadSeriesIntro(seriesKey: String): IntroSegment? {
        val cleanKey = seriesKey.trim()
        if (cleanKey.isBlank()) return null
        val raw = prefs.getString("series:$cleanKey", null) ?: return null
        val obj = runCatching { JSONObject(raw) }.getOrNull() ?: return null
        return IntroSegment(
            startMs = obj.optLong("startMs", 0L),
            endMs = obj.optLong("endMs", 0L),
            source = IntroSegment.Source.SERIES_MEMORY
        ).takeIf { it.isValid }
    }

    fun cacheEpisodeIntro(episodeKey: String, segment: IntroSegment?) {
        val cleanKey = episodeKey.trim()
        if (cleanKey.isBlank()) return
        val payload = JSONObject().put("updatedAt", System.currentTimeMillis())
        if (segment != null && segment.isValid) {
            payload.put("startMs", segment.startMs)
                .put("endMs", segment.endMs)
                .put("source", segment.source.name)
        } else {
            payload.put("none", true)
        }
        prefs.edit().putString("ep:$cleanKey", payload.toString()).apply()
    }

    /** Returns Pair(cacheHit, IntroSegment?). */
    fun loadCachedEpisodeIntro(episodeKey: String): Pair<Boolean, IntroSegment?> {
        val cleanKey = episodeKey.trim()
        if (cleanKey.isBlank()) return false to null
        val raw = prefs.getString("ep:$cleanKey", null) ?: return false to null
        val obj = runCatching { JSONObject(raw) }.getOrNull() ?: return false to null
        val updatedAt = obj.optLong("updatedAt", 0L)
        // Expire negative caches after 7 days; positive caches after 30 days.
        val ttl = if (obj.optBoolean("none", false)) 7L * 86_400_000L else 30L * 86_400_000L
        if (System.currentTimeMillis() - updatedAt > ttl) return false to null
        if (obj.optBoolean("none", false)) return true to null
        val source = runCatching { IntroSegment.Source.valueOf(obj.optString("source")) }
            .getOrDefault(IntroSegment.Source.COMMUNITY_DB)
        val seg = IntroSegment(obj.optLong("startMs", 0L), obj.optLong("endMs", 0L), source)
        return true to seg.takeIf { it.isValid }
    }

    companion object {
        fun seriesKey(title: String, tmdbId: Int? = null): String =
            if (tmdbId != null && tmdbId > 0) "tmdb:$tmdbId"
            else "title:" + ArtworkTitle.normalize(title)

        fun episodeKey(title: String, tmdbId: Int?, season: Int?, episode: Int?): String =
            "${seriesKey(title, tmdbId)}:s${season ?: 1}e${episode ?: 1}"
    }
}
