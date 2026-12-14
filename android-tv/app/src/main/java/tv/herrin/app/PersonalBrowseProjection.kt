package tv.herrin.app

import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

/** Keep the index projection alive across detail/player/Back; no database work per focus frame. */
internal data class PersonalBrowseSnapshot(val films: List<Film> = emptyList(), val preparing: Boolean = false,
                                          val scanNotice: String? = null)

@Composable
internal fun rememberPersonalBrowseFilms(enabled: Boolean, connectionEpoch: Int): PersonalBrowseSnapshot {
    val context = LocalContext.current.applicationContext
    var films by remember { mutableStateOf(PersonalBrowseSnapshot()) }
    LaunchedEffect(context, connectionEpoch, enabled) {
        if (!enabled) return@LaunchedEffect
        PersonalLibrary.revisions.collect {
        val fresh = withContext(Dispatchers.IO) {
            val library = PersonalLibrary(context)
            val enabled = library.connections.list().filter { it.enabled }.map { it.id }.toSet()
            val active = library.index.folders().filter { it.enabled && it.connection in enabled }
            val folders = active.map { it.id }.toSet()
            val projection = PersonalMediaProjection.Accumulator()
            val began = android.os.SystemClock.elapsedRealtime()
            var files = 0
            var after = ""
            while (true) {
                ensureActive()
                val page = library.index.publishedAfter(after)
                if (page.isEmpty()) break
                val allowed = page.filter { it.optString("folder") in folders }
                projection.add(allowed)
                files += allowed.size
                after = page.last().getString("id")
            }
            ensureActive()
            val output = projection.browseFilms()
            RuntimeDiagnostics.record("GROUPING", "LIBRARY_PROJECTION", "FILES" to files.toLong(),
                "WORKS" to output.size.toLong(), "MATCHED" to output.count { it.indexedTmdbKey != null }.toLong())
            HerrinPlaybackDiagnosticJournal.record("PERSONAL", "PROJECTION_ELAPSED", "MS=${android.os.SystemClock.elapsedRealtime() - began}")
            HerrinPlaybackDiagnosticJournal.record("PERSONAL", "PROJECTION_FILES", "COUNT=$files")
            PersonalBrowseSnapshot(output, folders.any(library.index::waitingForFirstSnapshot),
                scanFailureNotice(active.map { it.state }))
        }
        films = fresh
        }
    }
    return films
}
