package tv.herrin.app

import androidx.compose.runtime.*
import kotlinx.coroutines.*

/** Playback stage only. Discovery/episode listing never probes a whole library. */
internal suspend fun verifySelectedPersonalMedia(media: PlaybackMedia): PlaybackResult = withContext(Dispatchers.IO) {
    val begin = System.nanoTime()
    try {
        // Selected playback is not background discovery. Allow a cold NAS
        // connection to establish and share the HTTP connection pool across
        // the two existing validation stages. No second app-level attempt.
        val client = okhttp3.OkHttpClient.Builder()
            .followRedirects(false).followSslRedirects(false)
            .retryOnConnectionFailure(false)
            .connectTimeout(4, java.util.concurrent.TimeUnit.SECONDS)
            .readTimeout(4, java.util.concurrent.TimeUnit.SECONDS)
            .callTimeout(5, java.util.concurrent.TimeUnit.SECONDS)
            .build()
        var phase = "REDIRECT_AND_HEADERS"
        val selected = withTimeoutOrNull(12_000) {
            val headerStart = System.nanoTime()
            val resolved = HerrinPersonalMediaProbe(client, strictHttpFailure = true).resolve(media)
            RuntimeDiagnostics.record("PERSONAL", "MEDIA_HEADERS_RESULT",
                "MS" to ((System.nanoTime() - headerStart) / 1_000_000L),
                "READY" to if (resolved != null) 1L else 0L)
            if (resolved == null) return@withTimeoutOrNull null
            phase = "MEDIA_BYTES"
            val bytesStart = System.nanoTime()
            val result = HerrinRemoteMediaProbe(client, authorizeLocal = { it == resolved.uri },
                strictHttpFailure = true,
                evidence = { code, detail -> HerrinPlaybackDiagnosticJournal.record("PERSONAL", code, detail) })
                .probe(resolved)
            RuntimeDiagnostics.record("PERSONAL", "MEDIA_BYTES_RESULT",
                "MS" to ((System.nanoTime() - bytesStart) / 1_000_000L),
                evidence = org.json.JSONObject().put("result", result.name))
            resolved.takeIf { result == HerrinRemoteMediaProbe.Result.MEDIA }
        }
        if (selected == null) RuntimeDiagnostics.record("PERSONAL", "MEDIA_PREPARE_STAGE_FAILED",
            evidence = org.json.JSONObject().put("phase", phase), level = "WARN")
        RuntimeDiagnostics.record("PERSONAL", if (selected != null) "MEDIA_PREPARED" else "MEDIA_PREPARE_REJECTED",
            "MS" to ((System.nanoTime() - begin) / 1_000_000L))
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
                if (source is PlaybackResult.Ready) verifySelectedPersonalMedia(source.media)
                else {
                    RuntimeDiagnostics.record("PERSONAL", "INDEXED_CONNECTION_NOT_READY", level = "WARN",
                        identity = id)
                    source
                }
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
