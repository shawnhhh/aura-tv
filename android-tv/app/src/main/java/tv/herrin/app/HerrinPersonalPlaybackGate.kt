package tv.herrin.app

import androidx.compose.runtime.*
import kotlinx.coroutines.*

/** Playback stage only. Discovery/episode listing never probes a whole library. */
internal suspend fun verifySelectedPersonalMedia(media: PlaybackMedia): PlaybackResult = withContext(Dispatchers.IO) {
    val begin = android.os.SystemClock.elapsedRealtime()
    try {
        val selected = withTimeoutOrNull(8_000) {
            val resolved = HerrinPersonalMediaProbe(strictHttpFailure=true).resolve(media)
                ?: return@withTimeoutOrNull null
            resolved.takeIf { HerrinRemoteMediaProbe(authorizeLocal={it==resolved.uri},strictHttpFailure=true).canRead(resolved) }
        }
        RuntimeDiagnostics.record("PERSONAL", if (selected != null) "MEDIA_PREPARED" else "MEDIA_PREPARE_REJECTED",
            "MS" to (android.os.SystemClock.elapsedRealtime() - begin))
        if (selected != null) PlaybackResult.Ready(selected)
        else PlaybackResult.Unavailable("PERSONAL_READ_FAILED")
    } catch(cancelled: CancellationException) { throw cancelled
    } catch(failure: SourceHttpFailure) {
        HerrinPlaybackDiagnosticJournal.record("PERSONAL", "HTTP_${failure.code}")
        PlaybackResult.Unavailable(if(failure.code in setOf(401,403)) "PERSONAL_AUTH_FAILED" else "PERSONAL_HTTP_FAILED")
    } catch (failure: Exception) {
        RuntimeDiagnostics.record("PERSONAL", "MEDIA_PREPARE_ERROR", level = "ERROR", error = failure)
        PlaybackResult.Unavailable("PERSONAL_READ_FAILED")
    }
}

@Composable
internal fun SelectedPersonalPlayback(media: PlaybackMedia, retry: Int): PlaybackResult? {
    var result by remember(media,retry) { mutableStateOf<PlaybackResult?>(null) }
    LaunchedEffect(media,retry) {
        result=verifySelectedPersonalMedia(media)
        HerrinPlaybackDiagnosticJournal.record("SOURCE",
            if(result is PlaybackResult.Ready) "PERSONAL_MEDIA_VERIFIED" else "PERSONAL_MEDIA_REJECTED")
    }
    return result
}

/** Reopen the saved connection per playback attempt, including process restart and line changes. */
@Composable
internal fun SelectedIndexedPersonalPlayback(id: String, retry: Int, streams: HerrinSmbSessions, operation: String): PlaybackResult? {
    val context = androidx.compose.ui.platform.LocalContext.current.applicationContext
    var result by remember(id, retry, operation) { mutableStateOf<PlaybackResult?>(null) }
    LaunchedEffect(id, retry, operation) {
        val prepared = withContext(Dispatchers.IO + PlaybackDiagnosticSession.context(operation)) {
            try {
                val source = PlaybackDiagnosticSession.stage("PERSONAL", "OPEN_INDEXED_CONNECTION") {
                    PersonalLibrary(context).play(id, streams)
                }
                if (source is PlaybackResult.Ready) verifySelectedPersonalMedia(source.media) else source
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (failure: Exception) {
                RuntimeDiagnostics.record("PERSONAL", "OPEN_CONNECTION_ERROR", level = "ERROR", error = failure)
                PlaybackResult.Unavailable("PERSONAL_CONNECTION_FAILED")
            }
        }
        withContext(Dispatchers.Main.immediate) {
            currentCoroutineContext().ensureActive()
            result = prepared
        }
    }
    return result
}
