package tv.herrin.app

import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test
import java.util.UUID

class HerrinDiscoveryPersistenceTest {
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext
    private val identity = HerrinFilmIdentity(27, "tv", listOf("Test Series"), 2024)
    private val work = HerrinDiscoveryCache.work(identity, "https://config.example/a")
    private val calls = linkedMapOf<String, Int>()

    // SQLiteOpenHelper.close exists on API 28, but the superclass implements
    // AutoCloseable only on newer devices. Always close after the assertions.
    private inline fun <T> HerrinDiscoveryCache.useStore(block: (HerrinDiscoveryCache) -> T): T =
        try { block(this) } finally { close() }

    private fun node(id: String, fingerprint: String = id, query: suspend () -> Boolean) =
        HerrinSourceDiscovery.Node(id, id, HerrinSourceType.TVBOX_CMS, search = {
            calls[id] = calls.getOrDefault(id, 0) + 1
            if (query()) listOf(HerrinSourceMovie(id, HerrinSourceType.TVBOX_CMS,
                Film(id, "Test Series", "", "剧集", "2024", "", R.drawable.photofilm_orbit,
                    cmsVodId = "vod-opaque-token=should-not-be-written"), "tv")) else emptyList()
        }, details = { offer ->
            HerrinSourceDiscovery.Detail(offer.film.copy(playbackEpisodes = listOf(
                PlaybackEpisode(1, "第一集", listOf(
                    PlaybackLine("cms-0", "线路一", "https://video.example/one?token=private"),
                    PlaybackLine("cms-1", "线路二", "https://video.example/two?token=private"))),
                PlaybackEpisode(2, "第二集", listOf(
                    PlaybackLine("cms-1", "线路二", "https://video.example/three?token=private"))))))
        }, identity = identity, cacheFingerprint = SourceHealthIndex.digest(fingerprint))

    @Test fun workerDeathIsRetriedAcrossReopenWhileNormalEmptyStaysCached() = runBlocking {
        val name = "discovery-" + UUID.randomUUID() + ".db"
        try {
            repeat(2) { round ->
                HerrinDiscoveryCache(context, name).useStore { store ->
                    val layoutNode = node("layout") { true }
                    val resumed = HerrinSourceDiscovery.Node("layout","layout",layoutNode.type,layoutNode.search,
                        details = {
                            if (round == 0) throw SourceCandidateFailure(SourceSearchStage.DETAILS,
                                SourceSearchOutcome.ERROR,workerLost = true)
                            layoutNode.details(it)
                        },identity = identity)
                    val nodes = listOf(node("dead") {
                        if (round == 0) throw SourceCandidateFailure(
                            SourceSearchStage.ACTIVATE, SourceSearchOutcome.ACTIVATE_FAILED, workerLost = true)
                        true
                    }, node("healthy") { false }, resumed)
                    val snapshots = mutableListOf<HerrinSourceDiscovery.Snapshot>()
                    HerrinSourceDiscovery(store).search("config", nodes, null, Mutex(), work = work) { snapshots += it }
                    if (round == 0) {
                        assertEquals(HerrinSourceDiscovery.Outcome.FAILED, snapshots.last().outcomes["dead"])
                        assertEquals(HerrinSourceDiscovery.Outcome.SEARCHING,
                            store.nodes(work)[HerrinDiscoveryCache.stableNode(nodes.first())]?.second?.outcome)
                        val hit = store.nodes(work).getValue(HerrinDiscoveryCache.stableNode(resumed)).second.hits.single()
                        assertFalse(hit.done)
                        assertFalse(hit.failed)
                    } else assertEquals(setOf("dead","layout"), snapshots.last().selectableNodeIds)
                }
            }
            assertEquals(mapOf("dead" to 2, "healthy" to 1, "layout" to 2), calls)
        } finally { context.deleteDatabase(name) }
    }

