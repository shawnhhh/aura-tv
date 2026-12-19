package tv.herrin.app

import kotlinx.coroutines.*
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.nio.file.Files
import java.time.LocalDate
import java.util.concurrent.atomic.AtomicInteger

class TmdbBrowseRepositoryTest {
    @Test fun movieAndSeriesPrimeBeforeOtherRailsAndRestoreWithoutFetchingAgain(): Unit = runBlocking {
        val directory = Files.createTempDirectory("category-first").toFile()
        val fixture = TmdbBrowseFixture()
        val pages = listOf(TmdbBrowsePage.MOVIE, TmdbBrowsePage.SERIES)
        try {
            val first = TmdbBrowseState(TmdbBrowseRepository(fixture, directory), "fixture")
            for (page in pages) {
                first.primeCategory(page)
                assertTrue(first.films(page).isNotEmpty())
                assertEquals(0,first.row(TmdbRailSpec(page, TmdbRailKind.LATEST)).page)
            }
            fixture.requests.clear()
            val next = TmdbBrowseState(TmdbBrowseRepository(fixture, directory), "fixture")
            next.restoreCategories()
            pages.forEach { page ->
                assertEquals(first.films(page).map { it.id }, next.films(page).map { it.id })
                next.primeCategory(page)
            }
            assertTrue(fixture.requests.isEmpty())
        } finally { directory.deleteRecursively() }
    }

    @Test fun freshCategoryCacheSurvivesReentryAndRecreationWithoutNetworkButRetryRefreshes(): Unit = runBlocking {
        val directory = Files.createTempDirectory("tmdb-category-reentry").toFile()
        val fixture = TmdbBrowseFixture()
        val pages = listOf(TmdbBrowsePage.HOME, TmdbBrowsePage.MOVIE, TmdbBrowsePage.SERIES, TmdbBrowsePage.ANIME)
        try {
            val seed = TmdbBrowseState(TmdbBrowseRepository(fixture, directory), "fixture")
            pages.forEach { seed.refresh(it) }
            fixture.requests.clear()
            val state = TmdbBrowseState(TmdbBrowseRepository(fixture, directory), "fixture")
            repeat(2) { pages.forEach { state.hydrate(it); state.refresh(it) } }
            assertTrue("Fresh cache must not restart list or release proof requests", fixture.requests.isEmpty())
            val hot = TmdbRailSpec(TmdbBrowsePage.MOVIE, TmdbRailKind.HOT)
            assertEquals("tmdb-movie-11", state.row(hot).entries.first().film.id)
            fixture.variant = 1
            state.retry(hot)
            assertEquals("Explicit retry still replaces metadata", "tmdb-movie-12", state.row(hot).entries.first().film.id)
            assertTrue(fixture.requests.any { it.contains("/discover/movie") })
        } finally { directory.deleteRecursively() }
    }

    private val day = LocalDate.of(2026, 11, 9)
    private fun movie(vararg types: Pair<Int, String>) = JSONObject().put("id", 1).put("release_dates",
        JSONObject().put("results", JSONArray().put(JSONObject().put("release_dates", JSONArray().apply {
            types.forEach { (type, day) -> put(JSONObject().put("type", type).put("release_date", day)) }
        }))))
    @Test fun hotMetadataPublishesBeforeSlowProofAndLatestStillRequiresProof(): Unit = runBlocking {
        val proofStarted = CompletableDeferred<Unit>()
        val release = java.util.concurrent.CountDownLatch(1)
        val fixture = TmdbBrowseFixture()
        val repo = TmdbBrowseRepository(ArtworkJsonFetcher { url, token ->
            if (Regex(".*/(movie|tv)/[0-9]+.*").matches(url)) {
                proofStarted.complete(Unit)
                check(release.await(5, java.util.concurrent.TimeUnit.SECONDS))
            }
            fixture.load(url,token)
        })
        val previews = CompletableDeferred<TmdbBrowseBatch>()
        val pending = async { repo.load(TmdbRailSpec(TmdbBrowsePage.HOME,TmdbRailKind.HOT),1,"fixture", onPreview={ previews.complete(it) }) }
        try {
            val first = withTimeout(2000) { previews.await() }
            assertTrue(first.entries.isNotEmpty())
            assertTrue(first.entries.all { it.availability.state == TmdbAvailability.UNKNOWN })
            assertFalse("Hot lists must not request per-title proof", proofStarted.isCompleted)
            assertTrue(first.entries.none { repo.eligible(TmdbRailSpec(TmdbBrowsePage.MOVIE,TmdbRailKind.LATEST),it) })
        } finally { release.countDown() }
        assertTrue(pending.await().entries.isNotEmpty())
    }

