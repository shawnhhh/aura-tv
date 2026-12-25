package tv.herrin.app

/**
 * A display-only season index over a *single* source Film. None of the source identities,
 * stream URLs, or list indexes are rewritten. A season-line in a CMS playlist is a different
 * playback path from the same numbered episode on the other season-line.
 */
internal data class SeasonEpisode(
    val season: Int,
    val number: Int,
    val source: PlaybackEpisode,
    val lines: List<PlaybackLine>,
    private val versionSources: Map<PlaybackLine, Int> = emptyMap()
) {
    val displayTitle: String get() = if (season < 0) source.title else "第" + number + "集"
    fun preferredLine(previousLineId: String?): PlaybackLine =
        lines.firstOrNull { it.id == previousLineId } ?: lines.first()
    fun sourceNumber(line: PlaybackLine): Int = versionSources[line] ?: source.number
    fun contains(episodeNumber: Int, lineId: String): Boolean =
        lines.any { it.id == lineId && sourceNumber(it) == episodeNumber }
}

internal data class SeasonSection(val number: Int, val episodes: List<SeasonEpisode>)
internal data class SeasonLayout(val sections: List<SeasonSection>) {
    fun find(season: Int, number: Int): SeasonEpisode? =
        sections.firstOrNull { it.number == season }?.episodes?.firstOrNull { it.number == number }
}

internal data class SeasonResume(val entry: SeasonEpisode, val line: PlaybackLine,
                                 val position: WatchPosition)

/** The original id/index/lineId triple must reach every existing player implementation intact. */
internal object SeasonPlayback {
    fun target(film: Film, entry: SeasonEpisode, line: PlaybackLine): PlaybackRequest {
        return requireNotNull(resolve(film, entry, line))
    }

    fun resolve(film: Film, entry: SeasonEpisode, line: PlaybackLine): PlaybackRequest? {
        if (line !in entry.lines) return null
        // Filtering a line copies its display episode. Resolve against the resource
        // with the original number and the complete line (URI, proof and owner).
        val number = entry.sourceNumber(line)
        if (film.playbackEpisodes.singleOrNull { it.number == number }?.lines?.contains(line) != true) return null
        return PlaybackRequest(film.id, number, line.id)
    }

    /** Only a unique consecutive episode in the same season; never bridge a gap. */
    fun adjacent(film: Film, sourceNumber: Int, lineId: String, delta: Int): PlaybackRequest? {
        require(delta == -1 || delta == 1)
        val layout = SeasonEpisodes.fromFilm(film)
        if (layout != null) {
            val current = layout.sections.flatMap { it.episodes }.singleOrNull {
                it.contains(sourceNumber, lineId)
            } ?: return null
            val next = layout.find(current.season, current.number + delta) ?: return null
            return target(film, next, next.preferredLine(lineId))
        }
        val current = film.playbackEpisodes.singleOrNull { it.number == sourceNumber } ?: return null
        val pair = SeasonEpisodes.explicitEpisode(current.title)
        val number = pair?.second ?: SeasonEpisodes.explicitNumber(current.title) ?: return null
        val next = film.playbackEpisodes.singleOrNull {
            if (pair != null) SeasonEpisodes.explicitEpisode(it.title) == (pair.first to number + delta)
            else SeasonEpisodes.explicitNumber(it.title) == number + delta
        } ?: return null
        val line = next.lines.firstOrNull { it.id == lineId } ?: next.lines.firstOrNull() ?: return null
        return PlaybackRequest(film.id, next.number, line.id)
    }

    fun selectedResume(resume: SeasonResume?, season: Int?, episode: Int, line: String): SeasonResume? =
        resume?.takeIf {
            season == null || (it.entry.season == season && it.line.id == line &&
                it.entry.sourceNumber(it.line) == episode)
        }

    fun latest(layout: SeasonLayout, load: (Int, String) -> WatchPosition?): SeasonResume? =
        layout.sections.asSequence().flatMap { section -> section.episodes.asSequence() }
            .flatMap { entry -> entry.lines.asSequence().mapNotNull { line ->
                load(entry.sourceNumber(line), line.id)?.let { SeasonResume(entry, line, it) }
            } }.maxByOrNull { it.position.updatedAtMs }
}

