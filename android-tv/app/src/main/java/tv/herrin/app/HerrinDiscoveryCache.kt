package tv.herrin.app

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import org.json.JSONArray
import org.json.JSONObject

/** Persist only catalog coordinates. Media URLs, raw Spider IDs, proofs and headers never enter this database. */
internal class HerrinDiscoveryCache(context: Context, name: String = "source-discovery.db",
    private val clock: () -> Long = System::currentTimeMillis) :
    SQLiteOpenHelper(context.applicationContext, name, null, 2) {
    data class Entry(val outcome: HerrinSourceDiscovery.Outcome, val hits: List<SavedHit>, val dueAt: Long) {
        fun current(now: Long) = dueAt > now
    }
    data class SavedHit(val ref: String, val layout: List<HerrinSourceDiscovery.EpisodeLayout>,
        val done: Boolean, val failed: Boolean, val seasonHint: Int? = null, val yearHint: Int? = null)
    data class Selection(val hit: String, val line: String, val episode: Int)

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL("""CREATE TABLE discovery_node(work TEXT NOT NULL, node TEXT NOT NULL, fingerprint TEXT NOT NULL,
            outcome TEXT NOT NULL, saved INTEGER NOT NULL, due INTEGER NOT NULL, payload TEXT NOT NULL,
            PRIMARY KEY(work,node))""")
        db.execSQL("CREATE INDEX discovery_recency ON discovery_node(saved)")
        db.execSQL("""CREATE TABLE discovery_selection(work TEXT PRIMARY KEY,
            hit TEXT NOT NULL, line TEXT NOT NULL, episode INTEGER NOT NULL, saved INTEGER NOT NULL)""")
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        // v1 -> v2 adds optional season/year hints to transient discovery_node cache rows
        // while keeping user-selected discovery_selection intact.
        if (oldVersion == 1 && newVersion == 2) {
            db.execSQL("DROP TABLE IF EXISTS discovery_node")
            db.execSQL("""CREATE TABLE discovery_node(work TEXT NOT NULL, node TEXT NOT NULL, fingerprint TEXT NOT NULL,
                outcome TEXT NOT NULL, saved INTEGER NOT NULL, due INTEGER NOT NULL, payload TEXT NOT NULL,
                PRIMARY KEY(work,node))""")
            db.execSQL("CREATE INDEX discovery_recency ON discovery_node(saved)")
            return
        }
        // No persisted layout can confer authorization. Discard unsupported cache formats.
        db.execSQL("DROP TABLE IF EXISTS discovery_node")
        db.execSQL("DROP TABLE IF EXISTS discovery_selection")
        onCreate(db)
    }

    fun nodes(work: String): Map<String, Pair<String, Entry>> = guarded(emptyMap()) {
        readableDatabase.query("discovery_node", arrayOf("node", "fingerprint", "outcome", "due", "payload"),
            "work=? AND saved>=?", arrayOf(work, (clock() - RETAIN_MS).toString()), null, null, "saved ASC, rowid ASC")
            .use { cursor ->
                buildMap {
                    while (cursor.moveToNext()) {
                        val decoded = runCatching {
                            Entry(HerrinSourceDiscovery.Outcome.valueOf(cursor.getString(2)),
                                decode(cursor.getString(4)), cursor.getLong(3))
                        }.getOrNull() ?: continue
                        put(cursor.getString(0), cursor.getString(1) to decoded)
                    }
                }
            }
    }

    fun selection(work: String): Selection? = guarded(null) {
        readableDatabase.query("discovery_selection", arrayOf("hit", "line", "episode"),
            "work=? AND saved>=?", arrayOf(work, (clock() - RETAIN_MS).toString()), null, null, null, "1")
            .use { if (it.moveToFirst()) Selection(it.getString(0), it.getString(1), it.getInt(2)) else null }
    }

    fun saveSelection(work: String, selected: Selection) = guarded(Unit) {
        if (!validLine(selected.line) || selected.episode !in 1..10_000_000) return@guarded
        writableDatabase.replaceOrThrow("discovery_selection", null, ContentValues().apply {
            put("work", work); put("hit", SourceHealthIndex.digest(selected.hit)); put("line", selected.line)
            put("episode", selected.episode); put("saved", clock())
        })
        writableDatabase.execSQL("""DELETE FROM discovery_selection WHERE work IN (
            SELECT work FROM discovery_selection ORDER BY saved DESC LIMIT -1 OFFSET 96)""")
    }

    fun save(work: String, node: HerrinSourceDiscovery.Node, outcome: HerrinSourceDiscovery.Outcome,
        hits: List<HerrinSourceDiscovery.Hit>, detailed: Set<String>, failed: Set<String>) = guarded(Unit) {
        val confirmed = hits.filter { it.relevance == SourceRelevance.CONFIRMED }
        val required = if (node.bundledPersonalLayout) confirmed.take(1) else confirmed
        val noLayout = required.all { it.key in detailed && it.key !in failed && it.episodes.isEmpty() }
        val status = if (outcome == HerrinSourceDiscovery.Outcome.FOUND && noLayout)
            HerrinSourceDiscovery.Outcome.EMPTY else outcome
        val payload = JSONArray()
        for (hit in required.takeUnless { status == HerrinSourceDiscovery.Outcome.EMPTY }.orEmpty()) {
            val layout = JSONArray()
            for (episode in hit.episodes) {
                val lines = JSONArray()
                for ((id, description) in episode.lines) {
                    if (!validLine(id)) return@guarded
                    lines.put(JSONArray().put(id).put(lineLabel(description))
                        .put(label(episode.lineEpisodeTitles[id].orEmpty(), episodeLabel(episode.title, episode.number))))
                }
                layout.put(JSONArray().put(episode.number).put(episodeLabel(episode.title, episode.number)).put(lines))
            }
            val record = JSONObject().put("ref", hit.reference)
                .put("layout", layout).put("done", hit.key in detailed).put("failed", hit.key in failed)
            hit.titleSeason?.takeIf { it in 1..99 }?.let { record.put("season", it) }
            hit.yearHint?.takeIf { it in 1900..2100 }?.let { record.put("year", it) }
            payload.put(record)
        }
        val json = payload.toString()
        if (json.toByteArray(Charsets.UTF_8).size > MAX_PAYLOAD_BYTES) return@guarded
        val failedDetails = confirmed.any { it.key in failed }
        val now = clock()
        val ttl = when {
            status == HerrinSourceDiscovery.Outcome.SEARCHING -> 0L
            failedDetails || status in setOf(HerrinSourceDiscovery.Outcome.TIMEOUT, HerrinSourceDiscovery.Outcome.FAILED) -> RETRY_MS
            node.type == HerrinSourceType.NAS -> NAS_TTL_MS
            status == HerrinSourceDiscovery.Outcome.EMPTY -> EMPTY_TTL_MS
            else -> READY_TTL_MS
        }
        writableDatabase.replaceOrThrow("discovery_node", null, ContentValues().apply {
            put("work", work); put("node", stableNode(node)); put("fingerprint", node.cacheFingerprint)
            put("saved", now); put("due", now + ttl); put("payload", json); put("outcome", status.name)
        })
        writableDatabase.execSQL("""DELETE FROM discovery_node WHERE rowid IN (
            SELECT rowid FROM discovery_node ORDER BY saved DESC, rowid DESC LIMIT -1 OFFSET $MAX_ENTRIES)""")
    }

    fun remove(work: String, nodeId: String) = guarded(Unit) {
        writableDatabase.delete("discovery_node", "work=? AND node=?", arrayOf(work, SourceHealthIndex.digest(nodeId)))
    }

    fun clear(work: String) = guarded(Unit) {
        writableDatabase.delete("discovery_node", "work=?", arrayOf(work))
        writableDatabase.delete("discovery_selection", "work=?", arrayOf(work))
    }

    fun retainNodes(work: String, allowedNodes: Collection<HerrinSourceDiscovery.Node>) = guarded(Unit) {
        val allowed = allowedNodes.mapTo(hashSetOf(), ::stableNode)
        val obsolete = nodes(work).keys - allowed
        for (node in obsolete)
            writableDatabase.delete("discovery_node", "work=? AND node=?", arrayOf(work, node))
    }

    fun fresh(entry: Entry): Boolean = entry.current(clock())

    private fun decode(text: String): List<SavedHit> {
        val records = JSONArray(text)
        return (0 until records.length()).map { i ->
            val record = records.getJSONObject(i)
            val ref = record.getString("ref")
            require(ref.matches(hash))
            val layout = record.getJSONArray("layout")
            SavedHit(ref,
                (0 until layout.length()).map { j ->
                    val ep = layout.getJSONArray(j)
                    val lines = ep.getJSONArray(2)
                    val tracks = (0 until lines.length()).map { lines.getJSONArray(it) }
                    require(tracks.all { validLine(it.getString(0)) })
                    HerrinSourceDiscovery.EpisodeLayout(ep.getInt(0), ep.getString(1),
                        tracks.map { it.getString(0) to it.getString(1) },
                        tracks.filter { it.optString(2).isNotBlank() }.associate { it.getString(0) to it.getString(2) })
                }, record.getBoolean("done"), record.getBoolean("failed"),
                seasonHint = record.optInt("season", -1).takeIf { it in 1..99 },
                yearHint = record.optInt("year", -1).takeIf { it in 1900..2100 })
        }
    }

    private inline fun <T> guarded(fallback: T, action: () -> T): T = try { action() }
        catch (error: Exception) {
            if (error is kotlinx.coroutines.CancellationException) throw error
            android.util.Log.w("HerrinDiscoveryCache", error.javaClass.simpleName)
            fallback
        }

    companion object {
        @Volatile private var instance: HerrinDiscoveryCache? = null
        fun shared(context: Context): HerrinDiscoveryCache = instance ?: synchronized(this) {
            instance ?: HerrinDiscoveryCache(context).also { instance = it }
        }
        internal const val MAX_ENTRIES = 1024
        private const val MAX_PAYLOAD_BYTES = 96 * 1024
        internal const val RETRY_MS = 90_000L
        internal const val EMPTY_TTL_MS = 20 * 60_000L
        private const val NAS_TTL_MS = 5 * 60_000L
        internal const val READY_TTL_MS = 6 * 60 * 60_000L
        private const val RETAIN_MS = 10 * 24 * 60 * 60_000L
        private val hash = Regex("[a-f0-9]{64}")
        private val stableLine = Regex("(?:spider|cms)-[0-9]{1,2}|personal-file-[a-f0-9]{32}")
        private val sensitive = Regex("(?i)://|[?&=@]|cookie|token|authorization|ticket|session|password|[A-Za-z0-9_-]{25,}")
        private val readable = Regex("[^\\p{L}\\p{N} .,·：:！!，。()（）\\[\\]【】|~$&'’“”/《》—_+-]")
        internal fun validLine(id: String) = stableLine.matches(id)
        fun lineLabel(raw: String) = label(raw, "线路")
        fun episodeLabel(raw: String, number: Int) = label(raw, "第 $number 集")
        private fun label(raw: String, fallback: String): String = raw.trim().takeIf {
            it.isNotEmpty() && it.length <= 80 && !sensitive.containsMatchIn(it) && !readable.containsMatchIn(it)
        } ?: fallback
        internal fun stableNode(node: HerrinSourceDiscovery.Node) = SourceHealthIndex.digest(node.id)
        internal fun work(identity: HerrinFilmIdentity, root: String) = SourceHealthIndex.digest(
            listOf(identity.mediaType, identity.personalWorkKey ?: identity.tmdbId ?: listOf(
                identity.names.firstOrNull()?.let(ArtworkTitle::normalize), identity.year
            ).joinToString(":"), identity.season, identity.episode, root).joinToString("\u0000"))
    }
}
