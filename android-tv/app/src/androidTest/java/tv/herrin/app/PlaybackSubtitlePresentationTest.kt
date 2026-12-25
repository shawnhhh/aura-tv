package tv.herrin.app

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.view.View
import androidx.media3.common.Tracks
import androidx.media3.common.text.Cue
import androidx.media3.ui.PlayerView
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.*
import org.junit.Test

@androidx.annotation.OptIn(markerClass = [androidx.media3.common.util.UnstableApi::class])
class PlaybackSubtitlePresentationTest {
    @Test fun transparentPlayerCaptionsKeepAuthoredTopAndBottomCuesInTheSameFrame() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val pixels = Bitmap.createBitmap(640, 360, Bitmap.Config.ARGB_8888)
        try {
            instrumentation.runOnMainSync {
                val playerView = PlayerView(instrumentation.targetContext)
                PlaybackSubtitlePresentation.configure(playerView)
                PlaybackSubtitlePresentation.avoidControls(playerView, Tracks.EMPTY, controlsVisible = true)
                val subtitles = requireNotNull(playerView.subtitleView)
                val top = Cue.Builder().setText("Authored top").setLine(0.12f, Cue.LINE_TYPE_FRACTION).build()
                val bottom = Cue.Builder().setText("对白\nSecond language").build()
                subtitles.setCues(listOf(top, bottom))
                subtitles.measure(View.MeasureSpec.makeMeasureSpec(640, View.MeasureSpec.EXACTLY),
                    View.MeasureSpec.makeMeasureSpec(360, View.MeasureSpec.EXACTLY))
                subtitles.layout(0, 0, 640, 360)
                subtitles.draw(Canvas(pixels))
            }
            fun brightPixels(yStart: Int, yEnd: Int): Int =
                (yStart until yEnd).sumOf { y -> (0 until 640).count { x ->
                    val pixel = pixels.getPixel(x, y)
                    Color.alpha(pixel) > 160 && Color.red(pixel) > 180
                } }
            assertTrue(brightPixels(0, 130) > 20)
            assertTrue(brightPixels(180, 320) > 20)
            assertEquals(Color.TRANSPARENT, PlaybackSubtitlePresentation.style.backgroundColor)
            assertEquals(Color.TRANSPARENT, PlaybackSubtitlePresentation.style.windowColor)
            assertEquals(0f, PlaybackSubtitlePresentation.bottomFraction(true, true) -
                PlaybackSubtitlePresentation.bottomFraction(false, true), 0f)
        } finally { pixels.recycle() }
    }

    @Test fun deduplicateRemovesDuplicateTextLinesWhileKeepingBilingualAndBitmapCues() {
        val en = androidx.media3.common.text.Cue.Builder().setText("Hello world").build()
        val enDup = androidx.media3.common.text.Cue.Builder().setText(" Hello world ").build()
        val zh = androidx.media3.common.text.Cue.Builder().setText("你好，世界").build()
        val bmp = android.graphics.Bitmap.createBitmap(8, 8, android.graphics.Bitmap.Config.ARGB_8888)
        val bitmapCue = androidx.media3.common.text.Cue.Builder().setBitmap(bmp).setPosition(0.5f).setLine(0.8f, androidx.media3.common.text.Cue.LINE_TYPE_FRACTION).setSize(0.1f).build()
        val deduplicated = PlaybackSubtitlePresentation.deduplicate(listOf(en, enDup, zh, bitmapCue))
        assertEquals(3, deduplicated.size)
        assertEquals("Hello world", deduplicated[0].text?.toString())
        assertEquals("你好，世界", deduplicated[1].text?.toString())
        assertNotNull(deduplicated[2].bitmap)
    }
}
