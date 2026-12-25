package tv.herrin.app

import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer

@androidx.annotation.OptIn(markerClass = [androidx.media3.common.util.UnstableApi::class])
class Profile5RpuTest {
    @Test fun formatGatePreservesNativeProfilesOtherTracksAndProtectedStreams() {
        val video = Format.Builder().setSampleMimeType(MimeTypes.VIDEO_DOLBY_VISION)
        for (codec in listOf("dvhe.05.06", "dvh1.05.01", "dvhe.5.06"))
            assertTrue(Profile5Renderer.accepts(video.setCodecs(codec).build()))
        for (codec in listOf("dvhe.07.06", "dvhe.08.09", "dvhe.05", "dvav.05.06", null))
            assertFalse(Profile5Renderer.accepts(video.setCodecs(codec).build()))
        video.setCodecs("dvhe.05.06")
        assertFalse(Profile5Renderer.accepts(video.setSampleMimeType(MimeTypes.VIDEO_H265).build()))
        video.setSampleMimeType(MimeTypes.VIDEO_DOLBY_VISION).setCryptoType(C.CRYPTO_TYPE_FRAMEWORK)
        assertFalse(Profile5Renderer.accepts(video.build()))
    }

    // Synthetic unencrypted Annex B sample. Identity polynomial, one MMR
    // component and neutral color matrices, with an optional previous-RPU id.
    private fun sample(reuse: Boolean): ByteBuffer {
        val bits = StringBuilder()
        fun put(n: Int, count: Int) { bits.append(n.toString(2).padStart(count, '0')) }
        fun ue(n: Int) {
            val digits = (n + 1).toString(2)
            bits.append("0".repeat(digits.length - 1) + digits)
        }
        fun coef(n: Int) { ue(if (n > 0) 2 * n - 1 else -2 * n); put(0, 13) }
        put(2, 6); put(18, 11); put(0, 8); put(1, 1); put(0, 3); ue(13); put(1, 3)
        ue(2); ue(2); ue(4); put(1, 6); put(if (reuse) 1 else 2, 2); ue(0)
        if (!reuse) {
            ue(0); ue(0)
            repeat(3) { ue(0); put(0, 10); put(1023, 10) }
            ue(0); ue(0)
            repeat(2) { ue(0); ue(0); put(0, 1); coef(0); coef(1) }
            ue(1); put(0, 2); coef(0)
            repeat(7) { coef(if (it == 2) 1 else 0) }
            ue(0); ue(0); ue(0)
            repeat(9) { put(if (it % 4 == 0) 8192 else 0, 16) }
            repeat(3) { put(if (it == 0) 0 else 1 shl 27, 32) }
            repeat(9) { put(if (it % 4 == 0) 16384 else 0, 16) }
            put(0, 80); put(12, 5); put(1, 6); put(0, 12); put(3000, 12); put(0, 10)
            ue(1)
            while (bits.length % 8 != 0) bits.append('0')
            ue(5); put(1, 8); put(0, 12); put(2800, 12); put(900, 12); put(0, 4)
        }
        while (bits.length % 8 != 0) bits.append('0')
        var crc = 0xffffffffL
        for (bit in bits) {
            val feedback = (crc shr 31).toInt() xor bit.digitToInt()
            crc = ((crc shl 1) and 0xffffffffL) xor if (feedback != 0) 0x04c11db7L else 0L
        }
        bits.append(crc.toString(2).padStart(32, '0'))
        val out = ByteArrayOutputStream()
        out.write(byteArrayOf(0, 0, 1, 38, 1, 33, 0, 0, 0, 1, 124, 1, 25))
        var zeros = 0
        for (word in bits.chunked(8)) {
            val v = word.toInt(2)
            if (zeros == 2 && v <= 3) { out.write(3); zeros = 0 }
            out.write(v)
            zeros = if (v == 0) zeros + 1 else 0
        }
        out.write(128)
        return ByteBuffer.wrap(out.toByteArray())
    }

    @Test fun readsOnlyTheRpuAndKeepsInputIntact() {
        val reader = Profile5Rpu()
        val data = sample(false)
        val before = data.array().clone()
        val frame = requireNotNull(reader.read(data.asReadOnlyBuffer()))
        assertEquals(1f, frame.pieces[2])
        assertEquals(1f, frame.pieces[16 * 28 + 6])
        assertEquals(1f, frame.color.nonlinear[4])
        assertEquals(0.5f, frame.color.offsets[1])
        assertEquals(2800f / 4095, frame.color.peak)
        assertArrayEquals(before, data.array())
        assertEquals(0, data.position())
        assertTrue(frame.sameTransform(reader.read(sample(true))))
        reader.reset()
        assertNull(reader.read(sample(true)))
    }

    @Test fun badOrTruncatedRpuDoesNotPoisonReferenceState() {
        val reader = Profile5Rpu()
        val damaged = sample(false)
        damaged.put(15, (damaged[15].toInt() xor 32).toByte())
        assertNull(reader.read(damaged))
        assertNull(reader.read(sample(true)))
        val good = sample(false)
        for (n in 0 until good.limit()) {
            val truncated = good.duplicate()
            truncated.limit(n)
            assertNull(reader.read(truncated))
        }
        assertNotNull(reader.read(good))
    }
}
