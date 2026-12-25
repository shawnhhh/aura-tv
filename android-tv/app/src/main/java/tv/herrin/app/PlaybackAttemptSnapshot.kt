package tv.herrin.app

/**
 * Immutable playback request snapshot captured at the exact click moment.
 * Isolates an in-flight user playback request from background search appends,
 * personal library scraping, TMDB metadata updates, and unrelated UI revisions,
 * while still rejecting genuinely stale selections (wrong work, missing line,
 * or changed episode coordinate).
 */
internal data class PlaybackAttemptSnapshot(
    val attemptId: String,
    val filmId: String,
    val nodeId: String,
    val hitKey: String,
    val lineId: String,
    val episodeNumber: Int,
    val season: Int? = null,
    val providerRef: String = "",
    val createdAtMs: Long = System.currentTimeMillis()
) {
    fun matchesTarget(currentFilmId: String, currentEpisode: Int, currentLine: String): Boolean =
        currentFilmId == filmId && currentEpisode == episodeNumber && currentLine == lineId

    fun resolveEpisode(hit: HerrinSourceDiscovery.Hit, detailed: Film): PlaybackEpisode? {
        val exact = detailed.playbackEpisodes.firstOrNull { ep ->
            ep.number == episodeNumber && ep.lines.any { it.id == lineId && it.uri.isNotBlank() }
        }
        if (exact != null && hit.stillOwns(episodeNumber, lineId, detailed)) return exact
        // If background re-indexing shifted list ordinal while preserving the exact
        // explicit season/episode coordinate on the same line, match by coordinate.
        val savedLayout = hit.episodes.firstOrNull { it.number == episodeNumber } ?: return null
        val savedTitle = savedLayout.lineEpisodeTitles[lineId] ?: savedLayout.title
        val savedCoord = SeasonEpisodes.explicitEpisode(savedTitle)
        if (savedCoord != null) {
            return detailed.playbackEpisodes.firstOrNull { ep ->
                val line = ep.lines.firstOrNull { it.id == lineId && it.uri.isNotBlank() } ?: return@firstOrNull false
                SeasonEpisodes.explicitEpisode(line.episodeTitle ?: ep.title) == savedCoord
            }
        }
        return null
    }
}
