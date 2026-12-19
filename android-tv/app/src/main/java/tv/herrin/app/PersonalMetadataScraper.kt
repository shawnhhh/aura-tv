package tv.herrin.app

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import kotlin.coroutines.coroutineContext

/** Serialized work matching with a persistent retry queue for indexed media. */
internal class PersonalMetadataScraper(
    private val index: PersonalMediaIndex,
    private val discovery: HerrinTmdbDiscovery,
    private val token: String,
    private val currentToken: () -> String,
    private val publish: () -> Unit
) {
    private val knowledge = TmdbWorkKnowledge(index)
    private val searches = LinkedHashMap<Pair<String, String>, List<Film>>()
    private val identityNames = linkedMapOf<Pair<String, Int>, List<String>>()
    private val details = LinkedHashMap<Pair<String, Int>, Film>()
    private val externalIds = LinkedHashMap<Pair<String, String?>, Pair<String, Int>?>()
    private data class WorkQuery(val folder: String, val key: String, val names: List<String>,
                                 val year: Int?, val type: String?)
    private val workResults = LinkedHashMap<WorkQuery, PersonalMediaMatching.Decision>()
    private var pageChanged = false
    private var workLookups = 0L
    private var workReuses = 0L
    private var requests = 0L
    private fun changed() { pageChanged = true }
    private val ticker = System::currentTimeMillis
    private var stopped = false

    suspend fun page(folder: PersonalMediaIndex.Folder): Boolean {
        if (stopped) return false
        StartupBackgroundWork.backgroundBatch()
        val rows = index.dueMetadata(folder.id, index.scrapeCursor(folder.id), ticker(), manualOnly = folder.type == "video")
        if (rows.isEmpty()) {
            index.scrapeCursor(folder.id, "")
            return false
        }
        pageChanged = false
        workLookups = 0L
        workReuses = 0L
        requests = 0L
        try {
            for (row in rows) {
                coroutineContext.ensureActive()
                StartupBackgroundWork.awaitReady()
                if (currentToken() != token) return false
                val code = try {
                    withContext(PlaybackDiagnosticSession.context(PlaybackDiagnosticSession.newId())) {
                        scrape(row, folder)
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (auth: ArtworkAuthenticationFailure) {
                    RuntimeDiagnostics.record("SCRAPING", "SCRAPE_AUTH_FAILED", identity = row.getString("id"), error = auth, level = "ERROR")
                    log("SCRAPE_AUTH_FAILED")
                    stopped = true
                    return false
                } catch (limited: ArtworkRateLimitFailure) {
                    RuntimeDiagnostics.record("SCRAPING", "SCRAPE_RATE_LIMITED", identity = row.getString("id"), error = limited, level = "WARN")
                    log("SCRAPE_RATE_LIMITED")
                    stopped = true
                    return false
                } catch (http: ArtworkHttpStatusFailure) {
                    RuntimeDiagnostics.record("SCRAPING", "SCRAPE_HTTP_FAILURE", "STATUS" to http.status.toLong(),
                        identity = row.getString("id"), error = http, level = "WARN")
                    log("SCRAPE_HTTP_${http.status}")
                    "SCRAPE_HTTP_FAILURE"
                } catch (failure: java.io.IOException) {
                    RuntimeDiagnostics.record("SCRAPING", "SCRAPE_NETWORK_FAILURE", identity = row.getString("id"), error = failure, level = "WARN")
                    "SCRAPE_NETWORK_FAILURE"
                } catch (failure: Exception) {
                    RuntimeDiagnostics.record("SCRAPING", "SCRAPE_RESPONSE_INVALID", identity = row.getString("id"), error = failure, level = "ERROR")
                    "SCRAPE_RESPONSE_INVALID"
                }
                coroutineContext.ensureActive()
                if (currentToken() != token) return false
                if (code != null) {
                    val retryAt = ticker() + if (code in setOf("SCRAPE_AMBIGUOUS", "SCRAPE_NO_MATCH")) DAY_MS else RETRY_MS
                    val pendingCode = row.optString("scrape_code")
                        .takeIf { it in setOf("MANUAL_MATCH", "DETAILS_PENDING", "IDENTITY_RECHECK") } ?: code
                    index.delayMetadata(row, pendingCode, retryAt)
                    log(code)
                }
                index.scrapeCursor(folder.id, row.getString("id"))
            }
            if (rows.size < 32) index.scrapeCursor(folder.id, "")
            return rows.size == 32
        } finally {
            if (pageChanged) publish()
            RuntimeDiagnostics.record("SCRAPING", "WORK_QUEUE_PAGE",
                "FILES" to rows.size.toLong(), "LOOKUPS" to workLookups,
                "REUSES" to workReuses, "SEARCH_REQUESTS" to requests, identity = folder.id)
        }
    }

    private suspend fun scrape(row: JSONObject, folder: PersonalMediaIndex.Folder): String? {
        val existingId = row.optInt("tmdb")
        val manual = row.optInt("manual") == 1
        val hint = runCatching { JSONObject(row.optString("metadata")) }.getOrDefault(JSONObject())
        val existingType = hint.optString("identityType").ifBlank { row.optString("type") }
        val parsed = PersonalStoragePolicy.parse(row.getString("name"), row.getString("path").substringBeforeLast('/', ""))
        val type = when (row.optString("type")) {
            "anime", "tv" -> "tv"
            "movie" -> "movie".takeIf { folder.type != "auto" }
            else -> null
        }
        RuntimeDiagnostics.record("SCRAPING", "NAME_PARSED", "YEAR" to (parsed.year ?: 0).toLong(),
            "SEASON" to (parsed.season ?: -1).toLong(), "EPISODE" to (parsed.episode ?: -1).toLong(),
            identity = row.getString("id"), evidence = JSONObject()
                .put("directoryKey", DiagnosticPrivacy.identity(row.getString("path").substringBeforeLast('/', "")))
                .put("title", DiagnosticPrivacy.sample(parsed.title))
                .put("aliases", JSONArray(parsed.aliases.map(DiagnosticPrivacy::sample))))
        if (!manual && row.optString("scrape_code") == "IDENTITY_RECHECK") {
            val explicitType = when {
                folder.type in setOf("tv", "anime") -> "tv"
                folder.type == "movie" -> "movie"
                parsed.episode != null || parsed.season != null -> "tv"
                else -> null
            }
            val pathTarget = parsed.tmdb?.let { id -> explicitType?.let { it to id } }
            val nfoTarget = hint.optInt("nfoTmdb").takeIf { it > 0 }?.let { id ->
                hint.optString("nfoType").takeIf { it in setOf("movie", "tv") }?.let { it to id }
            }
            if (pathTarget != null && nfoTarget != null && pathTarget != nfoTarget) {
                RuntimeDiagnostics.record("SCRAPING", "IDENTITY_RECHECK_CONFLICT",
                    identity = row.getString("id"), level = "WARN")
                return "SCRAPE_AMBIGUOUS"
            }
            val target = pathTarget ?: nfoTarget ?: return "SCRAPE_NO_MATCH"
            val (targetType, targetId) = target
            val verified = official(target) ?: return "SCRAPE_DETAILS_PENDING"
            if (discovery.identity(verified) != target) return "SCRAPE_INVALID_ID"
            coroutineContext.ensureActive()
            if (currentToken() != token) return null
            val needsArtwork = verified.artworkUrl == null || verified.synopsis.isBlank()
            if (index.acceptMatch(row, verified, targetId, targetType, needsArtwork, ticker() + DAY_MS)) {
                index.rememberOfficialNames(verified, targetType, targetId)
                RuntimeDiagnostics.record("SCRAPING", "IDENTITY_RECHECK_APPLIED",
                    "OLD_TMDB" to existingId.toLong(), "NEW_TMDB" to targetId.toLong(),
                    identity = row.getString("id"),
                    evidence = JSONObject().put("type", targetType)
                        .put("reason", if (pathTarget != null) "EXPLICIT_PATH_ID" else "NFO_ID"))
                changed()
            }
            return null
        }
        val candidate: Film?
        val identity = when {
            existingId > 0 && existingType in setOf("movie", "tv") -> {
                candidate = null
                existingType to existingId
            }
            hint.optInt("nfoTmdb") > 0 && hint.optString("nfoType") in setOf("movie", "tv") -> {
                candidate = null
                hint.getString("nfoType") to hint.getInt("nfoTmdb")
            }
            parsed.tmdb != null && type != null -> {
                candidate = null
                type to parsed.tmdb
            }
            else -> {
                val external = parsed.imdb?.let { id ->
                    val key = id to type
                    if (externalIds.containsKey(key)) externalIds[key]
                    else paced { discovery.findImdb(id, type, token) }.also {
                        if (externalIds.size >= 128) externalIds.remove(externalIds.keys.first())
                        externalIds[key] = it
                    }
                }
                if (external != null) {
                    candidate = null
                    external
                } else {
                    if (parsed.imdb == null && index.reuseWorkMetadata(row)) {
                        workReuses++
                        changed()
                        return null
                    }
                    val names = (listOf(parsed.title) + parsed.aliases).filter(PersonalFilename::validLookupName)
                        .map(PersonalMediaMatching::canonical)
                        .filter { it.isNotBlank() && !it.matches(Regex("[0-9]{1,3}")) }.distinct().take(3)
                    // A current-year label on a later-season folder cannot
                    // safely constrain the work premiere. Keep exact names and
                    // the existing ambiguity checks when no premiere is known.
                    val year = if (type == "tv") parsed.seriesYear?.takeUnless {
                        (parsed.season ?: 0) > 1 && it >= java.time.Year.now().value
                    } else row.optInt("year").takeIf { it > 0 }
                    val known = if (year == null) emptyList() else names.mapNotNull { index.verifiedIdentity(it, year, type) }
                    val cached = known.distinct().singleOrNull()
                    if (cached != null) {
                        RuntimeDiagnostics.record("SCRAPING", "MATCH_REUSED_OFFICIAL_NAME", "TMDB" to cached.second.toLong(),
                            identity = row.getString("id"), evidence = JSONObject().put("type", cached.first))
                        candidate = null
                        cached
                    } else {
                        val work = WorkQuery(folder.id, row.optString("work_key"), names, year, type)
                        val remembered = work.takeIf { it.key.isNotBlank() }?.let(workResults::get)
                        val result = remembered ?: match(names, year, type)
                        if (remembered != null) workReuses++ else {
                            workLookups++
                            if (work.key.isNotBlank()) {
                                if (workResults.size >= 128) workResults.remove(workResults.keys.first())
                                workResults[work] = result
                            }
                            val candidates = result.evidence
                            RuntimeDiagnostics.record("SCRAPING", "MATCH_DECISION",
                                "CANDIDATES" to candidates.size.toLong(), identity = row.getString("id"),
                                evidence = JSONObject().put("reason", result.reason)
                                    .put("algorithm", "multi-evidence-v1")
                                    .put("expectedNames", JSONArray(names.map(DiagnosticPrivacy::sample)))
                                    .put("expectedYear", year ?: JSONObject.NULL)
                                    .put("expectedType", type ?: JSONObject.NULL))
                            // Emit separate bounded records so a large candidate set
                            // cannot make the complete evidence exceed the event limit.
                            for (item in candidates) {
                                RuntimeDiagnostics.record("SCRAPING", "MATCH_CANDIDATE",
                                    "TMDB" to item.id.toLong(), "SCORE" to item.score.toLong(),
                                    "SIMILARITY" to item.titleSimilarity.toLong(),
                                    "SUPPORTING_NAMES" to item.supportingNames.toLong(),
                                    identity = row.getString("id"),
                                    evidence = JSONObject().put("type", item.type).put("reason", item.reason)
                                        .put("yearMatch", item.yearMatch).put("typeMatch", item.typeMatch)
                                        .put("selected", result.film?.let(discovery::identity) == (item.type to item.id)))
                            }
                        }
                        if (result.ambiguous) return "SCRAPE_AMBIGUOUS"
                        candidate = result.film ?: return "SCRAPE_NO_MATCH"
                        discovery.identity(candidate) ?: return "SCRAPE_INVALID_ID"
                    }
                }
            }
        }
        coroutineContext.ensureActive()
        if (currentToken() != token) return null
        // Publish verified search identity and available artwork immediately.
        // A separate queue entry retries failed detail retrieval without another search.
        RuntimeDiagnostics.record("SCRAPING", "IDENTITY_SELECTED", "TMDB" to identity.second.toLong(),
            "MANUAL" to if (manual) 1L else 0L, identity = row.getString("id"),
            evidence = JSONObject().put("type", identity.first))
        val pending = candidate != null && index.acceptMatch(row, candidate, identity.second, identity.first,
            detailsPending = true, retryAt = ticker() + RETRY_MS)
        if (pending) changed()
        if (candidate != null && !pending) return null
        val detail = official(identity) ?: return "SCRAPE_DETAILS_PENDING"
        coroutineContext.ensureActive()
        if (currentToken() != token) return null
        if (manual) {
            if (index.enrichCorrection(row.getString("id"), identity.second, identity.first, detail)) changed()
        } else {
            val claim = if (pending) JSONObject(row.toString()).put("tmdb", identity.second) else row
            val needsArtwork = detail.artworkUrl == null || detail.synopsis.isBlank()
            if (index.acceptMatch(claim, detail, identity.second, identity.first,
                    detailsPending = needsArtwork, retryAt = ticker() + DAY_MS)) {
                knowledge.remember(listOf(detail), mapOf(detail.id to identityNames[identity].orEmpty()))
                RuntimeDiagnostics.record("CLASSIFICATION", "METADATA_SAVED",
                    "TMDB" to identity.second.toLong(), identity = row.getString("id"),
                    evidence = JSONObject().put("category", DiagnosticPrivacy.sample(detail.category))
                        .put("title", DiagnosticPrivacy.sample(detail.title)).put("poster", detail.artworkUrl != null)
                        .put("synopsis", detail.synopsis.isNotBlank()))
                changed()
            }
        }
        return null
    }

    private suspend fun match(names: List<String>, year: Int?, type: String?): PersonalMediaMatching.Decision {
        val primary = names.firstOrNull() ?: return PersonalMediaMatching.Decision(null)
        val collected = knowledge.candidates(names).toMutableList()
        RuntimeDiagnostics.record("SCRAPING", "KNOWLEDGE_CANDIDATES", "COUNT" to collected.size.toLong())
        collected += search(primary, "zh-CN")
        val initial = PersonalMediaMatching.decide(names, year, type, collected, discovery, allowApproximate = false)
        if (!initial.ambiguous && initial.film != null && year != null && type != null) return initial
        // Original and alternative localized titles, with a strict per-work request cap.
        val secondary = names.drop(1).firstOrNull() ?: primary
        collected += search(secondary, "en-US")
        collected += search(primary, "zh-TW")
        // A third independently parsed name may be the only localized title.
        names.getOrNull(2)?.takeIf { it != primary && it != secondary }?.let { collected += search(it, "zh-CN") }
        val words = primary.trim().split(Regex("""\s+"""))
        if (words.size >= 3 && words.all { it.matches(Regex("[A-Za-z]+")) })
            collected += search(words.dropLast(1).joinToString(" "), "en-US")
        if (primary.length in 5..24 && collected.isEmpty()) {
            // Broaden the query only. Matching still requires the same release
            // year, media type and full title evidence.
            val prefix = primary.dropLast(1).trim()
            if (prefix.length >= 3) collected += search(prefix, "zh-CN")
        }
        val exact = PersonalMediaMatching.decide(names, year, type, collected, discovery, allowApproximate = false)
        if (exact.film != null || exact.ambiguous) return exact
        val plausible = collected.distinctBy(discovery::identity).filter { film ->
            (type == null || discovery.identity(film)?.first == type) &&
                (year == null || film.year.toIntOrNull() == year)
        }.take(4)
        val aliases = plausible.mapNotNull { film ->
            val key = discovery.identity(film) ?: return@mapNotNull null
            key to (identityNames[key] ?: paced { discovery.identityNames(key.first, key.second, token) }.also {
                if (identityNames.size >= 128) identityNames.remove(identityNames.keys.first())
                identityNames[key] = it
            })
        }.toMap()
        val resolved = PersonalMediaMatching.decide(names, year, type, collected, discovery, aliases = aliases)
        if (resolved.film != null || resolved.ambiguous || type != "tv" || year == null) return resolved
        // A folder year can date a season or release. Require independent exact
        // primary AND original names from different scripts to override it.
        return PersonalMediaMatching.bilingualRelease(names, collected, discovery) ?: resolved
    }

    private suspend fun search(query: String, language: String): List<Film> {
        val key = query to language
        val cached = searches[key]
        if (cached != null) return cached
        val started = android.os.SystemClock.elapsedRealtime()
        requests++
        val result = paced { discovery.search(query, token, searchLanguage = language).films }
        RuntimeDiagnostics.record("SCRAPING", "SEARCH_CANDIDATES", "COUNT" to result.size.toLong(),
            "MS" to (android.os.SystemClock.elapsedRealtime() - started),
            evidence = JSONObject()
                .put("query", DiagnosticPrivacy.sample(query)).put("language", language)
                .put("candidates", JSONArray(result.take(24).map { film ->
                    JSONObject().put("type", discovery.identity(film)?.first)
                        .put("id", discovery.identity(film)?.second).put("year", film.year.toIntOrNull())
                        .put("title", DiagnosticPrivacy.sample(film.title))
                })))
        knowledge.remember(result)
        if (searches.size >= 128) searches.remove(searches.keys.first())
        searches[key] = result
        return result
    }

    private suspend fun official(identity: Pair<String, Int>): Film? {
        details[identity]?.let { return it }
        val result = paced { discovery.identified(identity.first, identity.second, token) } ?: return null
        if (discovery.identity(result) != identity) {
            RuntimeDiagnostics.record("SCRAPING", "OFFICIAL_IDENTITY_MISMATCH", "EXPECTED_ID" to identity.second.toLong(),
                "RETURNED_ID" to (discovery.identity(result)?.second ?: 0).toLong(), level = "WARN")
            return null
        }
        if (details.size >= 128) details.remove(details.keys.first())
        details[identity] = result
        return result
    }

    private suspend fun <T> paced(operation: suspend () -> T): T {
        delay(320)
        coroutineContext.ensureActive()
        if (currentToken() != token) throw CancellationException("Metadata credential changed")
        return operation()
    }

    private fun log(code: String) = HerrinPlaybackDiagnosticJournal.record("PERSONAL", code)

    companion object {
        private const val RETRY_MS = 30 * 60_000L
        private const val DAY_MS = 24 * 60 * 60_000L
    }
}