    @Test fun concurrentListRequestsAreDeduplicatedWithoutDetailExpansion(): Unit = runBlocking {
        val fixture=TmdbBrowseFixture().apply { dense=true }
        val repo=TmdbBrowseRepository(fixture)
        val spec=TmdbRailSpec(TmdbBrowsePage.HOME,TmdbRailKind.HOT)
        val batches=List(3) { async { repo.load(spec,1,"fixture") } }.awaitAll()
        assertTrue(batches.all { it.entries.size==20 })
        assertEquals(1,fixture.requests.count { it.contains("/trending/all/week") })
        assertFalse(fixture.requests.any { Regex("/(movie|tv)/[0-9]+").containsMatchIn(it) })
    }

    @Test fun replacementRefreshWaitsForCancelledOwnerAndStillUpdatesFocusedRailCache(): Unit = runBlocking {
        val directory=Files.createTempDirectory("tmdb-replace-refresh").toFile()
        val spec=TmdbRailSpec(TmdbBrowsePage.HOME,TmdbRailKind.HOT)
        val entered=CompletableDeferred<Unit>()
        val release=java.util.concurrent.CountDownLatch(1)
        val firstOnly=java.util.concurrent.atomic.AtomicBoolean(true)
        val changed=TmdbBrowseFixture().apply { variant=1 }
        var initial:Job?=null
        try {
            TmdbBrowseRepository(TmdbBrowseFixture(),directory).load(spec,1,"fixture")
            val repo=TmdbBrowseRepository(ArtworkJsonFetcher { url,key ->
                if(url.contains("/trending/all/week") &&firstOnly.compareAndSet(true,false)) {
                    entered.complete(Unit)
                    // Deliberately model a transport still retiring after cancel.
                    // The test owner always releases it in finally.
                    while(true) try { release.await(); break } catch(_:InterruptedException) { }
                }
                changed.load(url,key)
            },directory)
            val state=TmdbBrowseState(repo,"fixture")
            state.hydrate(TmdbBrowsePage.HOME);state.focus(spec.key)
            initial=launch { state.refresh(TmdbBrowsePage.HOME,true) }
            withTimeout(2000) { entered.await() }
            initial.cancel()
            val replacement=async { state.refresh(TmdbBrowsePage.HOME,true) }
            delay(50)
            release.countDown()
            initial.join()
            withTimeout(5000) { replacement.await() }
            assertTrue("replacement must write the new first page",repo.cached(spec,1,"fixture")!!.entries.any{it.film.id=="tmdb-movie-12"})
            assertEquals("focused posters retain their old order","tmdb-movie-11",state.row(spec).entries.first().film.id)
            state.focus(null)
            assertEquals("new page appears after focus leaves","tmdb-movie-12",state.row(spec).entries.first().film.id)
        } finally { release.countDown();initial?.cancelAndJoin();directory.deleteRecursively() }
    }

    @Test fun deferredRefreshCannotErasePagesLoadedWhileFocused(): Unit = runBlocking {
        val fixture = TmdbBrowseFixture()
        val state = TmdbBrowseState(TmdbBrowseRepository(fixture), "fixture")
        val spec = TmdbRailSpec(TmdbBrowsePage.MOVIE, TmdbRailKind.LATEST)
        state.refresh(TmdbBrowsePage.MOVIE)
        state.focus(spec.key)
        state.refresh(TmdbBrowsePage.MOVIE, true)
        state.more(spec)
        val paged = state.row(spec).entries.map { it.film.id }
        assertEquals(2, state.row(spec).page)
        assertTrue(paged.size > 1)
        state.focus(null)
        assertEquals(paged, state.row(spec).entries.map { it.film.id })
        assertEquals(2, state.row(spec).page)
        assertEquals(paged.size, paged.toSet().size)
    }

