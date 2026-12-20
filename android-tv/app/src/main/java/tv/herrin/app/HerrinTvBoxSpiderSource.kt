package tv.herrin.app

/**
 * Searches only the currently active Spider already explicitly applied by
 * the user. No implicit JAR/JS install, warehouse switching or bootstrap.
 */
internal class HerrinTvBoxSpiderSource(
    internal val site: TvBoxSite,
    private val bridge: TvBoxSpiderBridge,
    private val diagnosticNode: String? = null,
    private val activate: (suspend () -> Boolean)? = null
) : HerrinFilmSource {
    override val id = "spider:" + site.key
    override val type = HerrinSourceType.TVBOX_SPIDER

    override suspend fun search(identity: HerrinFilmIdentity): List<HerrinSourceMovie> =
        searchInternal(identity, strict = true)

    /** Keep provider hits even if TMDB metadata differs or media is unavailable. */
    suspend fun searchCandidates(identity: HerrinFilmIdentity): List<HerrinSourceMovie> =
        searchInternal(identity, strict = false)

    private suspend fun searchInternal(identity: HerrinFilmIdentity, strict: Boolean): List<HerrinSourceMovie> {
        SpiderDiscoveryTurn.beforeRequest()
        if (activate != null && !activate.invoke())
            throw SourceCandidateFailure(SourceSearchStage.ACTIVATE, SourceSearchOutcome.ACTIVATE_FAILED)
        val found = linkedMapOf<String, HerrinSourceMovie>()
        var failedQueries = false
        val queries = identity.names.map(ArtworkTitle::searchQuery).filter { it.trim().length >= 2 }
            .distinctBy(ArtworkTitle::normalize).take(2)
        val confirmed = hashSetOf<String>()
        for ((index, name) in queries.withIndex()) {
            SpiderDiscoveryTurn.beforeRequest()
            val started = System.nanoTime()
            val search = kotlinx.coroutines.withContext(SpiderRequestBudget(8_000L)) {
                bridge.search(site, name)
            }
            diagnosticNode?.let { node ->
                RuntimeDiagnostics.record("DETAIL", "NODE_QUERY_RETURNED",
                    "MS" to (System.nanoTime() - started) / 1_000_000,
                    "ALIAS" to index.toLong(),
                    "OK" to if (search is SpiderResult.Ready) 1L else 0L, identity = node)
            }
            if (search is SpiderResult.Failure) {
                if (search.workerLost) {
                    if (found.isNotEmpty()) break
                    throw SourceCandidateFailure(SourceSearchStage.SEARCH,SourceSearchOutcome.ERROR,workerLost = true)
                }
                // A deadline leaves the provider draining its previous call.
                // Re-entering that same slot immediately with an alias can burn
                // a second 5.5 s and starve all remaining sites.
                if (search.searchDeadline) {
                    if (found.isNotEmpty()) break
                    throw SourceCandidateFailure(SourceSearchStage.SEARCH, SourceSearchOutcome.TIMEOUT)
                }
                failedQueries = true
                continue
            }
            val films = (search as? SpiderResult.Ready)?.value.orEmpty()
            for (film in films) {
                val kind = ArtworkTitle.identify(film).mediaType ?: identity.mediaType
                val offered = HerrinSourceMovie(
                    sourceId = id, sourceType = type, film = film,
                    mediaType = kind,
                    resolutionClaim = HerrinFilmIdentityMatch.resolutionClaim(
                        film.title + " " + film.subtitle)
                )
                val key = film.spiderVodId ?: film.id
                if (HerrinFilmIdentityMatch.matches(identity, offered)) {
                    confirmed.add(key)
                    found[key] = offered
                } else if (!strict && key !in confirmed) found[key] = offered
            }
            if (confirmed.isNotEmpty()) break
        }
        // An empty alias plus a failed main query is not a negative result.
        // Let discovery use the short failure retry, not the empty-result TTL.
        requireCompleteNegativeSearch(found.isNotEmpty(), failedQueries)
        // Match once per hit. A comparator would repeat title normalization
        // and all regexes for every comparison on every provider.
        if (strict) return found.values.take(60)
        var extra = (60 - confirmed.size).coerceAtLeast(0)
        return found.entries.filter { it.key in confirmed || extra-- > 0 }.take(60).map { it.value }
    }

    suspend fun details(movie: HerrinSourceMovie): SpiderResult<Film> {
        require(movie.sourceId == id && movie.sourceType == type)
        return bridge.details(movie.film)
    }
}

internal fun requireCompleteNegativeSearch(hasResults: Boolean, failedQuery: Boolean) {
    if (!hasResults && failedQuery)
        throw SourceCandidateFailure(SourceSearchStage.SEARCH, SourceSearchOutcome.ERROR)
}
