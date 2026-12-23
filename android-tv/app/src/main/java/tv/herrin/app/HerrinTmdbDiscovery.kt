package tv.herrin.app

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder
import java.util.concurrent.ConcurrentHashMap

/** Curated categories come from TMDB, never from a TVBox provider homepage. */
internal data class HerrinTmdbShelf(
    val key: String, val title: String, val films: List<Film>,
    val isComplete: Boolean = true
)

/**
 * Official TMDB v3 metadata endpoints only. Each item has a stable
 * tmdb-movie-ID / tmdb-tv-ID identity independent of all local/cloud sources.
 * Nothing in this class discovers or claims that media is playable.
 */
internal class HerrinTmdbDiscovery(
    private val fetcher: ArtworkJsonFetcher = NetworkArtworkFetcher,
    private val clock: () -> Long = System::currentTimeMillis,
    private val cacheDir: java.io.File? = null,
    private val language: String = "zh-CN",
    private val browseClassification: ((String, Int, Set<Int>) -> String)? = null
) {
    private data class Cached(val until: Long, val entries: List<Film>)
    private val cache = ConcurrentHashMap<String, Cached>()
    private data class WorkDocument(val until: Long, val json: String)
    private val workDocuments = LinkedHashMap<String, WorkDocument>(16, 0.75f, true)
    private val workLocks = Array(12) { kotlinx.coroutines.sync.Mutex() }
    private val base = "${TmdbEndpoints.PRIMARY}"
    private val safePoster = Regex("""^/[A-Za-z0-9_.-]{1,140}\.(?:jpg|jpeg|png|webp)$""")

    data class Section(val key: String, val title: String, val endpoint: String,
                       val kind: String)

    /** TOP250 is explicitly TMDB Top Rated, never the licensed IMDb Top 250. */
    val sections = listOf(
        Section("trending-movies", "本周热门电影", "/trending/movie/week", "movie"),
        Section("trending-tv", "本周热播剧集", "/trending/tv/week", "tv"),
        Section("new-movies", "最新上映", "/movie/now_playing", "movie"),
        Section("on-air-tv", "近期在播", "/tv/on_the_air", "tv"),
        Section("top250", "TMDB 高分电影 Top 250", "/movie/top_rated", "movie"),
        Section("sci-fi", "科幻电影", "/discover/movie?with_genres=878&sort_by=popularity.desc", "movie"),
        Section("action", "动作电影", "/discover/movie?with_genres=28&sort_by=popularity.desc", "movie"),
        Section("mystery", "悬疑电影", "/discover/movie?with_genres=9648&sort_by=popularity.desc", "movie"),
        Section("comedy", "喜剧电影", "/discover/movie?with_genres=35&sort_by=popularity.desc", "movie"),
        Section("animation", "动漫", "/discover/tv?with_genres=16&sort_by=popularity.desc", "tv"),
        Section("variety", "综艺", "/discover/tv?with_genres=10764%7C10767&sort_by=popularity.desc", "tv"),
        Section("documentary", "纪录片", "/discover/movie?with_genres=99&sort_by=popularity.desc", "movie")
    )

    /** Fast first paint: at most 20 film cards per section, no 250-item startup burst. */
    suspend fun load(section: Section, token: String, page: Int = 1): HerrinTmdbShelf =
        withContext(Dispatchers.IO) {
            require(section in sections && page in 1..13)
            if (token.isBlank()) return@withContext HerrinTmdbShelf(section.key, section.title, emptyList(), false)
            val cacheKey = pageKey(section.key, page, token)
            val file = cacheDir?.let { java.io.File(it, "$cacheKey.json") }
            val existing = cache[cacheKey]
            if (existing != null && existing.until > clock())
                return@withContext HerrinTmdbShelf(section.key, section.title, existing.entries)
            val endpoint = section.endpoint + (if ('?' in section.endpoint) "&" else "?") +
                "language=$language&page=" + page + "&include_adult=false"
            val films = synchronized(pageLocks.getOrPut(cacheKey) { Any() }) {
                cache[cacheKey]?.takeIf { it.until > clock() }?.let { return@synchronized it.entries }
                val disk = file?.takeIf { it.isFile && it.length() in 1..2_000_000 }
                val saved = disk?.let { runCatching { parsePage(it.readText(), section.kind) }.getOrNull() }.orEmpty()
                if (saved.isNotEmpty() && disk!!.lastModified() > 0L && clock() - disk.lastModified() in 0..6*3600_000L) saved
                else {
                    val raw = try { fetcher.load(base + endpoint, token) } catch (_: java.io.IOException) { null }
                    val fresh = parsePage(raw, section.kind)
                    if (fresh.isNotEmpty() && raw != null && raw.length <= 2_000_000 && file != null) {
                        try {
                            file.parentFile?.mkdirs()
                            val tmp = java.io.File(file.parentFile, file.name + ".tmp")
                            tmp.writeText(displayPage(raw))
                            if (!tmp.renameTo(file)) tmp.delete() else file.setLastModified(clock())
                            file.parentFile?.listFiles()?.filter { it.extension == "json" }?.sortedByDescending { it.lastModified() }
                                ?.drop(64)?.forEach { it.delete() }
                        } catch (_: java.io.IOException) {
                            HerrinPlaybackDiagnosticJournal.record("RECOVERY", "TMDB_CACHE_WRITE_FAILED")
                        }
                    }
                    fresh.ifEmpty { saved }
                }.also { entries ->
                    if (entries.isNotEmpty()) cache[cacheKey] = Cached(
                        file?.takeIf { it.exists() }?.let { if (it.lastModified() == 0L) 0L else it.lastModified() + 6*3600_000L } ?: (clock() + 6*3600_000L), entries)
                }
            }
            if (films.isNotEmpty()) cache[cacheKey] = Cached(file?.takeIf { it.exists() }?.let { if (it.lastModified() == 0L) 0L else it.lastModified() + 6*3600_000L } ?: (clock() + 6*3600_000L), films)
            HerrinTmdbShelf(section.key, section.title, films, films.isNotEmpty())
        }

    data class SearchPage(val films: List<Film>, val page: Int, val totalPages: Int)

    /** Always online; an empty response is never substituted with home/demo data. */
    suspend fun search(query: String, token: String, page: Int = 1,
                       searchLanguage: String = language): SearchPage {
        require(page in 1..500 && searchLanguage.matches(Regex("[a-z]{2}-[A-Z]{2}")))
        if (query.isBlank()) return SearchPage(emptyList(), 1, 0)
        if (token.isBlank()) throw ArtworkAuthenticationFailure(401)
        val url = base + "/search/multi?language=$searchLanguage&include_adult=false&page=$page&query=" +
            URLEncoder.encode(query.trim().take(200), "UTF-8")
        val raw = if (fetcher === NetworkArtworkFetcher) TmdbSearchTransport.load(url, token)
            else kotlinx.coroutines.runInterruptible(Dispatchers.IO) { fetcher.load(url, token) }
            ?: throw java.io.IOException("TMDB_EMPTY_RESPONSE")
        return withContext(Dispatchers.IO) { parseSearchPage(raw, page) }
    }

    internal fun parseSearchPage(raw: String, page: Int): SearchPage {
        require(raw.toByteArray(Charsets.UTF_8).size <= 1_000_000)
        val obj = JSONObject(raw)
        require(obj.getInt("page") == page && obj.has("results"))
        val rows = obj.getJSONArray("results")
        val films = (0 until minOf(20, rows.length())).flatMap { index ->
            val row = rows.optJSONObject(index) ?: return@flatMap emptyList()
            val type = row.optString("media_type")
            if (type !in listOf("movie", "tv")) emptyList()
            else parsePage(JSONObject().put("results", JSONArray().put(row)).toString(), type)
        }.distinctBy(Film::id)
        return SearchPage(films, page, obj.optInt("total_pages", 0).coerceIn(0, 500))
    }

    /** Persist the metadata projection, never arbitrary endpoint response fields. */
    private fun displayPage(raw: String): String {
        val rows = JSONObject(raw).optJSONArray("results") ?: JSONArray()
        val output = JSONArray()
        val fields = setOf("id", "title", "name", "original_title", "original_name", "release_date",
            "first_air_date", "overview", "poster_path", "backdrop_path", "vote_average", "vote_count", "genre_ids", "adult")
        for (i in 0 until minOf(20, rows.length())) {
            val row = rows.optJSONObject(i) ?: continue
            val safe = JSONObject()
            fields.forEach { key -> if (row.has(key)) safe.put(key, row.get(key)) }
            output.put(safe)
        }
        return JSONObject().put("results", output).toString()
    }

    private val pageLocks = ConcurrentHashMap<String, Any>()
    private fun pageKey(section: String, page: Int, token: String): String = java.security.MessageDigest.getInstance("SHA-256")
        .digest(("$language|$section|$page|$token").toByteArray()).joinToString("") { "%02x".format(it) }
    fun cachedHome(token: String): List<Film> = sections.flatMap { section ->
        val file = cacheDir?.let { java.io.File(it, pageKey(section.key, 1, token) + ".json") }
        if (file == null || !file.isFile || file.length() !in 1..2_000_000) emptyList()
        else runCatching { parsePage(file.readText(), section.kind) }.getOrDefault(emptyList())
    }.distinctBy(Film::id)
    fun cachedTop250(token: String): List<Film> = (1..13).flatMap { page ->
        val file = cacheDir?.let { java.io.File(it, pageKey("top250", page, token) + ".json") }
        if (file == null || !file.isFile || file.length() !in 1..2_000_000) emptyList()
        else runCatching { parsePage(file.readText(), "movie") }.getOrDefault(emptyList())
    }.distinctBy(Film::id).take(250)
    /** Explicit refresh expires freshness, retaining last-good offline pages until replacement succeeds. */
    fun invalidate(token: String) {
        for (section in sections) for (page in 1..13) {
            val key = pageKey(section.key, page, token)
            cache.remove(key)
            cacheDir?.let { java.io.File(it, "$key.json") }?.takeIf { it.isFile }?.setLastModified(0L)
        }
    }
    fun clearPersistent() { cache.clear(); cacheDir?.listFiles()?.forEach { it.delete() } }

    /** Cap background preloading to the first page; foreground may complete the list. */
    suspend fun loadTop250(token: String, maxPages: Int = 13,
        onProgress: (HerrinTmdbShelf) -> Unit = {}): HerrinTmdbShelf {
        val section = sections.first { it.key == "top250" }
        val all = mutableListOf<Film>()
        var complete = true
        for (page in 1..maxPages.coerceIn(1, 13)) {
            val next = try { load(section, token, page) }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) { complete = false; break }
            if (!next.isComplete) { complete = false; break }
            all += next.films
            // First 20 posters are usable before all 13 pages have returned.
            // Never hold the entire grid blank behind a slow mainland API.
            onProgress(HerrinTmdbShelf(section.key, section.title,
                all.distinctBy(Film::id).take(250), false))
            if (all.size >= 250) break
        }
        return HerrinTmdbShelf(section.key, section.title,
            all.distinctBy(Film::id).take(250), complete && all.size >= 250)
    }

    /**
     * Existing official details/credits parser. Never request source playback
     * fields or accept TMDB IDs supplied by a warehouse config.
     */
    suspend fun detail(film: Film, token: String): Film = withContext(Dispatchers.IO) {
        val pair = identity(film) ?: return@withContext film
        if (token.isBlank()) return@withContext film
        val type = pair.first
        val id = pair.second
        val json = officialDetails(type, id, token) ?: return@withContext film
        val obj = JSONObject(json)
        applyDetailed(film, type, obj, json)
    }

    suspend fun identified(type: String, id: Int, token: String): Film? = withContext(Dispatchers.IO) {
        require(type in setOf("movie", "tv") && id > 0)
        if(token.isBlank()) return@withContext null
        val json = officialDetails(type, id, token) ?: return@withContext null
        val obj = JSONObject(json)
        obj.put("genre_ids", JSONArray().apply { val genres = obj.optJSONArray("genres") ?: JSONArray()
            for(i in 0 until genres.length()) put(genres.getJSONObject(i).getInt("id")) })
        val film = parsePage(JSONObject().put("results", JSONArray().put(obj)).toString(), type).singleOrNull() ?: return@withContext null
        applyDetailed(film, type, obj, json)
    }

    private suspend fun officialDetails(type: String, id: Int, token: String): String? {
        val key = pageKey("work-$type-$id", 1, token)
        val lock = workLocks[(key.hashCode() and Int.MAX_VALUE) % workLocks.size]
        lock.lock()
        try {
            val saved = synchronized(workDocuments) { workDocuments[key]?.takeIf { it.until > clock() } }
            if (saved != null) {
                RuntimeDiagnostics.record("DETAIL", "TMDB_DETAIL_CACHE_HIT", identity = "$type:$id")
                return saved.json
            }
            val raw = kotlinx.coroutines.runInterruptible {
                fetcher.load("$base/$type/$id?language=zh-CN&append_to_response=credits,external_ids", token)
            } ?: return null
            val root = runCatching { JSONObject(raw) }.getOrNull()?.takeIf { it.optInt("id") == id } ?: return null
            val credits = root.optJSONObject("credits")
            val complete = credits?.let { it.optJSONArray("cast") != null && it.optJSONArray("crew") != null } == true
            if (complete && raw.length <= 256_000) synchronized(workDocuments) {
                workDocuments[key] = WorkDocument(clock() + 1_800_000, raw)
                while (workDocuments.size > 24) workDocuments.remove(workDocuments.keys.first())
            }
            RuntimeDiagnostics.record("DETAIL", if (complete) "TMDB_DETAIL_COMPLETE" else "TMDB_DETAIL_PARTIAL",
                "CAST" to (credits?.optJSONArray("cast")?.length() ?: -1).toLong(), identity = "$type:$id")
            return raw
        } finally { lock.unlock() }
    }

    /** Candidate-only alternate names. Keep the selected localized detail separate. */
    suspend fun identityNames(type: String, id: Int, token: String): List<String> = withContext(Dispatchers.IO) {
        require(type in setOf("movie", "tv") && id > 0)
        val raw = kotlinx.coroutines.runInterruptible {
            fetcher.load("$base/$type/$id?language=zh-CN&append_to_response=alternative_titles,translations", token)
        } ?: return@withContext emptyList()
        val root = JSONObject(raw)
        if (root.optInt("id") != id) return@withContext emptyList()
        val alternate = root.optJSONObject("alternative_titles")
        val releases = alternate?.optJSONArray(if (type == "movie") "titles" else "results")
        val localized = root.optJSONObject("translations")?.optJSONArray("translations")
        buildList {
            for (i in 0 until minOf(releases?.length() ?: 0, 100))
                releases?.optJSONObject(i)?.optString("title")?.takeIf(String::isNotBlank)?.take(120)?.let(::add)
            for (i in 0 until minOf(localized?.length() ?: 0, 150))
                localized?.optJSONObject(i)?.optJSONObject("data")
                    ?.optString(if (type == "movie") "title" else "name")?.takeIf(String::isNotBlank)?.take(120)?.let(::add)
        }.distinct()
    }

    suspend fun findImdb(id: String, type: String?, token: String): Pair<String, Int>? = withContext(Dispatchers.IO) {
        require(id.matches(Regex("""tt\d{7,10}""")) && (type == null || type in setOf("movie", "tv")))
        if (token.isBlank()) return@withContext null
        val raw = kotlinx.coroutines.runInterruptible {
            fetcher.load("$base/find/$id?external_source=imdb_id&language=zh-CN", token)
        } ?: return@withContext null
        val response = JSONObject(raw)
        (if (type == null) listOf("movie", "tv") else listOf(type)).flatMap { namespace ->
            val choices = response.optJSONArray("${namespace}_results") ?: return@flatMap emptyList()
            (0 until minOf(choices.length(), 20)).mapNotNull { index ->
                choices.optJSONObject(index)?.optInt("id")?.takeIf { it > 0 }?.let { namespace to it }
            }
        }.distinct().singleOrNull()
    }

    private fun applyDetailed(film: Film, type: String, obj: JSONObject, json: String): Film {
        val credits = TmdbCreditsParser.parse(json, type)
        val imdbId = obj.optJSONObject("external_ids")?.optString("imdb_id")
            ?.takeIf { it.matches(Regex("""tt\d{7,10}""")) }
            ?: obj.optString("imdb_id").takeIf {
                it.matches(Regex("""tt\d{7,10}"""))
            }
        val numericId = obj.optInt("id", 0).takeIf { it > 0 }
        return film.copy(
            imdbId = imdbId ?: film.imdbId,
            metadataSource = "TMDB",
            tmdbTvId = if (type == "tv") (numericId ?: film.tmdbTvId) else film.tmdbTvId,
            artworkUrl = obj.optString("poster_path").takeIf(safePoster::matches)
                ?.let { "https://image.tmdb.org/t/p/w780$it" } ?: film.artworkUrl,
            backdropUrl = obj.optString("backdrop_path").takeIf(safePoster::matches)
                ?.let { "https://image.tmdb.org/t/p/original$it" } ?: film.backdropUrl,
            synopsis = obj.optString("overview").take(2_000).ifBlank { film.synopsis },
            actors = credits.actors.ifEmpty { film.actors },
            directors = credits.directors.ifEmpty { film.directors },
            people = credits.people.ifEmpty { film.people },
            regions = credits.regions.ifEmpty { film.regions },
            releaseDate = credits.releaseDate ?: film.releaseDate,
            runtimeMinutes = credits.runtimeMinutes ?: film.runtimeMinutes
        )
    }

    fun identity(film: Film): Pair<String, Int>? {
        val components = film.id.split('-')
        if (components.size != 3 || components[0] != "tmdb") return null
        val type = components[1]
        val number = components[2].toIntOrNull() ?: return null
        return if (type in listOf("movie", "tv") && number > 0) type to number else null
    }

    fun parsePage(raw: String?, type: String): List<Film> {
        if (type !in listOf("movie", "tv") || raw == null ||
            raw.toByteArray(Charsets.UTF_8).size > 1_000_000) return emptyList()
        val results = runCatching { JSONObject(raw).optJSONArray("results") }.getOrNull()
            ?: return emptyList()
        return (0 until minOf(20, results.length())).mapNotNull { index ->
            val item = results.optJSONObject(index) ?: return@mapNotNull null
            val id = item.optInt("id", 0).takeIf { it > 0 } ?: return@mapNotNull null
            if (item.optBoolean("adult")) return@mapNotNull null
            val title = item.optString(if (type == "movie") "title" else "name").trim().take(120)
            if (title.isEmpty()) return@mapNotNull null
            val original = item.optString(if (type == "movie") "original_title" else "original_name")
                .trim().take(120)
            val date = item.optString(if (type == "movie") "release_date" else "first_air_date")
            val year = date.take(4).takeIf { it.matches(Regex("""(?:19|20)\d\d""")) }.orEmpty()
            val genreJson = item.optJSONArray("genre_ids") ?: JSONArray()
            val ids = (0 until minOf(genreJson.length(), 8)).map { genreJson.optInt(it) }
            val genres = TmdbGenreClassification.labels(ids)
            val score = item.optDouble("vote_average", Double.NaN)
                .takeIf { it.isFinite() && it in 0.0..10.0 && item.optInt("vote_count") > 0 }
            fun posterPath(field: String, size: String) =
                item.optString(field).takeIf(safePoster::matches)?.let {
                    "https://image.tmdb.org/t/p/" + size + it
                }
            Film(
                id = "tmdb-" + type + "-" + id,
                title = title,
                subtitle = original.takeIf { it != title }.orEmpty(),
                category = browseClassification?.invoke(type, id, ids.toSet()) ?: TmdbAnimeIp.category(type, id, ids.toSet(), null, emptyMap()),
                year = year,
                synopsis = item.optString("overview").trim().take(2_000),
                artwork = R.drawable.photofilm_orbit,
                artworkUrl = posterPath("poster_path", "w500"),
                backdropUrl = posterPath("backdrop_path", "original"),
                genres = genres, ratingValue = score,
                ratingProvider = if (score != null) "TMDB" else null,
                metadataSource = "TMDB",
                releaseDate = date.takeIf { it.matches(Regex("""\d\d\d\d-\d\d-\d\d""")) },
                tmdbTvId = if (type == "tv") id else null
            )
        }.distinctBy(Film::id)
    }
}
