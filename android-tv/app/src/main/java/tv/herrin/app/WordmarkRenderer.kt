package tv.herrin.app

/** Reusable feathered reveal shaders and fixed vector paths; no full-screen bitmap/layer per frame. */
internal class WordmarkRenderer : AutoCloseable {
    override fun close() { paint.shader = null; path.reset(); lm.reset(); rm.reset() }
    private val path = android.graphics.Path(originalGlyphs)
    private val paint=android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply{color=android.graphics.Color.WHITE}
    private val left=android.graphics.LinearGradient(0f,0f,80f,0f,android.graphics.Color.TRANSPARENT,android.graphics.Color.WHITE,android.graphics.Shader.TileMode.CLAMP)
    private val right=android.graphics.LinearGradient(0f,0f,80f,0f,android.graphics.Color.WHITE,android.graphics.Color.TRANSPARENT,android.graphics.Shader.TileMode.CLAMP)
    private val lm=android.graphics.Matrix();private val rm=android.graphics.Matrix()

    // Native Canvas draws the V13 vector directly each vsync. Three lightweight
    // translucent outlines produce letter-local bloom without bitmap allocation.
    private fun drawLitPath(
        canvas: android.graphics.Canvas,
        shader: android.graphics.Shader?,
        brightness: Float,
        glow: Float
    ) {
        paint.shader = shader
        if (glow > 0.01f) {
            paint.style = android.graphics.Paint.Style.STROKE
            paint.strokeJoin = android.graphics.Paint.Join.ROUND
            paint.strokeCap = android.graphics.Paint.Cap.ROUND
            paint.strokeWidth = 28f
            paint.alpha = (glow * 9f).toInt().coerceIn(0, 255)
            canvas.drawPath(path, paint)
            paint.strokeWidth = 16f
            paint.alpha = (glow * 22f).toInt().coerceIn(0, 255)
            canvas.drawPath(path, paint)
            paint.strokeWidth = 8f
            paint.alpha = (glow * 39f).toInt().coerceIn(0, 255)
            canvas.drawPath(path, paint)
        }
        paint.style = android.graphics.Paint.Style.FILL
        paint.alpha = (brightness * 255f).toInt().coerceIn(0, 255)
        canvas.drawPath(path, paint)
    }

