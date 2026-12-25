package tv.herrin.app

import android.content.Context
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import org.json.JSONObject

/** Persistent index first. Network enumeration runs only on an explicit import/refresh. */
internal class PersonalLibrary(context: Context) {
    private val app = context.applicationContext
    val connections = PersonalConnections(app)
    val index = PersonalMediaIndex.shared(app)
    init { connections.migrate(index) }
    fun sources(streams: HerrinSmbSessions): List<HerrinPersonalSource> = connections.list().filter { it.enabled }.map { c ->
        object : HerrinPersonalSource {
            override val id = "personal:${c.id}"
            override val type = HerrinSourceType.NAS
            override val displayName = c.name
            override val discoveryFingerprint = SourceHealthIndex.digest(listOf(c.id, c.endpoint, c.username,
                c.domain, c.encryption, c.rootPath, c.basePath,
                index.folders(c.id).filter { it.enabled }.map { it.id }.sorted()).joinToString("\u0000"))
            override suspend fun search(identity: HerrinFilmIdentity): List<HerrinSourceMovie> = withContext(Dispatchers.IO) {
                val enabled = index.folders(c.id).filter { it.enabled }.map { it.id }.toSet()
                index.candidates(c.id, identity).mapNotNull { row ->
                    if(row.getString("folder") !in enabled || (row.getString("type") == "video" && row.optInt("tmdb") <= 0)) return@mapNotNull null
                    val offer = offer(c, row, id)
                    val sameWork = identity.personalWorkKey != null && identity.personalWorkKey == row.optString("work_key")
                    val rowId = row.optInt("tmdb").takeIf { it > 0 }
                    if (offer.mediaType == identity.mediaType &&
                        (rowId != null && rowId == identity.tmdbId || sameWork && rowId == null)) offer.let {
                        it.copy(film = it.film.copy(title = identity.names.first(), year = identity.year?.toString().orEmpty()))
                    }
                    else offer.takeIf { rowId == null && HerrinFilmIdentityMatch.matches(identity, it) }
                }
            }
            override fun episodeMedia(offer: HerrinSourceMovie): PlaybackResult =
                if (offer.sourceId == id && offer.film.id.matches(Regex("[a-f0-9]{64}")))
                    PlaybackResult.Ready(PlaybackMedia("personal-index:${offer.film.id}"))
                else PlaybackResult.Unavailable("媒体索引已失效")

            override fun playback(offer: HerrinSourceMovie): PlaybackResult {
                if(offer.sourceId != id) return PlaybackResult.Unavailable("媒体连接不匹配")
                val row = index.find(offer.film.id) ?: return PlaybackResult.Unavailable("文件索引已失效")
                return media(c, row, streams)
            }
        }
    }
    private fun offer(c: PersonalConnections.Connection, row: JSONObject, sourceId: String): HerrinSourceMovie {
        val episode = row.optInt("episode").takeIf { it > 0 }
        val type = runCatching { JSONObject(row.optString("metadata")).optString("identityType") }.getOrNull()
            ?.takeIf { it in setOf("movie", "tv") } ?: if(row.getString("type") in setOf("tv", "anime")) "tv" else "movie"
        val film = Film(row.getString("id"), row.getString("title"), row.getString("name"),
            if(type == "tv") "剧集" else "电影", row.optString("year"), row.optString("synopsis"), R.drawable.photofilm_orbit, artworkUrl = row.optString("poster").takeIf { it.isNotBlank() },
            playbackEpisodes = listOf(PlaybackEpisode(episode ?: 1, row.getString("name"),
                listOf(PlaybackLine(sourceId, c.name, "personal:${row.getString("id")}")))))
        return HerrinSourceMovie(sourceId, HerrinSourceType.NAS, film, type,
            season = row.optInt("season", -1).takeIf { it >= 0 }, episode = episode,
            resolutionClaim = HerrinFilmIdentityMatch.resolutionClaim(row.getString("name")),
            hdrClaim = Regex("(?i)(?:^|[ ._-])(HDR|HDR10|DV)(?:$|[ ._-])").containsMatchIn(row.getString("name")))
    }
    fun play(id: String, streams: HerrinSmbSessions, expectedConnection: String? = null): PlaybackResult {
        val row = index.find(id) ?: return PlaybackResult.Unavailable("PERSONAL_FILE_MISSING")
        val connection = row.getString("connection")
        if (expectedConnection != null && connection != expectedConnection)
            return PlaybackResult.Unavailable("PERSONAL_CONNECTION_CHANGED")
        val c = connections.get(connection) ?: return PlaybackResult.Unavailable("PERSONAL_CONNECTION_MISSING")
        return media(c, row, streams)
    }
    private fun media(c: PersonalConnections.Connection, row: JSONObject, streams: HerrinSmbSessions): PlaybackResult {
        val path = row.getString("path")
        val folder = index.folders(c.id).firstOrNull { it.id == row.getString("folder") && it.enabled }
        if(!c.enabled || folder == null || !PersonalStoragePolicy.contains(folder.path, path)) return PlaybackResult.Unavailable("连接或媒体目录已停用")
        return if(c.protocol == "smb") runCatching {
            val account = HerrinSmbAccount(c.address(folder.path), c.username, c.password, c.domain, c.encryption)
            PlaybackResult.Ready(streams.media(account, path.substringAfter('/').replace('/', '\\')).copy(displayTitle = row.getString("name")))
        }.getOrElse { PlaybackResult.Unavailable("SMB 文件不可读") }
        else PlaybackResult.Ready(PlaybackMedia(c.address(path), headers = if(c.username.isEmpty() && c.password.isEmpty()) emptyMap() else
            mapOf("Authorization" to okhttp3.Credentials.basic(c.username, c.password)), allowHttpRedirects = false, displayTitle = row.getString("name")))
    }
    fun refresh(folderId: String, validated: ValidatedDirectory? = null) = synchronized(scanLock) {
        check(active == null || active?.isCompleted == true) { "SCAN_BUSY" }
        val f = index.folders().first { it.id == folderId && it.enabled }
        val c = requireNotNull(connections.get(f.connection)).also { require(it.enabled) }
        active = scope.launch {
            StartupBackgroundWork.awaitReady()
            val stamp = System.currentTimeMillis()
            val operation = PlaybackDiagnosticSession.newId()
            val began = android.os.SystemClock.elapsedRealtime()
            RuntimeDiagnostics.record("PERSONAL", "SCAN_STARTED", session = operation, identity = f.id)
            var count = 0
            var directories = 0L
            var currentDepth = 0L
            val initial = validated?.forScan(c, f.path)
            val budget = WebDavScanBudget {
                progress = "目录响应较慢，正在重试…"
                RuntimeDiagnostics.record("PERSONAL", "SCAN_DIRECTORY_RETRY", "DEPTH" to currentDepth,
                    "DIRECTORIES" to directories, "FILES" to count.toLong(), session = operation)
            }
            try {
                index.state(f.id, "scanning")
                publishIndexChange()
                val queue = ArrayDeque<Pair<String, Int>>()
                val visited = HashSet<String>()
                queue.add(f.path to 0)
                progress = "正在读取媒体目录…"
                PersonalRemoteFiles.Session(c, f.path, budget).use { remote ->
                if (f.path.substringAfterLast('/').substringAfterLast('.', "").lowercase() in PersonalStoragePolicy.extensions) {
                    remote.indexedFile(f.path)?.let { item ->
                        index.record(f, item, stamp)
                        queue.clear()
                        count++
                    }
                }
                val files = ArrayList<PersonalRemoteFile>(32)
                suspend fun flushFiles() {
                    if (files.isEmpty()) return
                    StartupBackgroundWork.backgroundBatch()
                    index.recordBatch(f, files, stamp)
                    files.clear()
                }
                val nfoAfter = index.nfoCursor(f.id)
                val sidecars = java.util.PriorityQueue<PersonalRemoteFile>(compareByDescending { it.path })
                var moreSidecars = false
                while(queue.isNotEmpty()) {
                    ensureActive()
                    StartupBackgroundWork.backgroundBatch()
                    val (path, depth) = queue.removeFirst()
                    if(!visited.add(path)) continue
                    check(visited.size <= 10000) { "DIRECTORY_LIMIT" }
                    currentDepth = depth.toLong()
                    val entries = if (depth == 0 && path == f.path && initial != null) {
                        RuntimeDiagnostics.record("PERSONAL", "SCAN_VALIDATED_ROOT",
                            "ENTRIES" to initial.size.toLong(), session = operation)
                        initial
                    } else remote.list(path)
                    directories++
                    for(file in entries) {
                        ensureActive()
                        StartupBackgroundWork.awaitReady()
                        require(PersonalStoragePolicy.contains(f.path, file.path))
                        if(file.directory) {
                            check(depth < 16 && queue.size < 10000) { "DEPTH_LIMIT" }
                            queue.add(file.path to depth + 1)
                        } else if(file.name.endsWith(".nfo", true) && file.size in 1..65536 && file.path > nfoAfter) {
                            sidecars += file
                            if (sidecars.size > 100) { sidecars.poll(); moreSidecars = true }
                        } else if(file.name.substringAfterLast('.').lowercase() in PersonalStoragePolicy.extensions) {
                            check(count < 100000) { "MEDIA_LIMIT" }
                            files += file
                            count++
                            if (files.size == 32) flushFiles()
                        }
                    }
                }
                flushFiles()
                val orderedSidecars = sidecars.sortedBy { it.path }
                for (sidecar in orderedSidecars) {
                    ensureActive()
                    StartupBackgroundWork.awaitReady()
                    try { PersonalNfoIdentity.parse(remote.text(sidecar.path))?.let { index.nfoHint(f.id, sidecar.path, it) } }
                    catch(cancel: CancellationException) { throw cancel }
                    catch(_: Exception) { HerrinPlaybackDiagnosticJournal.record("PERSONAL", "NFO_READ_FAILED") }
                }
                index.nfoCursor(f.id, if (moreSidecars) orderedSidecars.last().path else "")
                }
                index.finish(f.id, stamp)
                connections.status(c.id, "connected")
                progress = "扫描完成：$count 个视频"
                RuntimeDiagnostics.record("PERSONAL", "SCAN_COMPLETE", "COUNT" to count.toLong(),
                    "MS" to (android.os.SystemClock.elapsedRealtime() - began), session = operation, identity = f.id)
                HerrinPlaybackDiagnosticJournal.record("PERSONAL", "SCAN_COMPLETE", "COUNT=$count")
                refreshMetadata()
            } catch(cancel: CancellationException) {
                RuntimeDiagnostics.record("PERSONAL", "SCAN_CANCELLED", session = operation, identity = f.id)
                index.state(f.id, "cancelled"); progress = "扫描已取消；再次刷新可恢复，已保存索引保留"
                throw cancel
            } catch(error: Exception) {
                connections.status(c.id, "failed")
                val timedOut = WebDavScanBudget.timedOut(error)
                index.state(f.id, if (timedOut) "timeout" else "offline")
                progress = if (timedOut) "目录读取超时，请重新扫描" else PersonalRemoteFiles.message(error)
                val diagnostic = when (error) {
                    is SourceHttpFailure -> "HTTP=${error.code}"
                    is java.net.SocketTimeoutException -> "TIMEOUT"
                    is java.net.UnknownHostException -> "DNS"
                    is java.io.IOException -> "IO"
                    else -> "DIRECTORY"
                }
                RuntimeDiagnostics.record("PERSONAL", "SCAN_FAILED",
                    "DEPTH" to currentDepth, "DIRECTORIES" to directories, "FILES" to count.toLong(),
                    "TIMEOUT" to if (timedOut) 1L else 0L, "WEBDAV" to if (c.protocol == "smb") 0L else 1L,
                    "HTTP_STATUS" to ((error as? SourceHttpFailure)?.code?.toLong() ?: -1L),
                    "MS" to (android.os.SystemClock.elapsedRealtime() - began),
                    session = operation, identity = f.id, level = "ERROR", error = error)
                HerrinPlaybackDiagnosticJournal.record("PERSONAL", "SCAN_FAILED", diagnostic)
                // No deletion on failure, cancellation, limits or an offline server.
            } finally { publishIndexChange() }
        }
    }
    fun refreshMetadata(): Boolean = synchronized(scanLock) {
        if (activeMetadata?.isCompleted == false) {
            metadataRequested = true
            return@synchronized true
        }
        activeMetadata = scope.launch {
            do {
                synchronized(scanLock) { metadataRequested = false }
                val token = Preferences(app).tmdbReadToken
                val enabled = connections.list().filter { it.enabled }.map { it.id }.toSet()
                val folders = index.folders().filter { it.enabled && it.connection in enabled }
                try {
                    StartupBackgroundWork.awaitReady()
                    for (folder in folders) {
                        do {
                            ensureActive()
                            StartupBackgroundWork.backgroundBatch()
                            val refreshed = index.refreshWorkLayout(folder)
                        } while (refreshed == 200)
                    }
                    if (token.isBlank()) {
                        folders.forEach { index.missingToken(it.id) }
                        HerrinPlaybackDiagnosticJournal.record("PERSONAL", "SCRAPE_TOKEN_MISSING")
                    } else {
                        val scraper = PersonalMetadataScraper(index, HerrinTmdbDiscovery(cacheDir = app.cacheDir),
                            token, { Preferences(app).tmdbReadToken }, {})
                        var remaining = folders
                        while (remaining.isNotEmpty()) {
                            ensureActive()
                            remaining = remaining.filter { scraper.page(it) }
                        }
                    }
                    for (folder in folders) {
                        StartupBackgroundWork.backgroundBatch()
                        val mapped = index.inferVersionCoordinates(folder)
                        val published = index.publishFolder(folder)
                        RuntimeDiagnostics.record("PERSONAL", "LIBRARY_SNAPSHOT_PUBLISHED",
                            "MAPPED_VERSIONS" to mapped.toLong(), "COMMITTED" to if (published) 1L else 0L,
                            identity = folder.id)
                    }
                    publishIndexChange()
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Exception) {
                    RuntimeDiagnostics.record("PERSONAL", "METADATA_REFRESH_FAILED", error = failure)
                    // A first complete enumeration still provides real file routes while metadata is offline.
                    // Leave already published collections untouched until their next successful pass.
                    for (folder in folders) {
                        if (index.waitingForFirstSnapshot(folder.id)) index.publishFolder(folder)
                    }
                    publishIndexChange()
                }
            } while (synchronized(scanLock) {
                if (metadataRequested) true else {
                    activeMetadata = null
                    false
                }
            })
        }
        true
    }
    fun cancelAndWait() = runBlocking {
        val jobs = synchronized(scanLock) {
            metadataRequested = false
            listOfNotNull(active, activeMetadata).also { it.forEach { job -> job.cancel() } }
        }
        jobs.joinAll()
    }
    fun cancel() {
        synchronized(scanLock) {
            metadataRequested = false
            active?.cancel()
            activeMetadata?.cancel()
        }
    }
    companion object {
        private val revision = MutableStateFlow(0L)
        val revisions = revision.asStateFlow()
        private fun publishIndexChange() { revision.update { it + 1 } }
        fun metadataChanged() = publishIndexChange()
        private val scanLock = Any()
        private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO.limitedParallelism(1))
        @Volatile private var active: Job? = null
        private var activeMetadata: Job? = null
        private var metadataRequested = false
        suspend fun awaitCurrentScan(): Boolean {
            val job = active ?: return true
            job.join()
            return !job.isCancelled
        }
        @Volatile var progress: String = "尚未扫描"
            private set
    }
}
