package tv.herrin.app

import androidx.compose.runtime.*
import kotlinx.coroutines.*

private val personalMediaClient by lazy {
    okhttp3.OkHttpClient.Builder()
        .followRedirects(false).followSslRedirects(false)
        .retryOnConnectionFailure(false)
        .connectTimeout(6, java.util.concurrent.TimeUnit.SECONDS)
        .readTimeout(6, java.util.concurrent.TimeUnit.SECONDS)
        .callTimeout(8, java.util.concurrent.TimeUnit.SECONDS)
        .build()
}

/** Playback stage only. The selected file receives one byte-range validation
 * and Media3 then opens the original stream with its Range support intact. */
internal suspend fun verifySelectedPersonalMedia(media: PlaybackMedia): PlaybackResult = withContext(Dispatchers.IO) {
    val began = System.nanoTime()
    try {
        val probe = HerrinRemoteMediaProbe(personalMediaClient, authorizeLocal = { it == media.uri },
            strictHttpFailure = true,
            evidence = { code, detail -> HerrinPlaybackDiagnosticJournal.record("PERSONAL", code, detail) })
        var attempt = withTimeoutOrNull(10_000) { probe.preparePersonal(media) }
        // A sleeping NAS or cold TLS/SMB handshake can fail once on first connect.
        // Retry strictly once on transient network timeout/IO, never on 401/403/404/login.
        if (attempt == null || attempt.first == HerrinRemoteMediaProbe.Result.NETWORK_ERROR) {
            RuntimeDiagnostics.record("PERSONAL", "MEDIA_PREPARE_COLD_RETRY", level = "INFO",
                evidence = org.json.JSONObject().put("firstResult", attempt?.first?.name ?: "TIMEOUT"))
            delay(300)
            attempt = withTimeoutOrNull(10_000) { probe.preparePersonal(media) }
        }
        val (result, selected) = attempt ?: (null to null)
        RuntimeDiagnostics.record("PERSONAL", if (selected != null) "MEDIA_PREPARED" else "MEDIA_PREPARE_REJECTED",
            "MS" to ((System.nanoTime() - began) / 1_000_000L),
            evidence = org.json.JSONObject().put("result", result?.name ?: "TIMEOUT"))
        if (selected != null) PlaybackResult.Ready(selected)
        else PlaybackResult.Unavailable("PERSONAL_READ_FAILED")
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (failure: SourceHttpFailure) {
        HerrinPlaybackDiagnosticJournal.record("PERSONAL", "HTTP_${failure.code}")
        PlaybackResult.Unavailable(if (failure.code in setOf(401, 403)) "PERSONAL_AUTH_FAILED" else "PERSONAL_HTTP_FAILED")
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
internal fun SelectedIndexedPersonalPlayback(id: String, retry: Int, streams: HerrinSmbSessions, operation: String,
    expectedConnection: String? = null): PlaybackResult? {
    val context = androidx.compose.ui.platform.LocalContext.current.applicationContext
    var result by remember(id, retry, operation, expectedConnection) { mutableStateOf<PlaybackResult?>(null) }
    LaunchedEffect(id, retry, operation, expectedConnection) {
        val prepared = withContext(Dispatchers.IO + PlaybackDiagnosticSession.context(operation)) {
            try {
                val source = PlaybackDiagnosticSession.stage("PERSONAL", "OPEN_INDEXED_CONNECTION") {
                    PersonalLibrary(context).play(id, streams, expectedConnection)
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
