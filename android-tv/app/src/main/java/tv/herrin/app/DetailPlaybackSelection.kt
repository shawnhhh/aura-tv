package tv.herrin.app

/** Display coordinates are used only to find a route. Playback always receives the
 * provider's original episode number and line ID, even when two nodes count differently. */
internal object DetailPlaybackSelection {
    data class Coordinate(val season: Int?, val number: Int)
    data class Route(val episode: PlaybackEpisode, val line: PlaybackLine, val coordinate: Coordinate?)

    fun isMovie(film: Film): Boolean {
        val identity = film.indexedTmdbKey ?: film.id
        return when {
            identity.startsWith("tmdb-movie-") -> true
            identity.startsWith("tmdb-tv-") -> false
            else -> film.category == "电影"
        }
    }

    fun coordinate(episode: PlaybackEpisode, line: PlaybackLine): Coordinate? {
        val label = line.episodeTitle ?: episode.title
        val explicit = SeasonEpisodes.explicitEpisode(label, allowSpecials = true)
        val lineSeason = SeasonEpisodes.explicitSeason(line.title)
        if (explicit != null) {
            if (lineSeason != null && lineSeason != explicit.first) return null
            return Coordinate(explicit.first, explicit.second)
        }
        return SeasonEpisodes.explicitNumber(label)?.let { Coordinate(lineSeason, it) }
    }

    fun route(episodes: List<PlaybackEpisode>, number: Int, line: String): Route? {
        val entry = episodes.firstOrNull { it.number == number } ?: return null
        val option = entry.lines.firstOrNull { it.id == line } ?: return null
        return Route(entry, option, coordinate(entry, option))
    }

    /** New node defaults to its first line unless a later line alone owns the
     * current coordinate. A selected line is an absolute boundary. */
    fun select(episodes: List<PlaybackEpisode>, previous: Route?, line: String? = null,
        sameNode: Boolean = false, movie: Boolean = false): Route? {
        val options = episodes.flatMap { episode ->
            episode.lines.filter { line == null || it.id == line }.map { option ->
                Route(episode, option, coordinate(episode, option).takeUnless { movie })
            }
        }
        val first = options.firstOrNull() ?: return null
        if (previous == null) return first
        if (sameNode) options.firstOrNull {
            it.episode.number == previous.episode.number &&
                (line == null && it.line.id == previous.line.id || line != null && it.coordinate == previous.coordinate)
        }?.let { return it }

        val target = previous.coordinate?.takeUnless { movie }
        if (target != null) {
            val matching = options.filter { it.coordinate == target }
            matching.firstOrNull()?.let { return it }
            // A provider may omit the season field on an otherwise numbered line.
            // Only reuse the episode number when no known season contradicts it.
            val unseasoned = options.filter { it.coordinate?.number == target.number }
            if (unseasoned.isNotEmpty() && unseasoned.all { it.coordinate?.season == null }) return unseasoned.first()
            if (target.season != null) options.filter { it.coordinate?.season == target.season }
                .minByOrNull { it.coordinate!!.number }?.let { return it }
        }
        return first
    }
}
