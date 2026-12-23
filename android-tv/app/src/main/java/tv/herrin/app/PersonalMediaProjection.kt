package tv.herrin.app

import org.json.JSONArray
import org.json.JSONObject

/** Index metadata only. File IDs remain the playback authority for every version/episode. */
internal object PersonalMediaProjection {
    fun metadata(film: Film, type: String) = JSONObject().put("identityType", type)
        // Persist the existing online classifier result; genre labels are not a second classifier.
        .put("displayCategory", film.category)
        .put("backdrop", film.backdropUrl).put("genres", JSONArray(film.genres))
        .put("people", JSONArray().apply { film.people.forEach { person ->
            put(JSONObject().put("name", person.name).put("role", person.role).put("portrait", person.portraitUrl))
        } }).put("actors", JSONArray(film.actors)).put("directors", JSONArray(film.directors))
        .put("rating", film.ratingValue).put("release", film.releaseDate).put("runtime", film.runtimeMinutes)

    private fun groupKey(row: JSONObject, preferLocal: Boolean = false): String {
        val identityType = runCatching { JSONObject(row.optString("metadata")).optString("identityType") }
            .getOrNull()?.takeIf { it in setOf("movie", "tv") } ?: row.optString("type")
        if (identityType == "tv" && row.optInt("episode") <= 0 && row.optInt("season", -1) >= 0)
            return row.getString("id")
        val work = workIdentity(row, preferLocal) ?: return row.getString("id")
        return if (identityType in setOf("tv", "anime")) "$work:S${row.optInt("season", -1)}" else work
    }

    private fun workIdentity(row: JSONObject, preferLocal: Boolean = false): String? {
        val local = row.optString("work_key").takeIf(String::isNotBlank)?.let {
            "indexed:${row.optString("folder")}:$it"
        }
        if (preferLocal && local != null) return local
        val id = row.optInt("tmdb")
        val type = runCatching { JSONObject(row.optString("metadata")).optString("identityType") }
            .getOrNull()?.takeIf { it in setOf("movie", "tv") } ?: row.optString("type")
        if (id > 0) return "$type:$id"
        return local
    }

    fun films(rows: List<JSONObject>): List<Film> = rows.groupBy { groupKey(it) }.values.map(::project)