    @Test fun focusedPaginationDoesNotPublishDeferredReplacementIdentities(): Unit = runBlocking {
        val fixture = TmdbBrowseFixture()
        val state = TmdbBrowseState(TmdbBrowseRepository(fixture), "fixture")
        val spec = TmdbRailSpec(TmdbBrowsePage.HOME, TmdbRailKind.HOT)
        state.refresh(TmdbBrowsePage.HOME)
        val initial = state.row(spec).entries.map { it.film.id }
        assertTrue(initial.contains("tmdb-movie-11"))
        assertFalse(initial.contains("tmdb-movie-12"))
        state.focus(spec.key)
        fixture.variant = 1
        state.refresh(TmdbBrowsePage.HOME, true)
        state.more(spec)
        val paged = state.row(spec).entries.map { it.film.id }
        assertEquals(2, state.row(spec).page)
        assertEquals(initial, paged.take(initial.size))
        assertFalse("Deferred refresh must not leak through overlapping next page",
            paged.contains("tmdb-movie-12"))
        assertTrue("Real new page content must remain available", paged.size > initial.size)
        state.focus(null)
        val refreshed = state.row(spec).entries.map { it.film.id }
        assertTrue(refreshed.contains("tmdb-movie-12"))
        assertTrue(refreshed.containsAll(paged))
        assertEquals(refreshed.size, refreshed.toSet().size)
        assertEquals(2, state.row(spec).page)
    }

    @Test fun failedNextPageRetryRequestsFailedPageAndRetainsContent(): Unit = runBlocking {
        val fixture = TmdbBrowseFixture()
        val state = TmdbBrowseState(TmdbBrowseRepository(fixture), "fixture")
        val spec = TmdbRailSpec(TmdbBrowsePage.MOVIE, TmdbRailKind.LATEST)
        state.refresh(TmdbBrowsePage.MOVIE)
        val initial = state.row(spec).entries
        fixture.offline = true
        state.more(spec)
        assertTrue(state.row(spec).error)
        assertEquals(initial, state.row(spec).entries)
        assertEquals(1, state.row(spec).page)
        fixture.offline = false
        state.retry(spec)
        assertFalse(state.row(spec).error)
        assertEquals(2, state.row(spec).page)
        assertTrue(state.row(spec).entries.containsAll(initial))
        assertTrue(state.row(spec).entries.size > initial.size)
    }

