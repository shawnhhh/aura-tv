package tv.herrin.app

import androidx.media3.common.C
import androidx.media3.common.DataReader
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.ParsableByteArray
import androidx.media3.extractor.TrackOutput
import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.nio.file.Files

@androidx.annotation.OptIn(markerClass = [androidx.media3.common.util.UnstableApi::class])
class MatroskaInterleaveTest {
    private class Sink : TrackOutput {
        val payload = ByteArrayOutputStream()
        val samples = mutableListOf<List<Long>>()
        override fun format(format: Format) = Unit
        override fun sampleData(input: DataReader, length: Int, allowEndOfInput: Boolean, sampleDataPart: Int): Int {
            val chunk = ByteArray(length)
            val n = input.read(chunk, 0, length)
            if (n > 0) payload.write(chunk, 0, n)
            return n
        }
        override fun sampleData(data: ParsableByteArray, length: Int, sampleDataPart: Int) {
            payload.write(data.data, data.position, length)
            data.skipBytes(length)
        }
        override fun sampleMetadata(timeUs: Long, flags: Int, size: Int, offset: Int, cryptoData: TrackOutput.CryptoData?) {
            samples.add(listOf(timeUs, flags.toLong(), size.toLong(), offset.toLong()))
        }
    }

    private fun TrackOutput.stamp(seconds: Int, size: Int = 0, offset: Int = 0) =
        sampleMetadata(seconds * 1_000_000L, C.BUFFER_FLAG_KEY_FRAME, size, offset, null)
    private fun TrackOutput.mime(value: String, crypto: Int = C.CRYPTO_TYPE_NONE) =
        format(Format.Builder().setSampleMimeType(value).setCryptoType(crypto).build())

    @Test fun lowHeapStreamingLeavesSpaceForDecoderAndLoadingBursts() {
        val mib = 1024L * 1024
        assertEquals(48 * mib, FongMiExoPlayerFactory.streamingTargetBytes(192 * mib, "http")!!.toLong())
        assertEquals(64 * mib, FongMiExoPlayerFactory.streamingTargetBytes(256 * mib, "https")!!.toLong())
        assertNull(FongMiExoPlayerFactory.streamingTargetBytes(192 * mib, "file"))
        assertNull(FongMiExoPlayerFactory.streamingTargetBytes(512 * mib, "https"))
    }

    @Test fun lateAudioNeedsNewFramesInEachIntervalAndHasAHardDeadline() {
        val mib = 1024L * 1024
        val progress = com.fongmi.android.tv.player.VideoBufferProgress()
        progress.begin(0, 200 * mib)
        assertFalse(progress.takeExtension(0, 200 * mib))
        progress.begin(0, 200 * mib)
        progress.frame()
        assertTrue(progress.takeExtension(0, 220 * mib))
        assertFalse(progress.takeExtension(0, 221 * mib))
        progress.begin(0, 221 * mib)
        for (index in 1..3) assertTrue(progress.takeExtension(0, (221 + index * 64) * mib))
        assertFalse(progress.takeExtension(0, 500 * mib))
    }

    @Test fun twoLargeGroupsKeepEnoughAudioForTheNextMinuteWithoutInventingFrames() {
        val clock = MatroskaReadAhead()
        val sec = 1_000_000L
        clock.start(0, 7200 * sec, C.TIME_UNSET, 0)
        clock.video(1_000_000)
        assertEquals(C.TIME_UNSET, clock.limitUs)
        clock.audio(3 * sec, 0)
        assertEquals(4 * sec, clock.limitUs)
        clock.audio(159 * sec, 0)
        assertEquals(85 * sec, clock.limitUs)
        // Reproduce the second 66 s group transfer on Vidda.
        repeat(660) { clock.video((it + 1L) * 100_000_000L) }
        assertEquals(151 * sec, clock.limitUs)
        clock.audio(160 * sec, 66_000_000_000L)
        assertEquals(151 * sec, clock.limitUs)
        clock.video(166_000_000_000L)
        assertEquals(151_250_000L, clock.limitUs)
        repeat(120) { clock.video(166_000_000_000L + (it + 1L) * 100_000_000L) }
        assertEquals(161 * sec, clock.limitUs)
        clock.audio(7199 * sec, 200_000_000_000L)
        assertTrue(clock.limitUs >= 7199 * sec)
        clock.reset()
        assertFalse(clock.active)
        assertEquals(C.TIME_UNSET, clock.limitUs)
        clock.start(539 * sec, 7200 * sec, 491 * sec, 0)
        assertEquals(492 * sec, clock.limitUs)
        clock.audio(588 * sec, 0)
        assertEquals(551 * sec, clock.limitUs)
    }

