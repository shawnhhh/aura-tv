package tv.herrin.app

import androidx.media3.common.C
import androidx.media3.common.DataReader
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.ParsableByteArray
import androidx.media3.common.util.UnstableApi
import androidx.media3.extractor.ForwardingTrackOutput
import androidx.media3.extractor.TrackOutput
import java.io.EOFException
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.util.ArrayDeque

/**
 * Some MKVs group a minute or more of HEVC before the matching audio. The player
 * can hit its byte limit with zero playable duration. Keep a small video lead in
 * SampleQueue and feed the rest back in decode order as the audio clock advances.
 * All calls run on the extractor thread. Never open another media connection.
 */
@androidx.annotation.OptIn(markerClass = [UnstableApi::class])
internal class MatroskaInterleave(
    private val directory: () -> File,
    private val capacity: Long = 896L * 1024 * 1024,
    private val progress: java.util.concurrent.atomic.AtomicLong? = null,
    private val report: (String, Long, Long) -> Unit = { _, _, _ -> }
) {
    private var videoId: Int? = null
    private var audioId: Int? = null
    private var permitted = true
    private var video: TrackOutput? = null
    private var startUs = C.TIME_UNSET
    private var audioUs = C.TIME_UNSET
    private val ahead = MatroskaReadAhead()
    var durationUs: Long = C.TIME_UNSET
    private var written = 0L
    private var consumed = 0L
    private var file: RandomAccessFile? = null
    private var firstDrain = true
    private var reports = 0
    private val scratch by lazy { ByteArray(64 * 1024) }
    private val bytes by lazy { ParsableByteArray(scratch) }
    private data class Frame(val timeUs: Long, val flags: Int, val size: Int, val offset: Int, val end: Long)
    private val pending = ArrayDeque<Frame>()

    fun track(id: Int, type: Int, target: TrackOutput): TrackOutput {
        val isVideo = type == C.TRACK_TYPE_VIDEO
        return object : ForwardingTrackOutput(target) {
            override fun format(format: Format) {
                if (format.drmInitData != null || format.cryptoType != C.CRYPTO_TYPE_NONE ||
                    !acceptFormat(id, type, format.sampleMimeType)) {
                    if (file != null) throw IOException("Track changed during Matroska buffering")
                    permitted = false
                }
                if (isVideo) video = target
                super.format(format)
            }

            override fun sampleData(input: DataReader, length: Int, allowEndOfInput: Boolean): Int =
                sampleData(input, length, allowEndOfInput, TrackOutput.SAMPLE_DATA_PART_MAIN)

            override fun sampleData(input: DataReader, length: Int, allowEndOfInput: Boolean, sampleDataPart: Int): Int {
                if (!isVideo || file == null) return super.sampleData(input, length, allowEndOfInput, sampleDataPart)
                val count = input.read(scratch, 0, minOf(length, scratch.size))
                if (count == C.RESULT_END_OF_INPUT) {
                    if (!allowEndOfInput) throw EOFException()
                } else append(scratch, 0, count, sampleDataPart)
                return count
            }

            override fun sampleData(data: ParsableByteArray, length: Int) =
                sampleData(data, length, TrackOutput.SAMPLE_DATA_PART_MAIN)

            override fun sampleData(data: ParsableByteArray, length: Int, sampleDataPart: Int) {
                if (!isVideo || file == null) return super.sampleData(data, length, sampleDataPart)
                append(data.data, data.position, length, sampleDataPart)
                data.skipBytes(length)
            }

            override fun sampleMetadata(timeUs: Long, flags: Int, size: Int, offset: Int,
                                        cryptoData: TrackOutput.CryptoData?) {
                if (cryptoData != null || flags and C.BUFFER_FLAG_ENCRYPTED != 0) {
                    if (file != null) throw IOException("Unexpected protected Matroska sample")
                    permitted = false
                }
                if (isVideo && file != null) {
                    if (pending.size >= 12_000) throw IOException("Matroska frame limit")
                    pending.addLast(Frame(timeUs, flags, size, offset, written))
                    if (size > 0) progress?.addAndGet(size.toLong())
                    if (ahead.active) {
                        ahead.video(System.nanoTime())
                        drain(false)
                    } else if (written - consumed >= 96L * 1024 * 1024 && durationUs > 0L &&
                        timeUs - maxOf(startUs, audioUs) >= 30_000_000L) {
                        // This file has genuinely long groups. Keep enough audio
                        // in the player to read the next one before the last
                        // playable frame, even on a low-memory TV.
                        ahead.start(startUs, durationUs, audioUs, System.nanoTime())
                        if (reports <= 4) report("MKV_VIDEO_READ_AHEAD", timeUs, written - consumed)
                    }
                    return
                }
                super.sampleMetadata(timeUs, flags, size, offset, cryptoData)
                if (!permitted || videoId == null || audioId == null || timeUs == C.TIME_UNSET) return
                if (!isVideo) {
                    audioUs = maxOf(audioUs, timeUs)
                    if (ahead.active) ahead.audio(audioUs, System.nanoTime())
                    drain(false)
                    return
                }
                if (startUs == C.TIME_UNSET) startUs = timeUs
                // Do not switch in the middle of a laced block. Leave enough
                // direct samples to decode from the preceding seek point.
                if (offset == 0 && timeUs - maxOf(startUs, audioUs) > 4_000_000L) {
                    open(timeUs)
                }
            }
        }
    }

    private fun acceptFormat(id: Int, type: Int, mime: String?): Boolean {
        if (type == C.TRACK_TYPE_VIDEO) {
            if (mime != MimeTypes.VIDEO_H265 || (videoId != null && videoId != id)) return false
            videoId = id
        } else {
            if (mime != MimeTypes.AUDIO_E_AC3 || (audioId != null && audioId != id)) return false
            audioId = id
        }
        return true
    }

    private fun open(timeUs: Long) {
        val dir = directory()
        if (dir.usableSpace < capacity + 512L * 1024 * 1024) {
            permitted = false
            return
        }
        val path = File.createTempFile("mkv-", ".tmp", dir)
        try {
            val opened = RandomAccessFile(path, "rw")
            // Unlink before writing any media. Close, cancellation or process
            // death reclaims every byte. No cache key can be reused by another item.
            if (!path.delete()) {
                opened.close()
                throw IOException("Cannot detach private Matroska buffer")
            }
            file = opened
        } finally {
            if (path.exists()) path.delete()
        }
        if (reports++ < 4) report("MKV_VIDEO_QUEUED", timeUs, 0L)
    }

    private fun append(src: ByteArray, pos: Int, count: Int, part: Int) {
        if (part != TrackOutput.SAMPLE_DATA_PART_MAIN || count > capacity - (written - consumed))
            throw IOException("Unsupported or oversized Matroska group")
        val output = checkNotNull(file)
        var offset = 0
        while (offset < count) {
            val position = written % capacity
            val n = minOf(count - offset.toLong(), capacity - position).toInt()
            output.seek(position)
            output.write(src, pos + offset, n)
            offset += n
            written += n
        }
    }

    fun finish() = drain(true)

    private fun drain(eof: Boolean) {
        val input = file ?: return
        val target = checkNotNull(video)
        val before = consumed
        val limitUs = if (ahead.active) ahead.limitUs else audioUs + 1_000_000L
        while (pending.isNotEmpty()) {
            val frame = pending.first
            if (!eof && frame.timeUs > limitUs) break
            // A corrupt timeline or truncated audio must not flush hundreds of
            // megabytes into SampleQueue in a single extractor call.
            if (frame.end - before > 32L * 1024 * 1024) throw IOException("Matroska timestamp discontinuity")
            if (firstDrain) {
                if (reports <= 4) report("MKV_VIDEO_DRAINED", frame.timeUs, written - consumed)
                firstDrain = false
            }
            while (consumed < frame.end) {
                val position = consumed % capacity
                val n = minOf(scratch.size.toLong(), frame.end - consumed, capacity - position).toInt()
                input.seek(position)
                input.readFully(scratch, 0, n)
                bytes.reset(scratch, n)
                target.sampleData(bytes, n)
                consumed += n
            }
            target.sampleMetadata(frame.timeUs, frame.flags, frame.size, frame.offset, null)
            pending.removeFirst()
        }
        if (pending.isEmpty() && written == consumed) closeFile()
    }

    private fun closeFile() {
        ahead.reset()
        val previous = file
        file = null
        written = 0
        consumed = 0
        firstDrain = true
        previous?.close()
    }

    fun reset() {
        pending.clear()
        startUs = C.TIME_UNSET
        audioUs = C.TIME_UNSET
        closeFile()
    }
}