    @Test fun restoresLayoutSelectionAndNegativeResultBeforeResumingOnlyCancelledNode() = runBlocking {
        val name = "discovery-${UUID.randomUUID()}.db"
        try {
            HerrinDiscoveryCache(context, name).useStore { store ->
                val service = HerrinSourceDiscovery(store)
                val partial = CompletableDeferred<HerrinSourceDiscovery.Snapshot>()
                val pending = CompletableDeferred<Unit>()
                val job = launch {
                    service.search("config", listOf(node("ready") { true }, node("empty") { false },
                        node("pending") { pending.await(); true }), null, Mutex(), work = work) {
                        if (it.selectableNodeIds == setOf("ready") &&
                            it.outcomes["empty"] == HerrinSourceDiscovery.Outcome.EMPTY) partial.complete(it)
                    }
                }
                val snapshot = withTimeout(5_000) { partial.await() }
                service.select("config", snapshot.hits.single().key, "cms-1", 2)
                job.cancelAndJoin()
                assertEquals(3, store.nodes(work).size)
                assertEquals(HerrinSourceDiscovery.Outcome.SEARCHING,
                    store.nodes(work)[HerrinDiscoveryCache.stableNode(node("pending") { true })]?.second?.outcome)
                store.readableDatabase.rawQuery("SELECT payload FROM discovery_node", null).use { rows ->
                    while (rows.moveToNext()) {
                        val payload = rows.getString(0)
                        assertFalse(payload.contains("video.example"))
                        assertFalse(payload.contains("token"))
                        assertFalse(payload.contains("should-not-be-written"))
                    }
                }
            }
            HerrinDiscoveryCache(context, name).useStore { store ->
                val service = HerrinSourceDiscovery(store)
                val snapshot = mutableListOf<HerrinSourceDiscovery.Snapshot>()
                service.search("config", listOf(node("ready") { true }, node("empty") { false },
                    node("pending") { true }), null, Mutex(), work = work) { snapshot += it }
                val restored = snapshot.first()
                assertEquals(setOf("ready"), restored.selectableNodeIds)
                assertEquals("cms-1", restored.selection?.line)
                assertEquals(2, restored.selection?.episode)
                assertEquals(HerrinSourceDiscovery.Outcome.SEARCHING, restored.outcomes["pending"])
                assertTrue(restored.hasRemaining)
                val cachedHit = restored.hits.single()
                assertEquals(listOf("cms-1"), cachedHit.previewEpisodes().last().lines.map { it.id })
                assertTrue(cachedHit.previewEpisodes().all { ep -> ep.lines.all { it.uri.isEmpty() } })
                assertEquals(mapOf("ready" to 1, "empty" to 1, "pending" to 2), calls)
                assertFalse(snapshot.last().hasRemaining)
                assertEquals(restored.selection, snapshot.last().selection)
                assertEquals(setOf("ready", "pending"), snapshot.last().selectableNodeIds)
                val rebound = cachedHit.loadDetails()!!.film
                assertTrue(rebound.playbackEpisodes.last().lines.single().uri.startsWith("https://"))
                assertTrue(cachedHit.stillOwns(2, "cms-1", rebound))
                assertFalse(cachedHit.stillOwns(2, "cms-0", rebound))
                assertFalse(cachedHit.stillOwns(2, "cms-1", rebound.copy(playbackEpisodes =
                    listOf(rebound.playbackEpisodes.last().copy(title = "另一集")))))
                assertEquals(2, calls["ready"])
            }
        } finally { context.deleteDatabase(name) }
        Unit
    }

    @Test fun retriesTransientFailureAfterBackoffAndOnlyChangedOrNewNodesAfterConfigEdit() = runBlocking {
        val name = "discovery-${UUID.randomUUID()}.db"
        var now = 1_000_000L
        try {
            HerrinDiscoveryCache(context, name) { now }.useStore { store ->
                val service = HerrinSourceDiscovery(store)
                val stable = node("stable") { true }
                val edited = node("edited") { true }
                val removed = node("removed") { false }
                val broken = node("network") { throw IllegalStateException("network") }
                service.search("old", listOf(stable, edited, removed, broken), null, Mutex(), work = work) {}
                service.search("old", listOf(stable, edited, removed, broken), null, Mutex(), work = work) {
                    assertFalse(it.hasRemaining)
                    assertEquals(HerrinSourceDiscovery.Outcome.FAILED, it.outcomes["network"])
                }
                assertEquals(1, calls["network"])
                now += HerrinDiscoveryCache.RETRY_MS
                val added = node("added") { false }
                var latest: HerrinSourceDiscovery.Snapshot? = null
                service.search("new", listOf(stable, node("edited", "new settings") { true }, added,
                    node("network") { false }), null, Mutex(), work = work) { latest = it }
                assertEquals(mapOf("stable" to 1, "edited" to 2, "removed" to 1, "network" to 2, "added" to 1), calls)
                assertEquals(setOf("stable", "edited"), latest?.selectableNodeIds)
                assertFalse(store.nodes(work).containsKey(HerrinDiscoveryCache.stableNode(removed)))
                assertTrue(store.nodes(HerrinDiscoveryCache.work(identity.copy(mediaType = "movie"), "https://config.example/a")).isEmpty())
                assertTrue(store.nodes(HerrinDiscoveryCache.work(identity.copy(season = 1, episode = 2), "https://config.example/a")).isEmpty())
                assertTrue(store.nodes(HerrinDiscoveryCache.work(identity, "https://config.example/b")).isEmpty())
            }
        } finally { context.deleteDatabase(name) }
        Unit
    }

    @Test fun limitsCapacityAndIgnoresCorruptedLegacyPayload() {
        val name = "discovery-${UUID.randomUUID()}.db"
        try {
            HerrinDiscoveryCache(context, name).useStore { store ->
                val empty = node("empty") { false }
                for (i in 0..HerrinDiscoveryCache.MAX_ENTRIES)
                    store.save("work-$i", empty, HerrinSourceDiscovery.Outcome.EMPTY, emptyList(), emptySet(), emptySet())
                assertTrue(store.nodes("work-0").isEmpty())
                assertEquals(1, store.nodes("work-1").size)
                store.writableDatabase.execSQL("UPDATE discovery_node SET payload='legacy' WHERE work='work-1'")
                assertTrue(store.nodes("work-1").isEmpty())
            }
        } finally { context.deleteDatabase(name) }
    }
}
