package tv.herrin.app

import android.content.Context
import android.graphics.Color
import android.graphics.PixelFormat
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.Process
import android.view.Choreographer
import android.view.SurfaceHolder
import android.view.SurfaceView

/**
 * Off-main-thread 60fps SurfaceView renderer for the V13 HERRIN cold-start wordmark.
 * Runs its own Choreographer loop on a dedicated display-priority HandlerThread so
 * main-thread Compose classloading and Home composition stalls cannot freeze the animation.
 */
internal class StartupWordmarkView(
    context: Context,
    private val afterVisibleFrame: () -> Unit,
    private val onRevealComplete: () -> Unit = {}
) : SurfaceView(context), SurfaceHolder.Callback {
    private val surfaceLock = Any()
    private val clock = WordmarkFrameClock(16f)
    private var renderer: WordmarkRenderer? = null
    private var renderThread: HandlerThread? = null
    private var renderHandler: Handler? = null
    private var choreographer: Choreographer? = null

    @Volatile private var surfaceReady = false
    @Volatile private var surfaceWidth = 0
    @Volatile private var surfaceHeight = 0
    @Volatile private var uncovered = Build.VERSION.SDK_INT < 31
    @Volatile private var handedOff = false
    @Volatile private var currentElapsedMs = 16f
    private var drewGlyphs = false
    private var reportedRevealComplete = false

    val elapsedMs: Float get() = currentElapsedMs

    private val frameCallback = object : Choreographer.FrameCallback {
        override fun doFrame(frameTimeNanos: Long) {
            if (handedOff || !surfaceReady) return
            drawFrame(frameTimeNanos)
            if (!handedOff && surfaceReady) {
                choreographer?.postFrameCallback(this)
            }
        }
    }

    init {
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        isFocusable = false
        isFocusableInTouchMode = false
        setZOrderOnTop(true)
        holder.setFormat(PixelFormat.OPAQUE)
        holder.addCallback(this)
    }

    private fun ensureRenderThread(): Handler? {
        if (handedOff) return null
        renderHandler?.let { return it }
        val thread = HandlerThread("herrin-wordmark-render", Process.THREAD_PRIORITY_DISPLAY).apply { start() }
        val handler = Handler(thread.looper)
        renderThread = thread
        renderHandler = handler
        return handler
    }

    private fun drawFrame(frameTimeNanos: Long) {
        val elapsed = clock.frame(frameTimeNanos, uncovered)
        currentElapsedMs = elapsed
        var drew = false
        synchronized(surfaceLock) {
            if (!surfaceReady || handedOff) return
            val w = surfaceWidth.takeIf { it > 0 } ?: width
            val h = surfaceHeight.takeIf { it > 0 } ?: height
            if (w <= 0 || h <= 0) return
            val canvas = (if (Build.VERSION.SDK_INT >= 26) runCatching { holder.lockHardwareCanvas() }.getOrNull() else null)
                ?: runCatching { holder.lockCanvas() }.getOrNull()
                ?: return
            try {
                val activeRenderer = renderer ?: WordmarkRenderer().also { renderer = it }
                val widthPx = minOf(w.toFloat(), 420f * resources.displayMetrics.density)
                val heightPx = minOf(h.toFloat(), widthPx * 0.25f)
                val saved = canvas.save()
                canvas.drawColor(Color.BLACK)
                canvas.translate((w - widthPx) / 2f, (h - heightPx) / 2f)
                activeRenderer.draw(canvas, widthPx, heightPx, elapsed)
                canvas.restoreToCount(saved)
                drew = true
            } finally {
                runCatching { holder.unlockCanvasAndPost(canvas) }
            }
        }
        if (drew) {
            StartupTiming.firstDraw()
            if (!drewGlyphs && uncovered && elapsed >= WordmarkMotion.FIRST_GLYPHS_MS) {
                drewGlyphs = true
                StartupTiming.wordmarkVisible()
                post { if (!handedOff) afterVisibleFrame() }
            }
            if (!reportedRevealComplete && uncovered && elapsed >= WordmarkMotion.REVEAL_MS) {
                reportedRevealComplete = true
                StartupTiming.wordmarkComplete()
                post { if (!handedOff) onRevealComplete() }
            }
        }
    }

    override fun surfaceCreated(holder: SurfaceHolder) {
        synchronized(surfaceLock) {
            if (handedOff) return
            surfaceWidth = width
            surfaceHeight = height
            surfaceReady = true
        }
        val handler = ensureRenderThread() ?: return
        handler.post {
            if (handedOff || !surfaceReady) return@post
            choreographer = Choreographer.getInstance()
            drawFrame(System.nanoTime())
            if (!handedOff && surfaceReady) {
                choreographer?.postFrameCallback(frameCallback)
            }
        }
    }

    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
        synchronized(surfaceLock) {
            surfaceWidth = width
            surfaceHeight = height
        }
    }

    override fun surfaceDestroyed(holder: SurfaceHolder) {
        synchronized(surfaceLock) {
            surfaceReady = false
        }
        renderHandler?.post {
            choreographer?.removeFrameCallback(frameCallback)
        }
    }

    fun handOff() {
        if (handedOff) return
        handedOff = true
        synchronized(surfaceLock) {
            surfaceReady = false
        }
        val handler = renderHandler
        val thread = renderThread
        renderHandler = null
        renderThread = null
        if (handler != null) {
            handler.post {
                choreographer?.removeFrameCallback(frameCallback)
                choreographer = null
                renderer?.close()
                renderer = null
                thread?.quitSafely()
            }
        } else {
            thread?.quitSafely()
        }
    }

    fun uncover() {
        if (uncovered) return
        uncovered = true
        renderHandler?.post {
            if (!handedOff && surfaceReady) {
                drawFrame(System.nanoTime())
            }
        }
    }

    override fun onDetachedFromWindow() {
        handOff()
        super.onDetachedFromWindow()
    }
}
