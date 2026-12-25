package tv.herrin.app

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.platform.LocalContext
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

internal class StartupPresentation {
    var diagnostics = false
    var nativeElapsedMs = 0f
    var nativeAnimationTime: (() -> Float)? = null
    var releaseLowPriorityWork: (() -> Unit)? = null
    var onComposeWordmarkDrawn: (() -> Unit)? = null
    var onNativeBeforeFade: (() -> Unit)? = null
    // Activity owns this transient callback; no cache/network work on window focus.
    var restoreBrowseFocus:(()->Boolean)?=null
    var showing by mutableStateOf(true)
    var exiting by mutableStateOf(false)
    var homeReady by mutableStateOf(false)
    var prepareHome by mutableStateOf(false)
    var deferHomeUntilReveal: Boolean = false
    var revealComplete by mutableStateOf(false)
    var reduced by mutableStateOf(false)
    var systemReduced by mutableStateOf(false)
    var surfaceReady by mutableStateOf(true)
    var allowSkip by mutableStateOf(false)
    var preferences by mutableStateOf<Preferences?>(null)
    var profiles:CatalogProfiles?=null
    var initialProfiles:List<CatalogProfile> = emptyList()
    var initialProfileId:String?=null
    var artworkReady by mutableStateOf(false)
    var networkReady by mutableStateOf(false)
    var wordmarkWidthDp by mutableFloatStateOf(420f)
}

/** Paint branding before constructing the large home composition and its repositories. */
@Composable
internal fun StartupHost(initial: StartupPresentation? = null, home: @Composable (StartupPresentation) -> Unit) {
    val state = remember { initial ?: StartupPresentation() }
    val context = LocalContext.current
    val motionResolver = context.contentResolver
    val animationScale = android.provider.Settings.Global.ANIMATOR_DURATION_SCALE
    DisposableEffect(motionResolver) {
        val observer = object : android.database.ContentObserver(android.os.Handler(android.os.Looper.getMainLooper())) {
            override fun onChange(selfChange: Boolean) {
                state.systemReduced = android.provider.Settings.Global.getFloat(motionResolver, animationScale, 1f) == 0f
            }
        }
        motionResolver.registerContentObserver(android.provider.Settings.Global.getUriFor(animationScale), false, observer)
        onDispose { motionResolver.unregisterContentObserver(observer) }
    }
    DisposableEffect(state, state.showing) {
        val lease = if (state.showing && initial == null) StartupBackgroundWork.hold() else null
        onDispose { lease?.close() }
    }
    LaunchedEffect(Unit) {
        val startupSession = StartupTiming.session
        val prepared = withContext(Dispatchers.IO) {
            coroutineScope {
                fun <T> stage(name: String, work: () -> T): T {
                    val started = System.nanoTime()
                    return try { work() } finally {
                        RuntimeDiagnostics.record("STARTUP", name, "MS" to (System.nanoTime() - started) / 1_000_000,
                            session = startupSession)
                    }
                }
                val profiles = async { stage("CATALOG_PROFILES_PREPARED") {
                    CatalogProfiles(context).let { Triple(it, it.list(), it.activeId()) }
                } }
                val preferences = async { stage("PREFERENCES_PREPARED") {
                    Preferences(context).apply { tmdbReadToken }
                } }
                val prefs = preferences.await()
                val reduced = prefs.reducedMotion
                val allowSkip = context.getSharedPreferences("herrin", 0).getBoolean("startup_v13_completed", false)
                val systemReduced = android.provider.Settings.Global.getFloat(motionResolver, animationScale, 1f) == 0f
                Triple(profiles.await(), prefs, Triple(reduced, allowSkip, systemReduced))
            }
        }
        val (profiles, prefs, motion) = prepared
        // Publish once on the UI thread. Intermediate background writes used to
        // invalidate the splash composition while its native layer was revealing.
        androidx.compose.runtime.snapshots.Snapshot.withMutableSnapshot {
            state.profiles = profiles.first
            state.initialProfiles = profiles.second
            state.initialProfileId = profiles.third
            state.reduced = motion.first
            state.allowSkip = motion.second
            state.systemReduced = motion.third
            state.preferences = prefs
        }
    }
    // Native first glyphs are already on screen when this host mounts.
    // Warm Compose text independently before the large home composition starts.
    LaunchedEffect(state) {
        val startupSession = StartupTiming.session
        withContext(Dispatchers.IO) {
            val started = System.nanoTime()
            val prepared = runCatching { prepareStartupText() }.isSuccess
            RuntimeDiagnostics.record("STARTUP", "TEXT_PREPARED", "MS" to (System.nanoTime() - started) / 1_000_000,
                "READY" to if (prepared) 1L else 0L, session = startupSession)
        }
    }
    LaunchedEffect(state.showing) {
        if (state.showing) return@LaunchedEffect
        withContext(Dispatchers.IO) { CrashJournal.loadPrevious(context) }
        while (true) { withContext(Dispatchers.IO) { CrashJournal.sampleMemory(); CrashJournal.checkpoint(context) }; delay(5000) }
    }
    val effectiveReduced = state.reduced || state.systemReduced
    LaunchedEffect(effectiveReduced) {
        if (effectiveReduced) {
            state.onNativeBeforeFade?.invoke()
        }
    }
    val shouldMountHome = state.preferences != null &&
        if (state.deferHomeUntilReveal && !effectiveReduced && !state.exiting) state.revealComplete
        else state.prepareHome
    LaunchedEffect(shouldMountHome) {
        if (shouldMountHome) {
            // Yield a frame after admitting home construction before releasing its
            // network effects; waiting for showing=false would serialize all I/O after splash.
            withFrameNanos { }
            state.networkReady = true
            StartupTiming.networkStart()
        }
    }
    LaunchedEffect(state.prepareHome,state.preferences) {
        if (state.prepareHome && state.preferences!=null) {
            // Warm discovery cache and bundled artwork on Dispatchers.IO while
            // the opening reveal is running so Home mounts cleanly behind the curtain.
            withContext(Dispatchers.IO) {
                runCatching { HerrinDiscoveryCache.shared(context) }
                runCatching {
                    DemoCatalog().titles().take(1).forEach {
                        BundledArtworkCache.load(context, it.artwork)
                    }
                }
            }
            state.artworkReady=true;StartupTiming.artworkStart()
        }
    }
    Box(Modifier.fillMaxSize().drawWithContent { StartupTiming.firstDraw(); drawContent() }) {
        if (shouldMountHome) {
            StartupTiming.homeStart()
            CompositionLocalProvider(LocalArtworkReady provides state.artworkReady) { home(state) }
        }
        if (state.showing) SplashExitCurtain(effectiveReduced, state.exiting,
            onReady = { state.exiting = true },
            onBeforeFade = state.onNativeBeforeFade,
            onFinished = {
                state.onNativeBeforeFade?.invoke()
                state.showing = false
                state.releaseLowPriorityWork?.invoke()
                context.getSharedPreferences("herrin", 0).edit().putBoolean("startup_v13_completed", true).apply()
            }, homeReady = state.homeReady,
            onVisible = { state.prepareHome = true },wordmarkWidthDp=state.wordmarkWidthDp,
            surfaceReady = state.surfaceReady, allowSkip = state.allowSkip,
            initialElapsedMs = state.nativeElapsedMs, nativeTime = { state.nativeAnimationTime?.invoke() },
            firstDrawn = { state.onComposeWordmarkDrawn?.invoke() },
            onRevealComplete = { if (state.deferHomeUntilReveal) state.revealComplete = true })
    }
}
