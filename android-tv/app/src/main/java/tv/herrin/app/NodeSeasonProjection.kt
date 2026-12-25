package tv.herrin.app

/**
 * Projects a single external node's per-season VOD hits (e.g. Clarkson's Farm S1/S2/S3/S4
 * returned as separate search hits on one TVBox Spider node) into accurate, ascending season
 * tabs and non-duplicated route pills without altering any provider ID, proof, or media URL.
 */
internal data class NodeSeasonHitTab(
    val season: Int, // > 0 for verified seasons; -1 for unmapped/multi-season hits
    val hit: HerrinSourceDiscovery.Hit,
    val label: String
)

internal data class NodeSeasonPlan(
    val tabs: List<NodeSeasonHitTab>,
    val activeHitSeason: Int?,
    val hitSeasons: Map<String, Int?>
) {
    /** True when the active node exposes 2+ distinct explicit seasons across separate VOD hits. */
    val hasMultiHitSeasons: Boolean get() = tabs.count { it.season > 0 } >= 2
}

internal object NodeSeasonProjection {
    /**
     * Resolves an authoritative single season number for a hit when it represents one season,
     * returning null for movies, multi-season bundles ("全4季"), or genuinely unnumbered entries.
     */
    fun hitSingleSeason(hit: HerrinSourceDiscovery.Hit): Int? {
        if (hit.node.bundledPersonalLayout) return null
        val preview = hit.previewEpisodes()
        if (preview.isNotEmpty()) {
            val embeddedSeasons = preview.asSequence()
                .flatMap { ep -> ep.lines.asSequence().map { line -> ep to line } }
                .mapNotNull { (ep, line) ->
                    val label = line.episodeTitle ?: ep.title
                    SeasonEpisodes.explicitEpisode(label)?.first
                        ?: SeasonEpisodes.explicitSeason(line.title)
                }
                .distinct()
                .toList()
            if (embeddedSeasons.size >= 2) return null // Multi-season bundle handled inside one hit
            if (embeddedSeasons.size == 1) return embeddedSeasons.single()
        }
        hit.titleSeason?.takeIf { it in 1..99 }?.let { return it }
        return SeasonEpisodes.extractTitleSeason(hit.movie.film.title)
    }

