package tv.herrin.app

import kotlinx.coroutines.withContext

/** Bind protocol operations to one immutable root/site/API/JAR identity. */
internal object HerrinDiscoveryNodes {
    fun id(root: String, site: TvBoxSite, jar: String?) =
        SourceHealthIndex.digest(root + "|" + TvBoxAutoSites.identity(site, jar) + "|" + site.apiType + "|" + SourceHealthIndex.digest(site.extension) + "|" +
            SourceHealthIndex.digest(site.headers.entries.sortedBy { it.key }.joinToString()))

    private fun fingerprint(id: String, site: TvBoxSite, allowHttp: Boolean, identity: HerrinFilmIdentity): String {
        val routing = listOf(id, site.click, site.searchable, site.quickSearch, allowHttp)
        // Old type inference could cache a negative for category-less TV rows.
        val matching = if (identity.mediaType == "tv") routing + "provider-tv-type-v2" else routing
        return SourceHealthIndex.digest(matching.joinToString("\u0000"))
    }

    enum class Eligibility { CMS, PINNED_JAVA, APPROVED_SCRIPT, SEARCH_DISABLED, NO_RUNTIME,
        RUNTIME_UNPINNED, RUNTIME_UNAPPROVED, INACTIVE_SCRIPT, UNSUPPORTED_API }

    fun eligibility(site: TvBoxSite, config: TvBoxConfig.Single, warehouse: String,
        grants: TvBoxSpiderPolicy.Grants): Eligibility {
        if (site.searchable == 0) return Eligibility.SEARCH_DISABLED
        if (site.apiUrl != null) return Eligibility.CMS
        val runtime = TvBoxSpiderPolicy.runtimeIdentity(site, config)
        if (site.scriptApi != null) return if (grants.approves(warehouse, runtime))
            Eligibility.APPROVED_SCRIPT else Eligibility.INACTIVE_SCRIPT
        if (site.spiderApi == null) return Eligibility.UNSUPPORTED_API
        if (runtime.isBlank()) return Eligibility.NO_RUNTIME
        if (TvBoxSpiderPolicy.pinnedJar(runtime) == null) return Eligibility.RUNTIME_UNPINNED
        return if (grants.approves(warehouse, runtime)) Eligibility.PINNED_JAVA else Eligibility.RUNTIME_UNAPPROVED
    }

    fun executable(config: TvBoxConfig.Single, warehouse: String, grants: TvBoxSpiderPolicy.Grants): List<TvBoxSite> =
        config.sites.filter { site ->
            val reason = eligibility(site, config, warehouse, grants)
            RuntimeDiagnostics.record("DETAIL", "PLAN_SITE_" + reason.name,
                identity = id(warehouse, site, config.spiderJar))
            reason == Eligibility.PINNED_JAVA || reason == Eligibility.APPROVED_SCRIPT
        }