    @Test fun releaseProofDoesNotConfuseTheatricalFutureOrUnknownWithDigital() {
        assertEquals(TmdbAvailability.THEATRICAL_ONLY, TmdbReleaseEvidence.evaluate("movie", movie(3 to "2026-01-01"), day).state)
        assertEquals(TmdbAvailability.UPCOMING, TmdbReleaseEvidence.evaluate("movie", movie(4 to "2026-11-10"), day).state)
        assertEquals(TmdbAvailability.AVAILABLE, TmdbReleaseEvidence.evaluate("movie", movie(4 to "2026-11-09"), day).state)
        assertEquals(TmdbAvailability.AVAILABLE, TmdbReleaseEvidence.evaluate("movie", movie(6 to "2020-01-01"), day).state)
        assertEquals(TmdbAvailability.UNKNOWN, TmdbReleaseEvidence.evaluate("movie", JSONObject().put("release_date","2020-01-01"), day).state)
        assertEquals(TmdbAvailability.UNKNOWN, TmdbReleaseEvidence.evaluate("movie", movie(4 to "invalid"), day).state)
        assertEquals(TmdbAvailability.AVAILABLE, TmdbReleaseEvidence.evaluate("movie", movie(5 to "2020-01-01"), day).state)
    }
    @Test fun tvNeedsActualEpisodeAndStatusNotOnlyAFirstAirDate() {
        val detail = JSONObject().put("first_air_date","2026-01-01").put("status","Returning Series")
        assertEquals(TmdbAvailability.UNKNOWN, TmdbReleaseEvidence.evaluate("tv",detail,day).state)
        detail.put("number_of_episodes",12).put("last_air_date","2026-02-01")
        assertEquals(TmdbAvailability.AVAILABLE, TmdbReleaseEvidence.evaluate("tv",detail,day).state)
        detail.put("first_air_date","2027-01-01")
        assertEquals(TmdbAvailability.UPCOMING, TmdbReleaseEvidence.evaluate("tv",detail,day).state)
    }
    @Test fun animeUsesReviewedIdAndCollectionMembershipAndRetainsMovieIdentity(): Unit = runBlocking {
        assertEquals("电影",TmdbAnimeIp.category("movie",129,setOf(16),null,emptyMap()))
        assertEquals("电影",TmdbAnimeIp.category("movie",980477,setOf(16),null,emptyMap()))
        assertEquals("电影",TmdbAnimeIp.category("movie",999,setOf(16),null,emptyMap()))
        assertEquals("动漫",TmdbAnimeIp.category("movie",635302,setOf(16),null,emptyMap()))
        assertEquals("动漫",TmdbAnimeIp.category("movie",317442,setOf(16),null,emptyMap()))
        assertEquals("动漫",TmdbAnimeIp.category("movie",1017204,setOf(16),null,emptyMap()))
        assertEquals("动漫",TmdbAnimeIp.category("movie",999,setOf(16),7,mapOf(7 to 85937)))
        assertEquals("电影",TmdbAnimeIp.category("movie",999,setOf(28),7,mapOf(7 to 85937)))
        val fixture=TmdbBrowseFixture()
        val repo=TmdbBrowseRepository(fixture)
        val batch=repo.load(TmdbRailSpec(TmdbBrowsePage.ANIME,TmdbRailKind.HOT),1,"fixture")
        val movie=batch.entries.first { it.film.id=="tmdb-movie-635302" }
        assertEquals("movie",movie.type)
        assertNull(movie.film.tmdbTvId)
        assertEquals("movie" to 635302,HerrinTmdbDiscovery().identity(movie.film))
    }
    private fun domesticEntry(id: Int,countries:Set<String>) = TmdbBrowseEntry(
        Film("tmdb-movie-$id","Original","","电影","2026","",1),"movie",countries,
        TmdbReleaseProof(TmdbAvailability.AVAILABLE,day),1000,1.0,JSONObject(),JSONObject())
    @Test fun domesticBlocksAreEightTwoTwoAndCoproductionsUseOnlyOneSlot() {
        val rows=(1..30).map { domesticEntry(it,setOf("CN")) }+(31..40).map { domesticEntry(it,setOf("HK")) }+
            (41..50).map { domesticEntry(it,setOf("TW")) }+domesticEntry(1,setOf("CN","HK","TW"))
        val result=TmdbDomesticAllocator.allocate(rows,24)
        assertEquals(24,result.size);assertEquals(24,result.map{it.film.id}.distinct().size)
        assertEquals("tmdb-movie-1",result.first().film.id)
        result.chunked(12).forEach { block ->
            assertEquals(8,block.count{"CN" in it.countries})
            assertEquals(2,block.count{"HK" in it.countries})
            assertEquals(2,block.count{"TW" in it.countries})
        }
        val spill=TmdbDomesticAllocator.allocate(rows.filter{"HK" !in it.countries && "TW" !in it.countries},12)
        assertEquals(12,spill.size)
    }
    @Test fun fiveCategoriesHaveFourIndependentSpecsAndOfficialEndpoints() {
        for(page in TmdbBrowsePage.entries.filter{it!=TmdbBrowsePage.HOME}) {
            val specs=TmdbRailSpec.forPage(page)
            assertEquals(4,specs.size);assertEquals(4,specs.map{it.key}.distinct().size)
            assertEquals(listOf("热门"+page.label,"国内热门","最新上线","高分"+page.label),specs.map{it.title})
            for(spec in specs) for(type in spec.types) {
                val urls=spec.endpoints(type,day,if(spec.kind==TmdbRailKind.DOMESTIC)"HK" else null)
                assertTrue(urls.all{it.startsWith("/trending/")||it.startsWith("/discover/")})
                if(spec.kind==TmdbRailKind.LATEST&&type=="movie")assertTrue(urls.single().contains("with_release_type=4%7C5%7C6"))
                if(spec.kind==TmdbRailKind.RATED)assertTrue(urls.single().contains("vote_count.gte="))
            }
        }
        assertEquals(listOf("热门推荐","国内热门","最新上线"),TmdbRailSpec.forPage(TmdbBrowsePage.HOME).map{it.title})
    }
    @Test fun everyRailFetchesCachesAndPaginatesWithoutPrivateSourceCalls(): Unit = runBlocking {
        val fixture=TmdbBrowseFixture();val directory=Files.createTempDirectory("tmdb-browse").toFile()
        try {
            val repo=TmdbBrowseRepository(fixture,directory)
            for(page in TmdbBrowsePage.entries)for(spec in TmdbRailSpec.forPage(page)) {
                val first=repo.load(spec,1,"fixture")
                assertTrue("Empty "+spec.key,first.entries.isNotEmpty())
                if(spec.kind==TmdbRailKind.LATEST) assertTrue(first.entries.all{it.availability.state==TmdbAvailability.AVAILABLE})
                assertTrue(first.entries.all{page==TmdbBrowsePage.HOME || it.film.category==page.label ||
                    (page==TmdbBrowsePage.ANIME && spec.kind==TmdbRailKind.LATEST && it.type=="movie" &&
                        it.raw.optJSONArray("genre_ids")?.let { a -> (0 until a.length()).any { i -> a.optInt(i)==16 } }==true)})
                assertEquals(first.entries.map{it.film.id},repo.cached(spec,1,"fixture")!!.entries.map{it.film.id})
                val next=repo.load(spec,2,"fixture");assertEquals(2,next.page)
            }
            assertTrue(fixture.requests.all{it.startsWith(TmdbEndpoints.PRIMARY)})
            fixture.offline=true
            val offline=TmdbBrowseRepository(fixture,directory)
            assertTrue(offline.cached(TmdbRailSpec(TmdbBrowsePage.HOME,TmdbRailKind.HOT),1,"fixture")!!.entries.isNotEmpty())
            assertNull(offline.cached(TmdbRailSpec(TmdbBrowsePage.HOME,TmdbRailKind.HOT),1,"other-account"))
            assertThrows(java.io.IOException::class.java) { runBlocking {
                offline.load(TmdbRailSpec(TmdbBrowsePage.HOME,TmdbRailKind.HOT),1,"fixture",true)
            } }
        } finally { directory.deleteRecursively() }
    }
    @Test fun stateRetainsFocusedOrderAndCacheOnFailureAndCanRetry(): Unit = runBlocking {
        val fixture=TmdbBrowseFixture();val repo=TmdbBrowseRepository(fixture)
        val state=TmdbBrowseState(repo,"fixture");val spec=TmdbRailSpec(TmdbBrowsePage.MOVIE,TmdbRailKind.HOT)
        state.refresh(TmdbBrowsePage.MOVIE)
        val first=state.row(spec).entries.map{it.film.id}
        assertTrue(first.isNotEmpty());state.focus(spec.key)
        fixture.variant=1
        state.refresh(TmdbBrowsePage.MOVIE,true)
        assertEquals(first,state.row(spec).entries.map{it.film.id})
        state.focus(null)
        val updated=state.row(spec).entries.map{it.film.id}
        assertNotEquals(first,updated)
        fixture.offline=true;state.refresh(TmdbBrowsePage.MOVIE,true)
        assertTrue(state.row(spec).error);assertEquals(updated,state.row(spec).entries.map{it.film.id})
        fixture.offline=false;state.retry(spec);assertFalse(state.row(spec).error)
        state.more(spec);assertEquals(2,state.row(spec).page)
        assertEquals(state.row(spec).entries.size,state.row(spec).entries.map{it.film.id}.distinct().size)
    }
    @Test fun networkConcurrencyIsBoundedAndRunsOffCallerThread(): Unit = runBlocking {
        val original=Thread.currentThread();val active=AtomicInteger();val maximum=AtomicInteger()
        val fixture=TmdbBrowseFixture()
        val repo=TmdbBrowseRepository(ArtworkJsonFetcher{url,token->
            assertNotSame(original,Thread.currentThread())
            val n=active.incrementAndGet();maximum.updateAndGet{maxOf(it,n)}
            try {Thread.sleep(2);fixture.load(url,token)}finally{active.decrementAndGet()}
        })
        TmdbBrowseState(repo,"fixture").refresh(TmdbBrowsePage.HOME)
        assertTrue(maximum.get() in 1..3)
    }

