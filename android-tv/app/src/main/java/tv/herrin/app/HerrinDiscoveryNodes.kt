package tv.herrin.app

import kotlinx.coroutines.withContext

/** Bind protocol operations to one immutable root/site/API/JAR identity. */
internal object HerrinDiscoveryNodes {
    fun id(root: String, site: TvBoxSite, jar: String?) =
        SourceHealthIndex.digest(root + "|" + TvBoxAutoSites.identity(site, jar) + "|" + site.apiType + "|" + SourceHealthIndex.digest(site.extension) + "|" +
            SourceHealthIndex.digest(site.headers.entries.sortedBy { it.key }.joinToString()))

    private fun fingerprint(id: String, site: TvBoxSite, allowHttp: Boolean) = SourceHealthIndex.digest(
        listOf(id, site.click, site.searchable, site.quickSearch, allowHttp).joinToString("\u0000"))

    enum class Eligibility { CMS, PINNED_JAVA, ACTIVE_SCRIPT, SEARCH_DISABLED, NO_RUNTIME,
        RUNTIME_UNAPPROVED, INACTIVE_SCRIPT, UNSUPPORTED_API }

    fun eligibility(site: TvBoxSite, config: TvBoxConfig.Single, root: String,
        approvedRoot: String, approvedRuntime: String, activeScript: TvBoxSite?): Eligibility {
        if (site.searchable == 0) return Eligibility.SEARCH_DISABLED
        if (site.apiUrl != null) return Eligibility.CMS
        if (site.spiderApi != null) {
            val runtime = site.jar ?: config.spiderJar ?: return Eligibility.NO_RUNTIME
            return if (TvBoxSpiderPolicy.mayRun(false, root, runtime, approvedRoot, approvedRuntime))
                Eligibility.PINNED_JAVA else Eligibility.RUNTIME_UNAPPROVED
        }
        if (site.scriptApi != null) return if (site == activeScript) Eligibility.ACTIVE_SCRIPT else Eligibility.INACTIVE_SCRIPT
        return Eligibility.UNSUPPORTED_API
    }

    fun create(personals: List<HerrinPersonalSource>, cms: List<Triple<String, TvBoxSite, TvBoxConfig.Single?>>,
        spiders: List<TvBoxSite>, root: String, config: TvBoxConfig.Single?,
        identity: HerrinFilmIdentity, repo: TvBoxVodRepository, allowHttp: Boolean,
        bridge: TvBoxSpiderBridge, consent: Long, activeScript: TvBoxSite? = null): List<HerrinSourceDiscovery.Node> {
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
                        is TvBoxVodDetailResult.Ready -> HerrinSourceDiscovery.Detail(result.film)
                        is TvBoxVodDetailResult.Error -> throw SourceCandidateFailure(SourceSearchStage.DETAILS,
                            result.httpCode?.let { SourceHealthIndex.httpOutcome(it) } ?: result.outcome)
                    }
                }, site = site, config = owner, identity = identity, cacheFingerprint = fingerprint(nodeId, site, allowHttp))
        }
        if(config != null) spiders.forEach { site ->
            if (site.searchable == 0) return@forEach
            suspend fun activate(): Boolean {
                if(bridge.configurationTicket() != consent) throw SourceCandidateFailure(SourceSearchStage.ACTIVATE,SourceSearchOutcome.AUTH_REQUIRED)
                val started = System.nanoTime()
                val ready = withContext(SpiderRequestBudget(12_000)) {
                    bridge.browse(site, config, searchOnly = true) is SpiderResult.Ready
                }
                DiscoveryProtocolTrace.phase(site.key,SourceSearchStage.ACTIVATE,
                    if(ready) SourceSearchOutcome.VERIFIED else SourceSearchOutcome.ACTIVATE_FAILED,
                    (System.nanoTime()-started)/1_000_000)
                return ready
            }
            val source = HerrinTvBoxSpiderSource(site, bridge, ::activate)
            val nodeId = id(root, site, config.spiderJar)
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
                            HerrinTvBoxSpiderSource(site, bridge).searchCandidates(identity)
                                .firstOrNull { it.film.spiderVodId == offer.film.spiderVodId }
                        if(fresh == null) throw SourceCandidateFailure(SourceSearchStage.SEARCH,SourceSearchOutcome.NO_MATCH)
                        when(val result=bridge.details(fresh.film)) {
                            is SpiderResult.Ready -> HerrinSourceDiscovery.Detail(result.value)
                            is SpiderResult.Failure -> throw SourceCandidateFailure(SourceSearchStage.DETAILS,SourceSearchOutcome.ERROR)
                        }
                    }
                }, site = site, config = config, identity = identity, cacheFingerprint = fingerprint(nodeId, site, allowHttp))
        }
        if (activeScript != null && config != null && activeScript.searchable != 0 &&
            activeScript.scriptApi != null && activeScript in config.sites) {
            val source = HerrinTvBoxSpiderSource(activeScript, bridge)
            val nodeId = id(root, activeScript, activeScript.scriptApi)
            fun checkAuthority() {
                if (bridge.configurationTicket() != consent || bridge.approvedActiveSiteKey() != activeScript.key)
                    throw SourceCandidateFailure(SourceSearchStage.ACTIVATE, SourceSearchOutcome.AUTH_REQUIRED)
            }
            nodes += HerrinSourceDiscovery.Node(nodeId, activeScript.name, source.type,
                search = { checkAuthority(); source.searchCandidates(identity) },
                details = { offer ->
                    checkAuthority()
                    when (val result = bridge.details(offer.film)) {
                        is SpiderResult.Ready -> HerrinSourceDiscovery.Detail(result.value)
                        is SpiderResult.Failure -> throw SourceCandidateFailure(SourceSearchStage.DETAILS, SourceSearchOutcome.ERROR)
                    }
                }, site = activeScript, config = config, identity = identity,
                cacheFingerprint = fingerprint(nodeId, activeScript, allowHttp))
        }
        return nodes.distinctBy { it.id }
    }
}
