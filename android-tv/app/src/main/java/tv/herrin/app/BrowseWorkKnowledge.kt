package tv.herrin.app

import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.withContext

/** Work records share the media index. Browse and playback never wait for the catalog crawl. */
@Composable
internal fun BrowseWorkKnowledge(active: Boolean, token: String, state: TmdbBrowseState, repository: TmdbBrowseRepository) {
    val context = LocalContext.current.applicationContext
    LaunchedEffect(active, token, state) {
        if (!active || token.isBlank()) return@LaunchedEffect
        val observed = mutableSetOf<String>()
        snapshotFlow { state.allFilms() }.conflate().collect { films ->
            val fresh = films.filter { observed.add(it.id) }
            if (fresh.isNotEmpty()) withContext(Dispatchers.IO) {
                StartupBackgroundWork.backgroundBatch()
                TmdbWorkKnowledge(PersonalMediaIndex.shared(context)).remember(fresh)
            }
        }
    }
    LaunchedEffect(active, token, repository) {
        if (!active || token.isBlank()) return@LaunchedEffect
        withContext(Dispatchers.IO) {
            val knowledge = TmdbWorkKnowledge(PersonalMediaIndex.shared(context))
            while (true) {
                delay(30_000)
                StartupBackgroundWork.backgroundBatch()
                val (step, next) = knowledge.cursor()
                val now = System.currentTimeMillis()
                if (now < next) { delay((next - now).coerceAtMost(86_400_000)); continue }
                try {
                    val films = repository.knowledgePage(step, token)
                    knowledge.remember(films)
                    val following = (step + 1) % 1500
                    knowledge.checkpoint(following, now + if (following == 0) 7L * 86_400_000 else 30_000L)
                    RuntimeDiagnostics.record("SCRAPING", "KNOWLEDGE_PAGE", "STEP" to step.toLong(), "WORKS" to films.size.toLong())
                } catch (cancelled: CancellationException) { throw cancelled }
                catch (denied: ArtworkAuthenticationFailure) {
                    RuntimeDiagnostics.record("SCRAPING", "KNOWLEDGE_AUTH_REQUIRED", error = denied)
                    return@withContext
                } catch (failure: Exception) {
                    knowledge.checkpoint(step, now + if (failure is ArtworkRateLimitFailure) 3_600_000 else 900_000)
                    RuntimeDiagnostics.record("SCRAPING", "KNOWLEDGE_PAGE_DEFERRED", error = failure)
                }
            }
        }
    }
}