    @Test fun listClassificationDoesNotFetchFullDetailsForUnreviewedAnimeMovies(): Unit = runBlocking {
        val fixture=TmdbBrowseFixture()
        val repo=TmdbBrowseRepository(fixture)
        val batch=repo.load(TmdbRailSpec(TmdbBrowsePage.ANIME,TmdbRailKind.HOT),1,"fixture")
        assertTrue(batch.entries.isNotEmpty())
        assertFalse(fixture.requests.any { Regex("/(movie|tv)/[0-9]+").containsMatchIn(it) })
        assertEquals("动漫",repo.cachedClassification("movie",635302,setOf(16),"fixture"))
        assertEquals("电影",repo.cachedClassification("movie",999,setOf(16),"fixture"))
    }
    @Test fun imageSizesAndUnknownStatusRemainExplicit() {
        val film=HerrinTmdbDiscovery().parsePage("""{"results":[{"id":129,"title":"Original","genre_ids":[16],"poster_path":"/poster.jpg","backdrop_path":"/hero.jpg"}]}""","movie").single()
        assertTrue(film.artworkUrl!!.contains("/w500/"))
        assertTrue(film.backdropUrl!!.contains("/original/"))
        assertEquals("电影",film.category)
        assertEquals(TmdbAvailability.UNKNOWN,TmdbReleaseEvidence.evaluate("movie",JSONObject(),day).state)
    }

