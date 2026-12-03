package tv.herrin.app

/** Title identity is lookup evidence only; provider verification still owns playback. */
internal object HerrinDetailSearch {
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