    private fun project(versions: List<JSONObject>): Film {
        val row = versions.maxByOrNull { score(it) } ?: error("Missing file for personal work")
        val meta = runCatching { JSONObject(row.optString("metadata")) }.getOrDefault(JSONObject())
        fun strings(key: String) = meta.optJSONArray(key)?.let { a -> (0 until a.length()).map(a::getString) }.orEmpty()
        val people = meta.optJSONArray("people")?.let { entries ->
            (0 until entries.length()).mapNotNull { entries.optJSONObject(it) }.map {
                FilmPerson(it.optString("name"), it.optString("role"), it.optString("portrait").takeIf(String::isNotBlank))
            }
        }.orEmpty()
        val episodes = versions.groupBy { it.optInt("episode").takeIf { e -> e > 0 } ?: 1 }.toSortedMap().map { (number, files) ->
            PlaybackEpisode(number, if (files.first().optInt("episode") > 0) "第${number}集" else "正片",
                files.mapIndexed { index, f ->
                    val quality = HerrinFilmIdentityMatch.resolutionClaim(f.getString("name"))
                        ?.let { if (it >= 2160) "4K" else "${it}p" }
                    PlaybackLine("personal-file:" + f.getString("id"),
                        "版本 ${index + 1}" + (quality?.let { " · $it" } ?: ""),
                        "personal-index:" + f.getString("id"),
                        personalConnection = f.optString("connection").takeIf(String::isNotBlank))
                })
        }
        val genres = strings("genres")
        val type = row.optString("type")
        val parsed = PersonalStoragePolicy.parse(row.getString("name"), row.optString("path").substringBeforeLast('/', ""))
        val matchedCategory = meta.optString("displayCategory").takeIf {
            row.optInt("tmdb") > 0 && it in setOf("电影", "剧集", "动漫", "综艺", "纪录片")
        }
        return Film("personal-index:" + versions.first().getString("id"), row.optString("title").ifBlank { "未识别影片" },
            row.optString("name"), matchedCategory ?: when {
                type == "anime" || genres.any { it.equals("Animation", true) || it == "动画" } -> "动漫"
                type == "documentary" || genres.any { it.equals("Documentary", true) || it == "纪录片" } -> "纪录片"
                type == "tv" && genres.any { it in setOf("真人秀", "脱口秀", "Reality", "Talk") } -> "综艺"
                type == "tv" -> "剧集"
                type == "video" -> "其他"
                else -> "电影"
            }, row.optString("year"), row.optString("synopsis"), R.drawable.photofilm_orbit,
            episodes = episodes.size, playbackEpisodes = episodes,
            artworkUrl = row.optString("poster").takeIf(String::isNotBlank), backdropUrl = meta.optString("backdrop").takeIf(String::isNotBlank),
            genres = genres, actors = strings("actors"), directors = strings("directors"),
            ratingValue = meta.optDouble("rating").takeIf { it.isFinite() && it > 0 },
            ratingProvider = "TMDB".takeIf { row.optInt("tmdb") > 0 },
            metadataSource = "TMDB".takeIf { row.optInt("tmdb") > 0 },
            releaseDate = meta.optString("release").takeIf(String::isNotBlank),
            runtimeMinutes = meta.optInt("runtime").takeIf { it > 0 },
            people = people,
            indexedTmdbKey = row.optInt("tmdb").takeIf { it > 0 }?.let { id ->
                meta.optString("identityType", if (type in setOf("tv", "anime")) "tv" else "movie")
                    .takeIf { it in setOf("movie", "tv") }?.let { "tmdb-$it-$id" }
            },
            tmdbTvId = row.optInt("tmdb").takeIf {
                it > 0 && meta.optString("identityType", if (type in setOf("tv", "anime")) "tv" else type) == "tv"
            },
            indexedWorkKey = row.optString("work_key").takeIf(String::isNotBlank),
            indexedSearchNames = listOf(parsed.title) + parsed.aliases)
    }
    private fun score(row: JSONObject): Int = (if (row.optInt("manual") == 1) 8 else 0) +
        (if (row.optInt("tmdb") > 0) 4 else 0) +
        (if (row.optString("poster").isNotBlank()) 2 else 0) + (if (row.optString("synopsis").isNotBlank()) 1 else 0)
    /** Bounded input pages: retain one display record per work and actual playback lines,
     * rather than every file's duplicated cast/metadata JSON until the entire walk ends. */
    class Accumulator {
        private class Group(var base: Film, var score: Int, val season: Int?, val work: String?) {
            val episodes = sortedMapOf<Int, Pair<String, MutableList<PlaybackLine>>>()
            fun add(film: Film) {
                for (episode in film.playbackEpisodes) {
                    episodes.getOrPut(episode.number) { episode.title to mutableListOf() }.second.addAll(episode.lines)
                }
            }
            fun film(): Film = base.copy(episodes = episodes.size, playbackEpisodes = episodes.map { (number, entry) ->
                PlaybackEpisode(number, entry.first, entry.second.toList())
            })
        }
        private val groups = linkedMapOf<String, Group>()
        fun add(page: List<JSONObject>) {
            for ((key, rows) in page.groupBy { row ->
                val local = groupKey(row, preferLocal = true)
                val trusted = row.optInt("tmdb").takeIf { it > 0 }?.let { workIdentity(row) }
                if (local.startsWith("indexed:") && trusted != null) "$local|$trusted" else local
            }) {
                val film = project(rows)
                val score = rows.maxOf(::score)
                val group = groups.getOrPut(key) {
                    val first = rows.first()
                    Group(film.copy(playbackEpisodes = emptyList()), score,
                        first.optInt("season", -1).takeIf { it in 0..99 && first.optInt("episode") > 0 },
                        workIdentity(first, preferLocal = true))
                }
                if (score > group.score) {
                    group.base = film.copy(id = group.base.id, playbackEpisodes = emptyList())
                    group.score = score
                }
                group.add(film)
            }
        }
        fun films(): List<Film> = groups.values.map(Group::film)