    @Test fun realAudioClockReleasesOnlyDueVideoIncludingLacesAndRingWrap() {
        val dir = Files.createTempDirectory("mkv").toFile()
        val counter = java.util.concurrent.atomic.AtomicLong()
        val queue = MatroskaInterleave({ dir }, 9L, counter)
        try {
            val sink = Sink()
            val video = queue.track(1, C.TRACK_TYPE_VIDEO, sink)
            val audio = queue.track(7, C.TRACK_TYPE_AUDIO, Sink())
            video.mime(MimeTypes.VIDEO_H265)
            audio.mime(MimeTypes.AUDIO_E_AC3)
            video.stamp(539)
            video.stamp(544)
            video.sampleData(ParsableByteArray(byteArrayOf(1, 2, 3, 4)), 4)
            video.stamp(545, 2, 2)
            video.stamp(546, 2)
            video.sampleData(DataReader { data, pos, _ -> byteArrayOf(5, 6, 7).copyInto(data, pos); 3 }, 3, false)
            video.stamp(547, 3)
            audio.stamp(491)
            assertEquals(2, sink.samples.size)
            assertEquals(7L, counter.get())
            assertEquals(0, sink.payload.size())
            assertTrue(dir.list()!!.isEmpty())
            audio.stamp(544)
            assertEquals(listOf(545000000L, 1L, 2L, 2L), sink.samples.last())
            video.sampleData(ParsableByteArray(byteArrayOf(8, 9, 10, 11)), 4, TrackOutput.SAMPLE_DATA_PART_MAIN)
            video.stamp(548, 4)
            audio.stamp(546)
            assertEquals(7, sink.payload.size())
            queue.finish()
            assertArrayEquals(ByteArray(11) { (it + 1).toByte() }, sink.payload.toByteArray())
            assertEquals(listOf(539, 544, 545, 546, 547, 548), sink.samples.map { (it.first()/1000000).toInt() })
        } finally {
            queue.reset()
            assertTrue(dir.delete())
        }
    }

    @Test fun seekDropsOnlyOldPendingDataAndCapacityCannotOverwriteUnreadBytes() {
        val dir = Files.createTempDirectory("mkv").toFile()
        val queue = MatroskaInterleave({ dir }, 2L)
        try {
            val sink = Sink()
            val video = queue.track(1, C.TRACK_TYPE_VIDEO, sink)
            video.mime(MimeTypes.VIDEO_H265)
            queue.track(2, C.TRACK_TYPE_AUDIO, Sink()).mime(MimeTypes.AUDIO_E_AC3)
            video.stamp(0)
            video.stamp(5)
            video.sampleData(ParsableByteArray(byteArrayOf(1, 2)), 2)
            video.stamp(6, 2)
            assertThrows(IOException::class.java) { video.sampleData(ParsableByteArray(byteArrayOf(3)), 1) }
            queue.reset()
            video.sampleData(ParsableByteArray(byteArrayOf(9)), 1)
            video.stamp(539, 1)
            queue.finish()
            assertArrayEquals(byteArrayOf(9), sink.payload.toByteArray())
        } finally {
            queue.reset()
            assertTrue(dir.delete())
        }
    }

    @Test fun normallyInterleavedProtectedDolbyVisionAndMultipleAudioNeverUseDisk() {
        for (case in 0..4) {
            val queue = MatroskaInterleave({ error("unexpected disk access") })
            val sink = Sink()
            val video = queue.track(1, C.TRACK_TYPE_VIDEO, sink)
            val audio = queue.track(2, C.TRACK_TYPE_AUDIO, Sink())
            video.mime(if (case == 1) MimeTypes.VIDEO_DOLBY_VISION else MimeTypes.VIDEO_H265,
                if (case == 2) C.CRYPTO_TYPE_FRAMEWORK else C.CRYPTO_TYPE_NONE)
            audio.mime(if (case == 3) MimeTypes.AUDIO_AAC else MimeTypes.AUDIO_E_AC3)
            if (case == 4) queue.track(3, C.TRACK_TYPE_AUDIO, Sink()).mime(MimeTypes.AUDIO_E_AC3)
            repeat(100) {
                if (case == 0) audio.stamp(it)
                video.stamp(it)
            }
            assertEquals(100, sink.samples.size)
            queue.reset()
        }
    }
}
