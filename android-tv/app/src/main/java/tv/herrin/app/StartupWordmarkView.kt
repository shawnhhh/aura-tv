package tv.herrin.app

import android.content.Context
import android.graphics.Canvas
import android.view.View

/** Starts the same V13 reveal before inflating the Compose hierarchy. */
internal class StartupWordmarkView(context: Context, private val afterVisibleFrame: () -> Unit) : View(context) {
    private val renderer = WordmarkRenderer()
    private val clock = WordmarkFrameClock(16f)
    private var drewGlyphs = false
    private var handedOff = false
    val elapsedMs get() = clock.elapsedMs
    private var uncovered = android.os.Build.VERSION.SDK_INT < 31

    init { importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO }

    override fun onDraw(canvas: Canvas) {
        StartupTiming.firstDraw()
        if (!handedOff) clock.frame(System.nanoTime(), uncovered)
        val widthPx = minOf(width.toFloat(), 420f * resources.displayMetrics.density)
        val heightPx = minOf(height.toFloat(), widthPx * 0.25f)
        val saved = canvas.save()
        canvas.drawColor(android.graphics.Color.BLACK)
        canvas.translate((width - widthPx) / 2f, (height - heightPx) / 2f)
        renderer.draw(canvas, widthPx, heightPx, elapsedMs)
        canvas.restoreToCount(saved)
        if (!drewGlyphs && uncovered && elapsedMs >= WordmarkMotion.FIRST_GLYPHS_MS) {
            drewGlyphs = true
            StartupTiming.wordmarkVisible()
            postOnAnimation { afterVisibleFrame() }
        }
        if (!handedOff) postInvalidateOnAnimation()
    }

    fun handOff() { handedOff = true }

    fun uncover() {
        if (uncovered) return
        uncovered = true
        invalidate()
    }

    override fun onDetachedFromWindow() {
        renderer.close()
        super.onDetachedFromWindow()
    }
}