    fun create(personals: List<HerrinPersonalSource>, cms: List<Triple<String, TvBoxSite, TvBoxConfig.Single?>>,
        spiders: List<TvBoxSite>, root: String, config: TvBoxConfig.Single?,
        identity: HerrinFilmIdentity, repo: TvBoxVodRepository, allowHttp: Boolean,
        bridge: TvBoxSpiderBridge, consent: Long): List<HerrinSourceDiscovery.Node> {
        val nodes = mutableListOf<HerrinSourceDiscovery.Node>()
        personals.forEach { source ->
            var offers = emptyList<HerrinSourceMovie>()
            nodes += HerrinSourceDiscovery.Node(source.id, source.displayName, source.type,
                search = { source.search(identity).also { offers = it } },
                details = { offer ->
                    if (offers.isEmpty()) offers = source.search(identity)
                    val playlist = HerrinPersonalPlaylistBuilder.createStable(offers.ifEmpty { listOf(offer) }, source::episodeMedia)
                    HerrinSourceDiscovery.Detail(offer.film.copy(playbackEpisodes = playlist.episodes,
                        episodes = playlist.episodes.size), playlist.mediaByLine)
                }, timeoutMs = 1_500, identity = identity, bundledPersonalLayout = true,
                cacheFingerprint = source.discoveryFingerprint)
        }
        cms.forEach { (origin, site, owner) ->
            if (site.searchable == 0) return@forEach
            val source = HerrinTvBoxCmsSource(site, repo, allowHttp)
            val nodeId = id(origin, site, null)
            nodes += HerrinSourceDiscovery.Node(nodeId, site.name, source.type,
                search = { source.searchCandidates(identity) },
                details = { offer ->
                    if(bridge.configurationTicket() != consent) throw SourceCandidateFailure(SourceSearchStage.DETAILS,SourceSearchOutcome.AUTH_REQUIRED)
                    when(val result=source.details(offer)) {
                        is TvBoxVodDetailResult.Ready -> TvBoxCategories.checkedDetail(identity, offer, result.film)
                        is TvBoxVodDetailResult.Error -> throw SourceCandidateFailure(SourceSearchStage.DETAILS,
                            result.httpCode?.let { SourceHealthIndex.httpOutcome(it) } ?: result.outcome)
                    }
                }, site = site, config = owner, identity = identity, cacheFingerprint = fingerprint(nodeId, site, allowHttp, identity))
        }
        if(config != null) spiders.forEach { site ->
            if (site.searchable == 0) return@forEach
            val warmup by lazy { SpiderRuntimeCompat.constructorSibling(site, config, spiders) }
            suspend fun activate(): Boolean {
                SpiderDiscoveryTurn.beforeRequest()
                if(bridge.configurationTicket() != consent) throw SourceCandidateFailure(SourceSearchStage.ACTIVATE,SourceSearchOutcome.AUTH_REQUIRED)
                val started = System.nanoTime()
                val activation = withContext(SpiderRequestBudget(12_000)) {
                    val recovery = if (kotlin.coroutines.coroutineContext[SpiderDiscoveryTurn] == null) warmup else null
                    bridge.browse(site, config, searchOnly = true, warehouse = root, constructorWarmup = recovery)
                }
                val ready = activation is SpiderResult.Ready
                DiscoveryProtocolTrace.phase(site.key,SourceSearchStage.ACTIVATE,
                    if(ready) SourceSearchOutcome.VERIFIED else SourceSearchOutcome.ACTIVATE_FAILED,
                    (System.nanoTime()-started)/1_000_000)
                if (activation is SpiderResult.Failure && activation.workerLost)
                    throw SourceCandidateFailure(SourceSearchStage.ACTIVATE, SourceSearchOutcome.ACTIVATE_FAILED, workerLost = true)
                return ready
            }
            val nodeId = id(root, site, config.spiderJar)
            val source = HerrinTvBoxSpiderSource(site, bridge, nodeId, ::activate)
            nodes += HerrinSourceDiscovery.Node(nodeId, site.name, source.type,
                search = { source.searchCandidates(identity) },
                details = { offer ->
                    // Aggregation switches sessions. Reacquire the exact provider VOD after
                    // restart, never re-sign a stale Film or substitute the TMDB id.
                    if (bridge.configurationTicket() != consent)
                        throw SourceCandidateFailure(SourceSearchStage.ACTIVATE, SourceSearchOutcome.AUTH_REQUIRED)
                    val owned = bridge.isApprovedSourceFilm(offer.film)
                    if (!owned && !activate())
                        throw SourceCandidateFailure(SourceSearchStage.ACTIVATE, SourceSearchOutcome.ACTIVATE_FAILED)
                    run {
                        val fresh = if (owned || bridge.isApprovedSourceFilm(offer.film)) offer else
                            HerrinTvBoxSpiderSource(site, bridge, diagnosticNode = nodeId).searchCandidates(identity)
                                .firstOrNull { it.film.spiderVodId == offer.film.spiderVodId }
                        if (fresh == null || (fresh !== offer && !HerrinFilmIdentityMatch.matches(identity, fresh)))
                            throw SourceCandidateFailure(SourceSearchStage.SEARCH, SourceSearchOutcome.NO_MATCH)
                        SpiderDiscoveryTurn.beforeRequest()
                        when(val result=bridge.details(fresh.film)) {
                            is SpiderResult.Ready -> TvBoxCategories.checkedDetail(identity, fresh, result.value)
                            is SpiderResult.Failure -> throw SourceCandidateFailure(SourceSearchStage.DETAILS,
                                SourceSearchOutcome.ERROR,workerLost = result.workerLost)
                        }
                    }
                }, site = site, config = config, identity = identity,
                cacheFingerprint = fingerprint(nodeId, site, allowHttp, identity),
                ownsOffer = { bridge.configurationTicket() == consent && bridge.isApprovedSourceFilm(it.film) })
        }
        return nodes.distinctBy { it.id }
    }
}
