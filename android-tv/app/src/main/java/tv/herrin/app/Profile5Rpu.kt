// SPDX-License-Identifier: GPL-3.0-only
package tv.herrin.app

import java.nio.ByteBuffer
import kotlin.math.abs

/**
 * Single-layer HEVC Profile 5. Syntax reference: FFmpeg libavcodec/dovi_rpudec.c.
 * Parse in decode order. The renderer pairs each result with the original PTS.
 * No media bytes, identifiers or display metadata are persisted.
 */
internal class Profile5Rpu {
    class Color(val nonlinear: FloatArray, val offsets: FloatArray, val linear: FloatArray, val peak: Float)
    class Frame(val pieces: FloatArray, val color: Color) {
        fun sameTransform(other: Frame?) = other != null && (this === other ||
            (color.peak == other.color.peak && color.offsets.contentEquals(other.color.offsets) &&
                color.nonlinear.contentEquals(other.color.nonlinear) && color.linear.contentEquals(other.color.linear) &&
                pieces.contentEquals(other.pieces)))
    }

    private val curves = arrayOfNulls<FloatArray>(16)
    private var previous: Frame? = null
    var stage = 0
        private set

    fun reset() {
        previous = null
        curves.fill(null)
        stage = 0
    }

    /** Media3 delivers Annex B. Search backwards because the RPU follows slices. */
    fun read(sample: ByteBuffer): Frame? {
        stage = 1
        val bottom = maxOf(sample.position() + 3, sample.limit() - 65536)
        var end = sample.limit()
        var i = end - 3
        while (i >= bottom) {
            if (sample.get(i - 1).toInt() == 1 && sample.get(i - 2).toInt() == 0 && sample.get(i - 3).toInt() == 0) {
                if (sample.get(i).toInt() == 0x7c && sample.get(i + 1).toInt() == 1 && sample.get(i + 2).toInt() == 25) {
                    return try { decode(sample, i + 3, end) } catch (_: IllegalArgumentException) { null }
                }
                end = i - 3
            }
            i--
        }
        return previous
    }

    private fun decode(input: ByteBuffer, from: Int, end: Int): Frame {
        stage = 2
        require(end - from in 6..16384)
        val data = ByteArray(end - from)
        var zeros = 0
        var size = 0
        for (p in from until end) {
            val byte = input.get(p)
            if (zeros >= 2 && byte.toInt() == 3) {
                zeros = 0
                continue
            }
            data[size++] = byte
            zeros = if (byte.toInt() == 0) zeros + 1 else 0
        }
        while (size > 0 && data[size - 1].toInt() == 0) size--
        require(size > 5 && data[size - 1].toInt() == -128)
        stage = 3
        var crc = -1
        for (i in 0 until size - 1) {
            crc = crc xor (data[i].toInt() shl 24)
            repeat(8) { crc = (crc shl 1) xor if (crc < 0) 0x04c11db7 else 0 }
        }
        require(crc == 0)
        stage = 4
        val b = Bits(data, (size - 5) * 8)
        require(b.u(6) == 2 && b.u(11) < 256 && b.u(4) == 0)
        b.u(4)
        require(b.u(1) == 1)
        b.u(1)
        val kind = b.u(2)
        require(kind <= 1)
        val exponent = if (kind == 0) b.ue(32).also { require(it >= 13) } else 0
        b.u(2)
        require(b.u(1) == 1 && b.ue(8) == 2)
        b.ue(65535)
        b.ue(8)
        b.u(1)
        require(b.u(3) == 0)
        b.u(1)
        require(b.u(1) == 1)
        val hasColor = b.u(1) == 1
        val reuse = b.u(1) == 1
        val id = b.ue(15)
        stage = 5
        val mapping = if (reuse) requireNotNull(curves[id]) else b.curves(exponent)
        stage = 6
        val color = if (hasColor) b.color() else requireNotNull(previous?.color)
        val frame = Frame(mapping, color)
        curves[id] = mapping
        previous = frame
        stage = 0
        return frame
    }

    private class Bits(private val data: ByteArray, private val limit: Int) {
        private var pos = 0
        fun u(n: Int): Int {
            require(n in 0..32 && pos + n <= limit)
            var v = 0
            repeat(n) {
                v = (v shl 1) or ((data[pos / 8].toInt() shr (7 - pos % 8)) and 1)
                pos++
            }
            return v
        }
        fun ue(max: Int): Int {
            var n = 0
            while (u(1) == 0) require(++n <= 24)
            return ((1 shl n) - 1 + u(n)).also { require(it <= max) }
        }
        private fun coefficient(exponent: Int): Float {
            if (exponent == 0) return Float.fromBits(u(32)).also { require(it.isFinite() && abs(it) <= 65536f) }
            val code = ue(131072)
            val signed = if (code % 2 == 0) -code / 2 else (code + 1) / 2
            return signed + (u(exponent).toLong() and 0xffffffffL).toFloat() / (1L shl exponent)
        }

        // Each segment occupies seven vec4s: upper pivot, polynomial or bias,
        // then three orders of three single and four mixed terms.
        fun curves(exponent: Int): FloatArray {
            ue(255)
            ue(255)
            val pivots = Array(3) {
                var value = 0
                IntArray(ue(7) + 2) {
                    value += u(10)
                    require(value <= 1023)
                    value
                }
            }
            ue(65534)
            ue(65534)
            val out = FloatArray(3 * 8 * 28)
            for ((channel, points) in pivots.withIndex()) {
                for (segment in 0 until points.lastIndex) {
                    val index = (channel * 8 + segment) * 28
                    out[index] = if (segment == points.lastIndex - 1) 1f else points[segment + 1] / 1024f
                    if (ue(1) == 0) {
                        val order = ue(1) + 1
                        if (order == 1) require(u(1) == 0)
                        for (k in 0..order) out[index + 1 + k] = coefficient(exponent)
                    } else {
                        val order = u(2) + 1
                        require(order <= 3)
                        out[index + 1] = coefficient(exponent)
                        repeat(order) { k ->
                            repeat(7) { j -> out[index + 4 + 8 * k + j + (if (j >= 3) 1 else 0)] = coefficient(exponent) }
                        }
                    }
                }
            }
            return out
        }

        fun color(): Color {
            ue(15)
            ue(15)
            ue(65535)
            val nonlinear = FloatArray(9) { u(16).toShort() / 8192f }
            val offsets = FloatArray(3) { (u(32).toLong() and 0xffffffffL).toFloat() / (1L shl 28) }
            val linear = FloatArray(9) { u(16).toShort() / 16384f }
            u(16); u(16); u(16); u(32)
            require(u(5) in 8..16)
            u(6)
            u(12)
            var peak = u(12)
            u(10)
            val blocks = ue(64)
            pos = (pos + 7) and -8
            repeat(blocks) {
                val bits = ue(16384) * 8
                val level = u(8)
                val next = pos + bits
                require(next <= limit)
                if (level == 1 && bits >= 36) {
                    u(12)
                    val sceneMax = u(12)
                    if (sceneMax > 0) peak = sceneMax
                }
                pos = next
            }
            return Color(nonlinear, offsets, linear, if (peak > 0) peak / 4095f else 0.751827f)
        }
    }
}