    @Test fun coProductionMatchingDoesNotConsumeTheOnlyHongKongSlotsForTheMainlandQuota() {
        val rows=(1..8).map{domesticEntry(it,setOf("CN","HK"))}+
            (9..16).map{domesticEntry(it,setOf("CN"))}+(17..18).map{domesticEntry(it,setOf("TW"))}
        val result=TmdbDomesticAllocator.allocate(rows,12)
        assertEquals(12,result.size);assertEquals(12,result.map{it.film.id}.distinct().size)
        assertEquals(8,result.count{it.domesticRegion=="CN"})
        assertEquals(2,result.count{it.domesticRegion=="HK"})
        assertEquals(2,result.count{it.domesticRegion=="TW"})
    }

    @Test fun searchUsesCachedClassificationOffTheCallerThread(): Unit = runBlocking {
        val caller=Thread.currentThread()
        val discovery=HerrinTmdbDiscovery(ArtworkJsonFetcher {_,_->
            """{"page":1,"total_pages":1,"results":[{"media_type":"movie","id":129,"title":"Original","genre_ids":[16]}]}"""
        }, browseClassification={type,id,genres->
            assertNotSame(caller,Thread.currentThread())
            TmdbAnimeIp.category(type,id,genres,null,emptyMap())
        })
        assertEquals("电影",discovery.search("Original","fixture").films.single().category)
    }
    @Test fun repositoryFiltersReleaseEvidenceWithoutReorderingTheSurvivingWeeklyTrend(): Unit = runBlocking {
        val requests=mutableListOf<String>()
        val fetcher=ArtworkJsonFetcher { url,_ ->
            synchronized(requests){ requests += url }
            val path=java.net.URI(url).path.removePrefix("/3")
            val detail=Regex("/(movie|tv)/([0-9]+)").matchEntire(path)
            if(detail!=null) {
                val id=detail.groupValues[2].toInt()
                if(detail.groupValues[1]=="tv") JSONObject().put("id",id).put("first_air_date","2026-01-01")
                    .put("status",if(id==5)"Planned" else "Ended").put("number_of_episodes",if(id==5)0 else 12)
                    .put("last_air_date",if(id==5)JSONObject.NULL else "2026-02-01").toString()
                else when(id){
                    1 -> movie(3 to "2026-01-01")
                    2 -> movie(4 to "2099-01-01")
                    3 -> JSONObject()
                    else -> movie(4 to "2026-01-01")
                }.put("id",id).toString()
            } else JSONObject().put("page",1).put("total_pages",1).put("results",JSONArray().apply {
                val ids=if(path=="/trending/all/week")listOf(1,2,3,4,5,6)
                    else if(url.contains("vote_count.gte"))listOf(7,8) else emptyList()
                ids.forEach { id -> put(JSONObject().put("id",id).put("title","Original $id").put("name","Original $id")
                    .put("media_type",if(id in 5..6)"tv" else "movie").put("genre_ids",JSONArray().put(18))
                    .put("vote_average",9.5).put("vote_count",if(id==7)299 else 300)) }
            }).toString()
        }
        val repo=TmdbBrowseRepository(fetcher)
        val hot=repo.load(TmdbRailSpec(TmdbBrowsePage.HOME,TmdbRailKind.HOT),1,"fixture")
        assertEquals(listOf("tmdb-movie-1","tmdb-movie-2","tmdb-movie-3","tmdb-movie-4","tmdb-tv-5","tmdb-tv-6"),hot.entries.map{it.film.id})
        assertEquals(6,hot.unknown) // Unknown movie and unconfirmed TV episode/status.
        val rated=repo.load(TmdbRailSpec(TmdbBrowsePage.MOVIE,TmdbRailKind.RATED),1,"fixture")
        assertEquals(listOf("tmdb-movie-8"),rated.entries.map{it.film.id})
        assertTrue(requests.any{it.contains("/trending/all/week")})
        assertTrue(requests.any{it.contains("vote_count.gte=300")})
        assertFalse("List metadata must not trigger detail expansion",requests.any{Regex("/(movie|tv)/[0-9]+").containsMatchIn(it)})
    }

