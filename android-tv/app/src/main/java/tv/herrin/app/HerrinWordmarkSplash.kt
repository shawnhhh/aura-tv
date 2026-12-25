package tv.herrin.app

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.*
import androidx.compose.ui.input.key.*
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.contentDescription
import kotlin.math.cos

internal object WordmarkMotion {
    const val REVEAL_MS = 2250f
    const val BRIGHTEN_MS = 850f
    const val BREATH_MS = 2400f
    const val BREATH_START_MS = REVEAL_MS + BRIGHTEN_MS
    const val REVEAL_BRIGHTNESS = 0.58f
    const val MIN_READY_MS = BREATH_START_MS + 300f
    // Before this point the feathered mask is still crossing the gap between
    // the central glyphs. Schedule the Compose handoff after that draw.
    const val FIRST_GLYPHS_MS = 320f
    // Keep onVisible at 600ms so background IO warmup and splash contracts start early;
    // StartupHost separately defers mounting the heavy Home composition until onRevealComplete (2250ms).
    const val HOME_PREPARE_MS = 600f
    // V13 revised: the *entire* wordmark first feathers in at a comfortable
    // brightness; only after 2250ms may any letter begin to grow brighter.
    // Smoothly brighten to white, then keep the 2400ms breathing wave alive.
    fun brightness(elapsedMs: Float): Float {
        if (elapsedMs <= REVEAL_MS) return REVEAL_BRIGHTNESS
        if (elapsedMs < BREATH_START_MS) {
            val x = ((elapsedMs - REVEAL_MS) / BRIGHTEN_MS).coerceIn(0f, 1f)
            val eased = x * x * (3f - 2f * x)
            return REVEAL_BRIGHTNESS + (1f - REVEAL_BRIGHTNESS) * eased
        }
        return (0.79 + 0.21 * cos((elapsedMs - BREATH_START_MS) / BREATH_MS * 2 * Math.PI)).toFloat()
    }
    // Confine the subtle, synchronized glow to the six glyph outlines.
    fun glow(elapsedMs: Float): Float =
        if (elapsedMs <= REVEAL_MS) 0f
        else ((brightness(elapsedMs) - REVEAL_BRIGHTNESS) / (1f - REVEAL_BRIGHTNESS)).coerceIn(0f, 1f)
    fun ready(elapsedMs: Float) = elapsedMs >= MIN_READY_MS
    fun reveal(elapsedMs: Float): Float = (elapsedMs / REVEAL_MS).coerceIn(0f, 1f)
}

