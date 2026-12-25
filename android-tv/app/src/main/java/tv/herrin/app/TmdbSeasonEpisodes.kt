package tv.herrin.app

import org.json.JSONObject
import java.io.File
import java.util.concurrent.locks.ReentrantLock

/** TMDB is a display-only source; episode mapping is accepted only from numbered TV data. */
internal data class TmdbEpisodeDisplay(val number: Int, val stillUrl: String?,
                                       val runtimeMinutes: Int?, val officialTitle: String? = null)

internal object TmdbSeasonParser {
    private val stillPath = Regex("^/[A-Za-z0-9_./-]+\\.(?:jpg|jpeg|png|webp)$")

    fun parse(raw: String, expectedSeason: Int): Map<Int, TmdbEpisodeDisplay> {
        val root = runCatching { JSONObject(raw) }.getOrNull() ?: return emptyMap()
        if (root.optInt("season_number", -1) != expectedSeason) return emptyMap()
        val episodes = root.optJSONArray("episodes") ?: return emptyMap()
        val accepted = linkedMapOf<Int, TmdbEpisodeDisplay>()
        for (i in 0 until minOf(episodes.length(), 999)) {
            val entry = episodes.optJSONObject(i) ?: continue
            if (entry.optInt("season_number", expectedSeason) != expectedSeason) continue
            val number = entry.optInt("episode_number", 0).takeIf { it in 1..999 } ?: continue
            // Duplicate official episode IDs are not trustworthy mappings.
            if (number in accepted) return emptyMap()
            val path = entry.optString("still_path").takeIf {
                stillPath.matches(it) && ".." !in it && "//" !in it && "/./" !in it
            }
            val runtime = entry.optInt("runtime", 0).takeIf { it in 1..360 }
            accepted[number] = TmdbEpisodeDisplay(number,
                path?.let { "https://image.tmdb.org/t/p/w780$it" }, runtime,
                entry.optString("name").trim().take(100).takeIf { it.isNotEmpty() })
        }
        return accepted
    }
}

/** Short-lived, credential-partitioned metadata cache. Fetcher is injected for offline tests. */
internal class TmdbSeasonEpisodes(
    private val cacheDir: File,
    private val fetcher: ArtworkJsonFetcher
) {
    companion object {
        private val locks = Array(32) { ReentrantLock() }
        private const val TIME_TO_LIVE_MS = 3L * 24 * 60 * 60 * 1000
        private val memory = object : LinkedHashMap<String, Pair<Long, Map<Int, TmdbEpisodeDisplay>>>(64, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Pair<Long, Map<Int, TmdbEpisodeDisplay>>>?) = size > 64
        }

        fun peekMemory(cacheDir: File, tvId: Int?, season: Int?, token: String, indexedSpecials: Boolean = false): Map<Int, TmdbEpisodeDisplay>? {
            if (tvId == null || tvId <= 0 || season == null || season !in (if (indexedSpecials) 0 else 1)..99 ||
                !Regex("^[A-Za-z0-9._~-]{20,1000}$").matches(token)) return null
            val key = cacheDir.absolutePath + "|" + SourceHealthIndex.digest("$tvId|$season|$token")
            val hit = synchronized(memory) { memory[key] } ?: return null
            if (System.currentTimeMillis() - hit.first !in 0L..TIME_TO_LIVE_MS) return null
            return hit.second
        }
    }

    private fun rememberMemory(hash: String, parsed: Map<Int, TmdbEpisodeDisplay>) {
        if (parsed.isEmpty()) return
        val key = cacheDir.absolutePath + "|" + hash
        synchronized(memory) { memory[key] = System.currentTimeMillis() to parsed }
    }

    fun lookup(tvId: Int?, season: Int, token: String, indexedSpecials: Boolean = false): Map<Int, TmdbEpisodeDisplay> {
        if (tvId == null || tvId <= 0 || season !in (if (indexedSpecials) 0 else 1)..99 ||
            !Regex("^[A-Za-z0-9._~-]{20,1000}$").matches(token)) return emptyMap()
        val hash = SourceHealthIndex.digest("$tvId|$season|$token")
        val lock = locks[(hash.hashCode() and Int.MAX_VALUE) % locks.size]
        lock.lockInterruptibly()
        try {
            return cachedOrFetch(tvId, season, token, hash).also { rememberMemory(hash, it) }
        } finally { lock.unlock() }
    }

    private fun cachedOrFetch(tvId: Int, season: Int, token: String, hash: String): Map<Int, TmdbEpisodeDisplay> {
        val file = File(cacheDir, "tmdb-season-$hash.json")
        if (file.isFile && file.length() in 1..1_048_576 &&
            System.currentTimeMillis() - file.lastModified() in 0L..TIME_TO_LIVE_MS) {
            val ready = runCatching { TmdbSeasonParser.parse(file.readText(), season) }.getOrDefault(emptyMap())
            if (ready.isNotEmpty()) {
                RuntimeDiagnostics.record("SCRAPING", "SEASON_CACHE_HIT", "TMDB" to tvId.toLong(), "SEASON" to season.toLong())
                return ready
            }
        }
        val began = System.nanoTime()
        val response = runCatching {
            fetcher.load("${TmdbEndpoints.PRIMARY}/tv/$tvId/season/$season?language=zh-CN", token)
        }.getOrNull() ?: return if (file.isFile && file.length() in 1..1_048_576)
            runCatching { TmdbSeasonParser.parse(file.readText(), season) }.getOrDefault(emptyMap())
            else emptyMap()
        if (response.length > 1_048_576) return emptyMap()
        val parsed = TmdbSeasonParser.parse(response, season)
        RuntimeDiagnostics.record("SCRAPING", "SEASON_RESPONSE", "TMDB" to tvId.toLong(), "SEASON" to season.toLong(),
            "COUNT" to parsed.size.toLong(), "MS" to (System.nanoTime() - began) / 1_000_000)
        if (parsed.isNotEmpty()) runCatching {
            cacheDir.mkdirs()
            cacheDir.listFiles()?.filter { it.name.startsWith("tmdb-season-") }
                ?.takeIf { it.size > 120 }?.sortedBy { it.lastModified() }
                ?.take(20)?.forEach { it.delete() }
            val temp = File.createTempFile("season-write-", ".tmp", cacheDir)
            try {
                temp.writeText(response)
                temp.renameTo(file)
            } finally { temp.delete() }
        }
        return parsed
    }
}