    @Test fun coldRestoreLoadsAllIndependentPagesOfflineWithoutLosingHundredsOfMetadataItems(): Unit = runBlocking {
        val directory=Files.createTempDirectory("browse-cold-restore").toFile()
        val fixture=TmdbBrowseFixture().apply { dense=true }
        try {
            val writer=TmdbBrowseRepository(fixture,directory)
            for(page in TmdbBrowsePage.entries) for(spec in TmdbRailSpec.forPage(page)) writer.load(spec,1,"fixture")
            val reads=fixture.requests.size
            fixture.offline=true
            val state=TmdbBrowseState(TmdbBrowseRepository(fixture,directory),"fixture")
            state.hydrate()
            assertEquals(reads,fixture.requests.size)
            assertEquals(23,state.rows.size)
            assertTrue(state.allFilms().size>=100)
            for(page in TmdbBrowsePage.entries) for(spec in TmdbRailSpec.forPage(page)) {
                assertEquals(1,state.row(spec).page)
                assertFalse(state.row(spec).loading)
                assertFalse(state.row(spec).error)
                assertTrue(state.row(spec).entries.isNotEmpty())
            }
        }finally{directory.deleteRecursively()}
    }

    @Test fun conflictingSeriesEvidenceStaysUnknownAfterRepeatedWarmupAndOfflineRestart(): Unit = runBlocking {
        val directory=Files.createTempDirectory("anime-conflict").toFile()
        val fixture=TmdbBrowseFixture()
        val fetcher=ArtworkJsonFetcher {url,key->
            val path=java.net.URI(url).path.removePrefix("/3")
            if(Regex("/movie/[0-9]+").matches(path)) {
                val id=path.substringAfterLast('/').toInt()
                JSONObject(fixture.load(url.replace("/movie/$id","/movie/635302"),key))
                    .put("id",id).put("belongs_to_collection",JSONObject().put("id",700001)).toString()
            } else JSONObject().put("page",1).put("total_pages",1).put("results",JSONArray().apply {
                if(!path.contains("/tv"))put(JSONObject().put("id",999).put("title","Original conflict")
                    .put("genre_ids",JSONArray().put(16)).put("vote_count",1000))
            }).toString()
        }
        try {
            val repo=TmdbBrowseRepository(fetcher,directory)
            val spec=TmdbRailSpec(TmdbBrowsePage.ANIME,TmdbRailKind.HOT)
            repo.load(spec,1,"fixture")
            repeat(3){repo.warmAnimeRelations("fixture")}
            assertEquals("电影",repo.cachedClassification("movie",999,setOf(16),"fixture"))
            assertTrue(repo.cached(spec,1,"fixture")!!.entries.isEmpty())
            val offline=TmdbBrowseRepository(ArtworkJsonFetcher{_,_->error("No network")},directory)
            assertEquals("电影",offline.cachedClassification("movie",999,setOf(16),"fixture"))
            assertEquals("动漫",offline.cachedClassification("movie",635302,setOf(16),"fixture"))
        }finally{directory.deleteRecursively()}
    }

}
