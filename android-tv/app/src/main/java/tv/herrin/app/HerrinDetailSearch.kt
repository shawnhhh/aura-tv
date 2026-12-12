package tv.herrin.app

/** Title identity is lookup evidence only; provider verification still owns playback. */
internal object HerrinDetailSearch {
    data class CmsOwner(val filmId: String, val vodId: String, val root: String, val site: TvBoxSite) {
        fun accepts(film: Film?) = film != null && film.id == filmId && film.cmsVodId == vodId

        fun layout(film: Film, allowHttp: Boolean): HerrinSourceDiscovery.Snapshot? {
            if (!accepts(film)) return null
            val episodes = film.playbackEpisodes.mapNotNull { episode ->
                val lines = episode.lines.filter { line ->
                    site.apiType == 4 && line.uri.isNotBlank() ||
                        TvBoxUrl.normalize(line.uri, allowHttp) != null
                }
                episode.copy(lines = lines).takeIf { it.lines.isNotEmpty() }
            }
            if (episodes.isEmpty()) return null
            val node = HerrinSourceDiscovery.Node(HerrinDiscoveryNodes.id(root, site, null),
                site.name, HerrinSourceType.TVBOX_CMS, search = { emptyList() }, details = { null })
            val ownedFilm = film.copy(playbackEpisodes = episodes)
            val movie = HerrinSourceMovie(node.id, node.type, ownedFilm,
                ArtworkTitle.identify(film).mediaType ?: "movie")
            val hit = HerrinSourceDiscovery.Hit("origin:${filmId}:${node.id}", node, movie,
                episodes.map { episode ->
                    HerrinSourceDiscovery.EpisodeLayout(episode.number, episode.title,
                        episode.lines.map { it.id to it.title },
                        episode.lines.mapNotNull { line -> line.episodeTitle?.let { line.id to it } }.toMap())
                })
            val routes = hit.episodes.flatMap { episode -> episode.lines.map {
                HerrinSourceDiscovery.Route(node.id, hit.key, it.first)
            } }.distinct()
            return HerrinSourceDiscovery.Snapshot(filmId, 1,
                outcomes = mapOf(node.id to HerrinSourceDiscovery.Outcome.FOUND),
                hits = listOf(hit), routes = routes, detailed = setOf(hit.key))
        }
    }

    fun identity(film: Film, official: Pair<String, Int>?): HerrinFilmIdentity? {
        val personal = film.id.startsWith("personal-") || film.indexedWorkKey != null
        val provider = film.cmsVodId != null || film.spiderVodId != null
        if (official == null && !personal && !provider) return null
        val type = official?.first ?: when (film.category) {
            "剧集", "综艺" -> "tv"
            "电影" -> "movie"
            "动漫", "纪录片" -> if (film.episodes > 1 || film.tmdbTvId != null) "tv" else "movie"
            else -> return null
        }
        val names = (listOfNotNull(film.title, film.originalDisplay?.title) + film.indexedSearchNames +
            listOf(film.subtitle).filter { !personal && official != null && "集 · " !in it })
            .map(ArtworkTitle::searchQuery).filter { name ->
                name.any(Char::isLetter) && name.count { it.isLetter() } >= 2 && name != "未识别影片"
            }.filter { official != null || PersonalFilename.parse("$it.mkv", "").title.isNotBlank() }
            .distinctBy(ArtworkTitle::normalize).take(6)
        if (names.isEmpty()) return null
        return HerrinFilmIdentity(official?.second, type, names,
            film.year.toIntOrNull(), personalWorkKey = film.indexedWorkKey)
    }
}