internal object SeasonEpisodes {
    private const val CN_SEASON_NUM = "[0-9一二三四五六七八九十零〇两]{1,3}"
    private val chinesePair = Regex("^第\\s*($CN_SEASON_NUM)\\s*季\\s*(?:第\\s*)?(\\d{1,3})\\s*[集话期]$", RegexOption.IGNORE_CASE)
    private val embeddedChinesePair = Regex("(?<![\\p{L}\\p{N}])第\\s*($CN_SEASON_NUM)\\s*季[\\s·._-]*(?:第\\s*)?(\\d{1,3})\\s*[集话期](?![\\p{L}\\p{N}])")
    private val latinPair = Regex("^S(\\d{1,2})[ ._-]*E(\\d{1,3})$", RegexOption.IGNORE_CASE)
    private val embeddedLatinPair = Regex("(?<![A-Za-z0-9])S(\\d{1,2})[ ._-]?E(\\d{1,3})(?![A-Za-z0-9])", RegexOption.IGNORE_CASE)
    private val seasonRangeGuard = Regex("(?i)(?:全\\s*$CN_SEASON_NUM\\s*季|第?\\s*$CN_SEASON_NUM\\s*季?\\s*[-~至]\\s*第?\\s*$CN_SEASON_NUM\\s*季|season\\s*\\d+\\s*[-~]\\s*(?:season\\s*)?\\d+|(?<![A-Za-z0-9])s0?\\d+\\s*[-~]\\s*s?0?\\d+(?![A-Za-z0-9])|(?<![A-Za-z0-9])e0?\\d+\\s*[-~]\\s*e?0?\\d+(?![A-Za-z0-9]))")
    private val xPair = Regex("^([1-9][0-9]?)x([0-9]{1,3})$", RegexOption.IGNORE_CASE)
    private val englishPair = Regex("^Season\\s*(\\d{1,2})\\s*[/·,._ -]*\\s*Episode\\s*(\\d{1,3})$", RegexOption.IGNORE_CASE)
    private val seasonOnlyChinese = Regex("^第\\s*($CN_SEASON_NUM)\\s*季$")
    private val seasonOnlyEnglish = Regex("^Season\\s*(\\d{1,2})$", RegexOption.IGNORE_CASE)
    private val episodeOnlyChinese = Regex("^第\\s*(\\d{1,3})\\s*[集话期]$")
    private val episodeOnlyEnglish = Regex("^(?:E|EP|Episode)\\s*(\\d{1,3})$", RegexOption.IGNORE_CASE)
    private val episodeOnlyNumber = Regex("^(\\d{1,3})\\s*(?:集|话|期)?$")
    private val titleTrailingChineseSeason = Regex("(?:[\\s·._—-]*)(?:[\\[【(（]\\s*)?第\\s*($CN_SEASON_NUM)\\s*季(?:\\s*[\\]】)）])?$")
    private val titleTrailingEnglishSeason = Regex("(?i)(?:[\\s·._—-]+)(?:[\\[【(（]\\s*)?(?:Season\\s*|S0?)(\\d{1,2})(?:\\s*[\\]】)）])?$")
    private val titleBracketedSeason = Regex("(?i)[\\[【(（]\\s*(?:第\\s*($CN_SEASON_NUM)\\s*季|Season\\s*(\\d{1,2})|S0?(\\d{1,2}))\\s*[\\]】)）]")
    private val titleEmbeddedChineseSeason = Regex("第\\s*($CN_SEASON_NUM)\\s*季")

    private fun parseSeasonDigits(raw: String, allowZero: Boolean = false): Int? {
        val text = raw.trim()
        val num = text.toIntOrNull() ?: ShowGroupMatcher.seasonNumber(text) ?: return null
        val min = if (allowZero) 0 else 1
        return num.takeIf { it in min..99 }
    }

    internal fun explicitEpisode(text: String, allowSpecials: Boolean = false): Pair<Int, Int>? {
        val trimmed = text.trim()
        if (trimmed.isEmpty()) return null
        val exact = sequenceOf(chinesePair, latinPair, xPair, englishPair).mapNotNull { pattern ->
            pattern.matchEntire(trimmed)?.let {
                parseSeasonDigits(it.groupValues[1], allowZero = allowSpecials) to it.groupValues[2].toIntOrNull()
            }
        }.firstOrNull()
        if (exact != null) {
            val (season, number) = exact
            return if (season != null && number != null && number in 1..999) season to number else null
        }
        if (seasonRangeGuard.containsMatchIn(trimmed)) return null
        val embedded = sequenceOf(embeddedLatinPair, embeddedChinesePair).mapNotNull { pattern ->
            val matches = pattern.findAll(trimmed).toList()
            if (matches.size != 1) return@mapNotNull null
            val m = matches.single()
            parseSeasonDigits(m.groupValues[1], allowZero = allowSpecials) to m.groupValues[2].toIntOrNull()
        }.firstOrNull() ?: return null
        val (season, number) = embedded
        return if (season != null && number != null && number in 1..999) season to number else null
    }

    internal fun explicitSeason(text: String): Int? =
        sequenceOf(seasonOnlyChinese, seasonOnlyEnglish).mapNotNull { regex ->
            regex.matchEntire(text.trim())?.groupValues?.get(1)?.let { parseSeasonDigits(it) }
        }.firstOrNull()?.takeIf { it in 1..99 }

