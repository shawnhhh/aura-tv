package tv.herrin.app

import java.text.Normalizer

/** Read explicit coordinates only. A provider's item number can be a version
 * index, so prefer the selected line over a sibling's display label. */
internal object SubtitleEpisode {
    private const val NUM = "[0-9零〇一二两三四五六七八九十百]{1,4}"
    private val seasonMarker = Regex("""(?i)(?:\bseason[\s._-]*|(?<![a-z0-9])s[\s._-]*|s(?=\d{1,3}[. _-]*ep?\d))(\d{1,3})(?!\d)|第\s*($NUM)\s*季""")
    private val episodeMarker = Regex("""(?i)(?<![a-z])(?:episode|ep|e)[\s._-]*(\d{1,4})(?!\d)|(?:第|(?<=季))\s*($NUM)\s*[集话話]""")
    private val cross = Regex("""(?i)(?<![a-z0-9])(\d{1,2})x(\d{1,3})(?!\d)""")
    private val range = Regex("""(?i)(?:(?:episode|ep?|x)[. _-]*\d{1,4}|第\s*\d{1,4}\s*[集话話]?)\s*[-~～至+&]\s*(?:e|第)?\d{1,3}(?!\d|[pk]|bit)|全集|全季|整季|complete[. _-]*season""")

    private fun number(value: String): Int? {
        value.toIntOrNull()?.let { return it }
        var sum = 0
        var n = 0
        for (c in value) when (c) {
            '百', '十' -> { sum += maxOf(n,1) * if (c == '百') 100 else 10; n = 0 }
            else -> {
                val digit = "零一二三四五六七八九".indexOf(when(c) { '〇' -> '零'; '两' -> '二'; else -> c })
                if (digit < 0) return null
                n = n * 10 + digit
            }
        }
        return (sum + n).takeIf { value.isNotEmpty() }
    }

    data class Markers(val seasons: Set<Int>, val episodes: Set<Int>, val multiple: Boolean) {
        val season get() = seasons.singleOrNull()
        val episode get() = episodes.singleOrNull()
        fun matches(expectedSeason: Int?, expectedEpisode: Int?): Boolean {
            if (expectedEpisode == null) return true
            if (multiple || episode != expectedEpisode) return false
            return if (expectedSeason == null) seasons.isEmpty() else season == expectedSeason
        }
    }

    fun read(label: String): Markers {
        val value = Normalizer.normalize(label.take(1024), Normalizer.Form.NFKC)
        fun collect(rx: Regex) = rx.findAll(value).mapNotNull {
            number(it.groupValues[1].ifEmpty { it.groupValues[2] })
        }.toMutableSet()
        val seasons = collect(seasonMarker)
        val episodes = collect(episodeMarker)
        cross.findAll(value).forEach {
            seasons += it.groupValues[1].toInt()
            episodes += it.groupValues[2].toInt()
        }
        return Markers(seasons, episodes, seasons.size > 1 || episodes.size > 1 || range.containsMatchIn(value))
    }

    fun isSeries(film: Film): Boolean = !DetailPlaybackSelection.isMovie(film) &&
        (film.episodes > 1 || film.playbackEpisodes.size > 1 || film.tmdbTvId != null ||
            (film.indexedTmdbKey ?: film.id).startsWith("tmdb-tv-") || film.category in setOf("剧集", "电视剧"))

    fun selected(film: Film, sourceIndex: Int, lineId: String): DetailPlaybackSelection.Coordinate? {
        if (DetailPlaybackSelection.isMovie(film)) return null
        val entry = film.playbackEpisodes.firstOrNull { it.number == sourceIndex }
        val line = entry?.lines?.firstOrNull { it.id == lineId }
        val label = line?.episodeTitle?.takeIf(String::isNotBlank) ?: entry?.title.orEmpty()
        val explicit = read(label)
        val lineSeason = read(line?.title.orEmpty()).season
        val numbered = SeasonEpisodes.explicitNumber(label)
        if (!isSeries(film) && explicit.episode == null) return null
        if (explicit.multiple || (lineSeason != null && explicit.season != null &&
                lineSeason != explicit.season)) return null
        val episode = (explicit.episode ?: numbered ?: sourceIndex).takeIf { it > 0 } ?: return null
        val season = explicit.season ?: lineSeason ?: read(film.title).season ?: 1
        return DetailPlaybackSelection.Coordinate(season, episode)
    }

    fun suffix(title: String, season: Int?, episode: Int?): String {
        if (episode == null || episode <= 0) return ""
        val named = read(title)
        if (named.matches(season, episode)) return ""
        val part = when {
            season == null || season == named.season -> ""
            season == 0 -> "特别篇 "
            else -> "第" + season + "季 "
        }
        return part + "第" + episode + "集"
    }
}