/** VSync clock. Draw state stays in this small layer, never recomposes the home per frame. */
@Composable
internal fun HerrinWordmarkSplash(reduced: Boolean, done: () -> Unit, onVisible: () -> Unit = {}, widthDp: Float = 420f,
                                  surfaceReady: Boolean = true, allowSkip: Boolean = true,
                                  initialElapsedMs: Float = 0f, nativeTime: () -> Float? = { null }, firstDrawn: () -> Unit = {},
                                  onRevealComplete: () -> Unit = {}) {
    val focus = remember { FocusRequester() }
    val onDone by rememberUpdatedState(done)
    val visible by rememberUpdatedState(onVisible)
    val revealComplete by rememberUpdatedState(onRevealComplete)
    val elapsed = remember { mutableFloatStateOf(initialElapsedMs) }
    val exposed by rememberUpdatedState(surfaceReady)
    val drawn = remember { booleanArrayOf(false) }
    var skipped by remember { mutableStateOf(false) }
    val renderer=remember{WordmarkRenderer()}
    DisposableEffect(renderer) { onDispose { renderer.close() } }
    // Input callbacks must complete in the same dispatch, even when a test or
    // the system pauses the animation clock. Effects and held OK share one gate.
    val ready=remember { booleanArrayOf(false) }
    val prepared=remember { booleanArrayOf(false) }
    fun prepareOnce() { if (!prepared[0]) { prepared[0]=true; visible() } }
    val announced=remember { booleanArrayOf(false) }
    fun revealOnce() {
        if(announced[0])return
        announced[0]=true
        StartupTiming.wordmarkVisible()
        StartupTiming.wordmarkComplete()
        prepareOnce()
        revealComplete()
    }
    fun completeOnce() {
        if(ready[0])return
        ready[0]=true
        revealOnce()
        onDone()
    }
    LaunchedEffect(reduced,skipped) {
        runCatching { focus.requestFocus() }
        if (reduced ||skipped) {
            elapsed.floatValue=WordmarkMotion.REVEAL_MS
            completeOnce()
            return@LaunchedEffect
        }
        val clock = WordmarkFrameClock(initialElapsedMs)
        var reportedVisible = false
        var reportedReady = false
        while (true) {
            val now = withFrameNanos { it }
            // Let the opening reveal establish a stable visual cadence before
            // mounting the large home tree. This does not delay the independent
            // background preference and text preparation in StartupHost.
            if (reportedVisible && elapsed.floatValue >= WordmarkMotion.HOME_PREPARE_MS) prepareOnce()
            val nativeNow = nativeTime()
            elapsed.floatValue = nativeNow?.let(clock::synchronize) ?: clock.frame(now, exposed && drawn[0])
            if (!reportedVisible && elapsed.floatValue >= WordmarkMotion.FIRST_GLYPHS_MS) {
                reportedVisible = true
                StartupTiming.wordmarkVisible()
            }
            if(elapsed.floatValue>=WordmarkMotion.REVEAL_MS)revealOnce()
            val readyReached = if (nativeNow != null) {
                elapsed.floatValue >= WordmarkMotion.MIN_READY_MS + WordmarkMotion.FIRST_GLYPHS_MS
            } else {
                WordmarkMotion.ready(elapsed.floatValue)
            }
            if (!reportedReady && readyReached) {
                reportedReady = true
                completeOnce()
            }
        }
    }
    Box(Modifier.fillMaxSize().background(Color.Black).testTag("splash")
        .focusRequester(focus).onPreviewKeyEvent {
            if (it.type == KeyEventType.KeyDown && it.key in listOf(Key.Enter, Key.DirectionCenter, Key.Back)) {
                // The installer's held OK can repeat into the newly opened
                // Activity. First-run V13 must not be skipped by that key.
                if (!allowSkip || it.nativeKeyEvent.repeatCount > 0) return@onPreviewKeyEvent true
                skipped=true
                elapsed.floatValue=WordmarkMotion.REVEAL_MS
                completeOnce()
                true
            } else false
        }.focusable(), contentAlignment = Alignment.Center) {
        androidx.compose.foundation.Canvas(Modifier.width(widthDp.dp).height((widthDp*.25f).dp)
            .testTag("splash-wordmark").semantics { contentDescription="HERRIN" }) {
            // Always observe Compose's frame state, including the first draw
            // while the native overlay still owns the clock. Native time is a
            // plain callback; short-circuiting the state read here could leave
            // this Canvas without invalidations after the native handoff.
            val frameElapsed = elapsed.floatValue
            renderer.draw(drawContext.canvas.nativeCanvas,size.width,size.height,
                if(reduced ||skipped) WordmarkMotion.REVEAL_MS
                else maxOf(frameElapsed, nativeTime() ?: frameElapsed))
            if (!drawn[0]) {
                drawn[0] = true
                firstDrawn()
            }
        }
    }
}


/** Fixed-position wordmark; only opacity changes during exit. */
@Composable
internal fun SplashExitCurtain(reduced: Boolean, exiting: Boolean,
                               onReady: () -> Unit, onFinished: () -> Unit,
                               homeReady: Boolean = true, onVisible: () -> Unit = {}, wordmarkWidthDp: Float = 420f,
                               surfaceReady: Boolean = true, allowSkip: Boolean = true,
                               initialElapsedMs: Float = 0f, nativeTime: () -> Float? = { null }, firstDrawn: () -> Unit = {},
                               onRevealComplete: () -> Unit = {},
                               onBeforeFade: (() -> Unit)? = null) {
    val opacity = remember { Animatable(1f) }
    var revealed by remember { mutableStateOf(false) }
    LaunchedEffect(revealed, homeReady) {
        if (revealed && homeReady) onReady()
    }
    LaunchedEffect(exiting, reduced) {
        if (exiting) {
            if (onBeforeFade != null) {
                // Ensure the Compose Canvas underneath the dedicated SurfaceView has
                // drawn and committed a frame synced to the exact same V13 phase
                // before detaching the native overlay for the alpha crossfade.
                withFrameNanos { }
                withFrameNanos { }
                onBeforeFade()
            }
            if (reduced) opacity.snapTo(0f)
            else opacity.animateTo(0f, tween(LaunchMotion.FADE_MS))
            onFinished()
        }
    }
    Box(Modifier.fillMaxSize().graphicsLayer { alpha = opacity.value }
        .testTag("splash-curtain")) {
        HerrinWordmarkSplash(reduced, done = { revealed = true }, onVisible = onVisible,widthDp=wordmarkWidthDp,
            surfaceReady = surfaceReady, allowSkip = allowSkip, initialElapsedMs = initialElapsedMs, nativeTime = nativeTime,
            firstDrawn = firstDrawn, onRevealComplete = onRevealComplete)
    }
}


@Composable
internal fun Splash(reduced: Boolean, done: () -> Unit) {
    HerrinWordmarkSplash(reduced, done)
}