    /**
     * Extracts a single unambiguous season number from a provider VOD title such as
     * "克拉克森的农场 第四季 [4K]" or "Clarkson's Farm Season 3 (2024)".
     * Always returns null for multi-season bundles ("全4季", "第1-4季", "S01-S04").
     */
    internal fun isMultiSeasonTitle(title: String): Boolean =
        seasonRangeGuard.containsMatchIn(title.trim())

    internal fun extractTitleSeason(title: String): Int? {
        val raw = title.trim()
        if (raw.isEmpty() || seasonRangeGuard.containsMatchIn(raw)) return null
        val cleaned = ArtworkTitle.searchQuery(raw)
        if (seasonRangeGuard.containsMatchIn(cleaned)) return null
        titleTrailingChineseSeason.find(cleaned)?.groupValues?.get(1)
            ?.let { parseSeasonDigits(it) }?.let { return it }
        titleTrailingEnglishSeason.find(cleaned)?.groupValues?.get(1)
            ?.let { parseSeasonDigits(it) }?.let { return it }
        val bracketMatches = titleBracketedSeason.findAll(cleaned).mapNotNull { m ->
            (m.groupValues[1].ifBlank { m.groupValues[2].ifBlank { m.groupValues[3] } })
                .takeIf(String::isNotBlank)?.let { parseSeasonDigits(it) }
        }.distinct().toList()
        if (bracketMatches.size == 1) return bracketMatches.single()
        val embeddedMatches = titleEmbeddedChineseSeason.findAll(cleaned)
            .filter { it.range.first > 0 }
            .mapNotNull { parseSeasonDigits(it.groupValues[1]) }
            .distinct().toList()
        return embeddedMatches.singleOrNull()
    }

    internal fun explicitNumber(text: String): Int? =
        sequenceOf(episodeOnlyChinese, episodeOnlyEnglish, episodeOnlyNumber).mapNotNull { regex ->
            regex.matchEntire(text.trim())?.groupValues?.get(1)?.toIntOrNull()
        }.firstOrNull()?.takeIf { it in 1..999 }

    /** A single reliable season is *not* a season selector; retain the existing UI. */
    fun fromFilm(
        film: Film,
        allowSingleSeason: Boolean = false,
        includeUnmapped: Boolean = false,
        defaultSeason: Int? = null
    ): SeasonLayout? {
        if (film.playbackEpisodes.isEmpty()) return null
        val fallbackSeason = defaultSeason?.takeIf { it in 1..99 }
        data class Indexed(val season: Int, val number: Int, val source: PlaybackEpisode, val line: PlaybackLine)
        val indexed = film.playbackEpisodes.flatMap { episode ->
            episode.lines.mapNotNull { line ->
                val title = line.episodeTitle ?: episode.title
                val episodePair = explicitEpisode(title, allowSpecials = allowSingleSeason || film.id.startsWith("personal-"))
                val lineSeason = explicitSeason(line.title)
                // Explicitly contradictory hints must not route the wrong season's stream.
                if (episodePair != null && lineSeason != null && episodePair.first != lineSeason)
                    return@mapNotNull null
                val season = episodePair?.first ?: lineSeason ?: fallbackSeason ?: return@mapNotNull null
                val number = episodePair?.second ?: explicitNumber(title)
                    ?: return@mapNotNull null
                Indexed(season, number, episode, line)
            }
        }
        val minimumSeasons = if (allowSingleSeason) 1 else 2
        if (indexed.map { it.season }.distinct().size < minimumSeasons) return null
        val entries = indexed.groupBy { it.season to it.number }.map { (coordinate, rows) ->
            val versions = rows.distinctBy { it.line }
            SeasonEpisode(coordinate.first, coordinate.second, rows.first().source,
                versions.map { it.line }, versions.associate { it.line to it.source.number })
        }
        val sections = entries.groupBy { it.season }.toSortedMap().map { (number, episodes) ->
            SeasonSection(number, episodes.sortedBy { it.number })
        }
        if (sections.size < minimumSeasons) return null
        if (!includeUnmapped) return SeasonLayout(sections)
        val mapped = indexed.mapTo(hashSetOf()) { it.source.number to it.line.id }
        val unresolved = film.playbackEpisodes.mapNotNull { source ->
            val choices = source.lines.filter { (source.number to it.id) !in mapped }
            choices.takeIf { it.isNotEmpty() }?.let { SeasonEpisode(-1, source.number, source, it) }
        }
        return SeasonLayout(if (unresolved.isEmpty()) sections else sections + SeasonSection(-1, unresolved))
    }
}