/**
 * For long groups the last part of an already demuxed video stays on disk while
 * Media3 receives the matching (much smaller) audio. This lets the same reader
 * reach the next group early. During video-only input, release that tail at
 * playback pace, never beyond received audio. The limit only controls delivery,
 * never the original PTS, the player clock, or the order of samples.
 */
internal class MatroskaReadAhead {
    private var durationUs = 0L
    private var firstUs = 0L
    private var audioUs = C.TIME_UNSET
    private var tickNs = 0L
    var limitUs = C.TIME_UNSET
        private set
    val active get() = durationUs > 0L

    fun start(firstUs: Long, durationUs: Long, audioUs: Long, nowNs: Long) {
        this.firstUs = firstUs
        this.durationUs = durationUs
        audio(audioUs, nowNs)
    }

    fun audio(timeUs: Long, nowNs: Long) {
        tickNs = nowNs
        audioUs = timeUs
        if (timeUs == C.TIME_UNSET) return
        // Always pass the first GOPs around a seek. Taper the reserve near
        // the end so the final audio group empties the FIFO before EOF.
        val reserve = minOf(75_000_000L, (durationUs - timeUs).coerceAtLeast(0) / 3)
        val target = maxOf(firstUs + 12_000_000L, timeUs + 1_000_000L - reserve)
        limitUs = maxOf(limitUs, minOf(timeUs + 1_000_000L, target))
    }

    fun video(nowNs: Long) {
        if (audioUs == C.TIME_UNSET) return
        // A long pause must not push a whole group into SampleQueue at once.
        val step = ((nowNs - tickNs) / 1_000L).coerceIn(0L, 250_000L)
        tickNs = nowNs
        limitUs = minOf(audioUs + 1_000_000L, limitUs + step)
    }

    fun reset() {
        durationUs = 0L
        audioUs = C.TIME_UNSET
        limitUs = C.TIME_UNSET
    }
}