    /**
     * Builds the per-node season mapping for all ready hits belonging to [nodeId].
     * Handles the common TVBox convention where Seasons 2..N carry "第二季/第三季/第四季"
     * while Season 1 is titled with the bare show name and premiere year.
     */
    fun build(
        nodeHits: List<HerrinSourceDiscovery.Hit>,
        selectedHitKey: String?,
        isMovie: Boolean,
        targetPremiereYear: Int?
    ): NodeSeasonPlan {
        if (isMovie || nodeHits.isEmpty() || nodeHits.any { it.node.bundledPersonalLayout }) {
            return NodeSeasonPlan(emptyList(), null, emptyMap())
        }
        val rawMap = linkedMapOf<String, Int?>()
        val isMultiSeasonBundle = hashSetOf<String>()
        for (hit in nodeHits) {
            val preview = hit.previewEpisodes()
            val embeddedSeasons = preview.asSequence()
                .flatMap { ep -> ep.lines.asSequence().map { line -> ep to line } }
                .mapNotNull { (ep, line) ->
                    val label = line.episodeTitle ?: ep.title
                    SeasonEpisodes.explicitEpisode(label)?.first
                        ?: SeasonEpisodes.explicitSeason(line.title)
                }
                .distinct()
                .toList()
            if (embeddedSeasons.size >= 2) {
                isMultiSeasonBundle.add(hit.key)
                rawMap[hit.key] = null
            } else {
                rawMap[hit.key] = embeddedSeasons.singleOrNull()
                    ?: hit.titleSeason?.takeIf { it in 1..99 }
                    ?: SeasonEpisodes.extractTitleSeason(hit.movie.film.title)
            }
        }

        // Common TVBox pattern: Seasons 2..N carry explicit season suffixes while Season 1
        // uses the bare show name and premiere year (e.g. "克拉克森的农场" 2021 alongside S2/S3/S4).
        val explicitSeasons = rawMap.values.filterNotNull().toSet()
        if (explicitSeasons.any { it >= 2 } && 1 !in explicitSeasons) {
            val unnumbered = nodeHits.filter { hit ->
                rawMap[hit.key] == null &&
                    hit.key !in isMultiSeasonBundle &&
                    hit.episodes.size in 1..30 &&
                    !SeasonEpisodes.isMultiSeasonTitle(hit.movie.film.title)
            }
            val yearMatched = if (targetPremiereYear != null) {
                unnumbered.filter { hit ->
                    val y = hit.yearHint ?: hit.movie.film.year.toIntOrNull()
                    y != null && kotlin.math.abs(y - targetPremiereYear) <= 1
                }
            } else emptyList()
            val inferredS1 = when {
                yearMatched.size == 1 -> yearMatched.single()
                yearMatched.isEmpty() && unnumbered.size == 1 &&
                    (targetPremiereYear == null || (unnumbered.single().yearHint ?: unnumbered.single().movie.film.year.toIntOrNull()) == null) ->
                    unnumbered.single()
                else -> null
            }
            if (inferredS1 != null) {
                rawMap[inferredS1.key] = 1
            }
        }

        val distinctSeasons = rawMap.values.filterNotNull().distinct().sorted()
        val tabs = if (distinctSeasons.size >= 2) {
            buildList {
                for (season in distinctSeasons) {
                    val candidates = nodeHits.filter { rawMap[it.key] == season }
                    val representative = candidates.firstOrNull { it.key == selectedHitKey }
                        ?: candidates.maxByOrNull { it.episodes.size }
                        ?: candidates.first()
                    add(NodeSeasonHitTab(season, representative, "第${season}季"))
                }
                val unmapped = nodeHits.filter { rawMap[it.key] == null }
                if (unmapped.isNotEmpty()) {
                    val representative = unmapped.firstOrNull { it.key == selectedHitKey } ?: unmapped.first()
                    add(NodeSeasonHitTab(-1, representative, "其他"))
                }
            }
        } else emptyList()

        val activeSeason = selectedHitKey?.let { rawMap[it] }
        return NodeSeasonPlan(tabs, activeSeason, rawMap)
    }

    /**
     * When auto-selecting an initial hit for a TV/variety node, prefer the lowest explicit
     * season (e.g. Season 1) instead of arbitrary newest-first provider search ordering.
     */
    fun preferredInitialHit(
        nodeHits: List<HerrinSourceDiscovery.Hit>,
        isMovie: Boolean,
        targetPremiereYear: Int?
    ): HerrinSourceDiscovery.Hit? {
        if (nodeHits.isEmpty()) return null
        if (isMovie || nodeHits.size == 1) return nodeHits.first()
        val plan = build(nodeHits, null, isMovie = false, targetPremiereYear = targetPremiereYear)
        val firstSeasonTab = plan.tabs.firstOrNull { it.season > 0 }
        return firstSeasonTab?.hit ?: nodeHits.first()
    }

    /**
     * Disambiguates route pill labels ONLY when multiple non-movie hits on the same node
     * carry explicit season numbers and share an identical line label (e.g. "专线").
     * Never appends arbitrary numeric indices to movie or unnumbered route names.
     */
    fun routeLabel(
        hit: HerrinSourceDiscovery.Hit,
        lineId: String,
        index: Int,
        duplicateLabelCount: Int,
        hitSeason: Int?,
        isMovie: Boolean = false
    ): String {
        val base = discoveryRouteLabel(hit, lineId, index)
        if (isMovie || duplicateLabelCount <= 1 || hitSeason == null || hitSeason <= 0) return base
        return "第${hitSeason}季 · $base"
    }
}