        fun browseFilms(): List<Film> {
            val identifications = groups.values.filter { it.work != null && it.base.indexedTmdbKey != null }
                .groupBy { it.work }.mapValues { (_, items) -> items.mapNotNull { it.base.indexedTmdbKey }.distinct() }
            val grouped = groups.values.groupBy { part ->
                part.base.indexedTmdbKey ?: identifications[part.work]?.singleOrNull() ?: part.work ?: part.base.id
            }
            return grouped.map { (identity, parts) ->
                val best = parts.maxBy(Group::score)
                val legacyIds = parts.flatMap { part ->
                    listOfNotNull(part.base.id, part.work?.let { "personal-index:" + SourceHealthIndex.digest(it) })
                }.toSet()
                val groupedEpisodes = parts.flatMap { part ->
                    part.film().playbackEpisodes.map { entry ->
                        val season = part.season
                        if (season == null) null to entry else {
                            val coordinate = if (season == 1) entry.number else (season + 1) * 1_000 + entry.number
                            coordinate to entry.copy(number = coordinate, title = "S${season}E${entry.number}")
                        }
                    }
                }
                val known = groupedEpisodes.filter { it.first != null }.map { it.second }
                    .groupBy { it.number }.toSortedMap().values.map { versions ->
                    versions.first().copy(lines = versions.flatMap { it.lines }.distinctBy { it.id })
                }
                val unresolved = groupedEpisodes.filter { it.first == null }.map { it.second }
                val tv = best.base.indexedTmdbKey?.startsWith("tmdb-tv-") == true || known.isNotEmpty()
                val episodes = if (!tv) known + unresolved.groupBy { it.number }.values.map { versions ->
                    versions.first().copy(lines = versions.flatMap { it.lines }.distinctBy { it.id })
                } else {
                    val lastKnown = known.lastOrNull()?.number ?: 0
                    known + unresolved.sortedBy { it.lines.firstOrNull()?.id }.mapIndexed { index, entry ->
                        entry.copy(number = lastKnown + index + 1, title = "其他版本 ${index + 1}")
                    }
                }
                val id = when {
                    identifications[best.work].orEmpty().size > 1 -> "personal-index:" + SourceHealthIndex.digest(identity)
                    best.work != null && (best.season != null || best.work.startsWith("indexed:")) ->
                        "personal-index:" + SourceHealthIndex.digest(best.work)
                    else -> best.base.id
                }
                val versions = episodes.sumOf { it.lines.size }
                val signature = episodes.fold(best.base.category.hashCode()) { hash, episode ->
                    episode.lines.fold(31 * hash + episode.number) { next, line -> 31 * next + line.id.hashCode() }
                }
                RuntimeDiagnostics.workProjected(identity, signature, parts.size, episodes.size, versions,
                    best.base.category, identifications[best.work].orEmpty().size > 1)
                val fileAliases = episodes.flatMap { it.lines }.mapNotNull { route ->
                    route.uri.takeIf { it.startsWith("personal-index:") }?.let {
                        listOf(it, it.replace("personal-index:", "personal-"))
                    }
                }.flatten()
                best.base.copy(id = id, episodes = episodes.size, playbackEpisodes = episodes,
                    indexedAliases = legacyIds + fileAliases + identity.takeIf { it.startsWith("tmdb-") }.orEmpty())
            }
        }
    }
}