    fun draw(canvas:android.graphics.Canvas,width:Float,height:Float,time:Float){
        if(time<=0f)return // No dim prepaint anywhere in the wordmark.
        val scale=minOf(width/960f,height/180f)
        val saved=canvas.save()
        canvas.translate((width-960*scale)/2,(height-180*scale)/2);canvas.scale(scale,scale)
        val progress = WordmarkMotion.reveal(time)
        val brightness = WordmarkMotion.brightness(time)
        val glow = WordmarkMotion.glow(time)
        if (progress >= 1f) {
            drawLitPath(canvas, null, brightness, glow)
        } else {
            // Fixed HERRIN glyphs feather from the center to both edges.
            // Both the glyph and its glow use the same reveal mask.
            val eased = progress * progress * (3f - 2f * progress)
            val radius = 560f * eased
            lm.setTranslate(480f - radius, 0f)
            left.setLocalMatrix(lm)
            var clip = canvas.save()
            canvas.clipRect(0f, 0f, 480f, 180f)
            drawLitPath(canvas, left, brightness, glow)
            canvas.restoreToCount(clip)
            rm.setTranslate(480f + radius - 80f, 0f)
            right.setLocalMatrix(rm)
            clip = canvas.save()
            canvas.clipRect(480f, 0f, 960f, 180f)
            drawLitPath(canvas, right, brightness, glow)
            canvas.restoreToCount(clip)
        }
        canvas.restoreToCount(saved)
    }
    private companion object {
        // Fixed V13 outlines in their original coordinate system. Construct once
        // without loading the SVG parser and tokenizing a path during Activity.onCreate.
        val originalGlyphs by lazy { android.graphics.Path().apply {
            moveTo(162.8f, 12.8f)
            lineTo(162.8f, 164f)
            lineTo(138.2f, 164f)
            lineTo(138.2f, 96.7f)
            lineTo(62.3f, 96.7f)
            lineTo(62.3f, 164f)
            lineTo(37.7f, 164f)
            lineTo(37.7f, 12.8f)
            lineTo(62.3f, 12.8f)
            lineTo(62.3f, 79f)
            lineTo(138.2f, 79f)
            lineTo(138.2f, 12.8f)
            close()
            moveTo(323.2f, 144.2f)
            lineTo(323.1f, 164f)
            lineTo(228.8f, 164f)
            lineTo(228.8f, 12.8f)
            lineTo(323.1f, 12.8f)
            lineTo(323.1f, 32.6f)
            lineTo(253.5f, 32.6f)
            lineTo(253.5f, 78.2f)
            lineTo(309.2f, 78.2f)
            lineTo(309.2f, 97.4f)
            lineTo(253.5f, 97.4f)
            lineTo(253.5f, 144.2f)
            close()
            moveTo(423.7f, 85.2f)
            quadTo(432.1f, 85.2f, 438.4f, 83.2f)
            quadTo(444.7f, 81.2f, 448.9f, 77.5f)
            quadTo(453.1f, 73.8f, 455.2f, 68.7f)
            quadTo(457.3f, 63.6f, 457.3f, 57.4f)
            quadTo(457.3f, 45f, 449.1f, 38.5f)
            quadTo(440.9f, 32f, 424.3f, 32f)
            lineTo(404.4f, 32f)
            lineTo(404.4f, 85.2f)
            close()
            moveTo(494.9f, 164f)
            lineTo(472.9f, 164f)
            quadTo(466.4f, 164f, 463.5f, 159f)
            lineTo(428.2f, 108f)
            quadTo(426.4f, 105.4f, 424.3f, 104.3f)
            quadTo(422.2f, 103.1f, 418f, 103.1f)
            lineTo(404.4f, 103.1f)
            lineTo(404.4f, 164f)
            lineTo(379.8f, 164f)
            lineTo(379.8f, 12.8f)
            lineTo(424.3f, 12.8f)
            quadTo(439.2f, 12.8f, 450f, 15.8f)
            quadTo(460.7f, 18.9f, 467.7f, 24.5f)
            quadTo(474.6f, 30.1f, 477.9f, 38f)
            quadTo(481.2f, 45.9f, 481.2f, 55.5f)
            quadTo(481.2f, 63.4f, 478.9f, 70.2f)
            quadTo(476.5f, 77.1f, 472f, 82.6f)
            quadTo(467.6f, 88.2f, 461.1f, 92.3f)
            quadTo(454.6f, 96.4f, 446.3f, 98.7f)
            quadTo(450.8f, 101.4f, 454f, 106.4f)
            close()
            moveTo(587f, 85.2f)
            quadTo(595.4f, 85.2f, 601.7f, 83.2f)
            quadTo(608f, 81.2f, 612.2f, 77.5f)
            quadTo(616.4f, 73.8f, 618.5f, 68.7f)
            quadTo(620.6f, 63.6f, 620.6f, 57.4f)
            quadTo(620.6f, 45f, 612.4f, 38.5f)
            quadTo(604.3f, 32f, 587.7f, 32f)
            lineTo(567.7f, 32f)
            lineTo(567.7f, 85.2f)
            close()
            moveTo(658.2f, 164f)
            lineTo(636.3f, 164f)
            quadTo(629.8f, 164f, 626.8f, 159f)
            lineTo(591.5f, 108f)
            quadTo(589.8f, 105.4f, 587.7f, 104.3f)
            quadTo(585.6f, 103.1f, 581.4f, 103.1f)
            lineTo(567.7f, 103.1f)
            lineTo(567.7f, 164f)
            lineTo(543.1f, 164f)
            lineTo(543.1f, 12.8f)
            lineTo(587.7f, 12.8f)
            quadTo(602.6f, 12.8f, 613.3f, 15.8f)
            quadTo(624.1f, 18.9f, 631f, 24.5f)
            quadTo(638f, 30.1f, 641.3f, 38f)
            quadTo(644.6f, 45.9f, 644.6f, 55.5f)
            quadTo(644.6f, 63.4f, 642.2f, 70.2f)
            quadTo(639.8f, 77.1f, 635.4f, 82.6f)
            quadTo(630.9f, 88.2f, 624.4f, 92.3f)
            quadTo(617.9f, 96.4f, 609.6f, 98.7f)
            quadTo(614.1f, 101.4f, 617.4f, 106.4f)
            close()
            moveTo(731.2f, 164f)
            lineTo(706.5f, 164f)
            lineTo(706.5f, 12.8f)
            lineTo(731.2f, 12.8f)
            close()
            moveTo(922.2f, 12.8f)
            lineTo(922.2f, 164f)
            lineTo(909.7f, 164f)
            quadTo(906.9f, 164f, 904.9f, 163f)
            quadTo(902.9f, 162f, 901.1f, 159.7f)
            lineTo(818.1f, 53f)
            quadTo(818.4f, 56.1f, 818.6f, 59.1f)
            quadTo(818.7f, 62f, 818.7f, 64.6f)
            lineTo(818.7f, 164f)
            lineTo(797.1f, 164f)
            lineTo(797.1f, 12.8f)
            lineTo(809.9f, 12.8f)
            quadTo(811.5f, 12.8f, 812.6f, 13f)
            quadTo(813.7f, 13.1f, 814.6f, 13.5f)
            quadTo(815.6f, 14f, 816.4f, 14.8f)
            quadTo(817.2f, 15.6f, 818.2f, 16.9f)
            lineTo(901.3f, 123.7f)
            quadTo(901f, 120.4f, 900.9f, 117.3f)
            quadTo(900.7f, 114.1f, 900.7f, 111.4f)
            lineTo(900.7f, 12.8f)
            close()
        } }
    }
}
