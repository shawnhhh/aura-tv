package tv.herrin.app

import android.content.Context
import android.net.Uri
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.Tracks
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.RendererCapabilities
import androidx.media3.exoplayer.mediacodec.MediaCodecSelector
import androidx.media3.exoplayer.video.MediaCodecVideoRenderer
import androidx.media3.extractor.*
import androidx.media3.extractor.mkv.MatroskaExtractor
import androidx.media3.extractor.mp4.Mp4Extractor
import androidx.media3.extractor.mp4.FragmentedMp4Extractor

/** Keep capability checks separate from actual frame evidence. An OEM codec can
 * exceed its declared limits and still render every frame. */
@androidx.annotation.OptIn(markerClass = [UnstableApi::class])
internal object PlaybackVideoSupport {
    private val profile7 = Regex("dvhe\\.0?7\\.[0-9]{2}",RegexOption.IGNORE_CASE)
    private val codec = Regex("(?:dvhe|dvh1|dva1|dvav|hev1|hvc1|avc1|avc3|av01|vp09|vp08|mp4v)(?:\\.[a-zA-Z0-9]{1,10}){1,12}", RegexOption.IGNORE_CASE)

    fun profile(value: String?) = value?.takeIf { it.length <= 96 && it.matches(codec) } ?: "unknown"
    fun label(mime: String?) = when (mime) {
        MimeTypes.VIDEO_DOLBY_VISION -> "杜比视界"
        MimeTypes.VIDEO_AV1 -> "AV1"
        MimeTypes.VIDEO_H265 -> "HEVC"
        MimeTypes.VIDEO_H264 -> "H.264"
        MimeTypes.VIDEO_VP9 -> "VP9"
        MimeTypes.VIDEO_VP8 -> "VP8"
        MimeTypes.VIDEO_MPEG2 -> "MPEG-2"
        MimeTypes.VIDEO_MP4V -> "MPEG-4"
        else -> "此"
    }

    fun missingNotice(mime: String?, codecs: String?, protected: Boolean): String = when {
        protected -> "受保护的视频轨无法播放"
        mime == MimeTypes.VIDEO_DOLBY_VISION && profile(codecs).lowercase().substringBeforeLast('.') in
            setOf("dvhe.05","dvhe.5","dvh1.05","dvh1.5") -> "设备无法播放杜比视界 Profile 5，请选择其他版本"
        else -> "当前设备未能启用" + label(mime) + "视频轨"
    }

    fun unselected(tracks: Tracks): Format? {
        if (!tracks.isTypeSelected(C.TRACK_TYPE_AUDIO) || tracks.isTypeSelected(C.TRACK_TYPE_VIDEO)) return null
        return tracks.groups.firstOrNull { it.type == C.TRACK_TYPE_VIDEO && it.length > 0 }?.getTrackFormat(0)
    }

    /** UHD Blu-ray profile 7 carries a backwards-compatible HEVC Main10 base.
     * Accept only explicit layer-zero VPS/SPS/PPS. Profile 5 is not compatible.
     * Media3 already handles profile 8. Never infer a profile from a file name. */
    fun compatibleBase(codecs: String?, encrypted: Boolean, csd: List<ByteArray>): Boolean {
        if (encrypted || codecs == null || !profile7.matches(codecs)) return false
        var mask = 0
        for (bytes in csd.take(4)) {
            var i = 0
            while (i + 6 < minOf(bytes.size,65536)) {
                if (bytes[i++].toInt() != 0 || bytes[i].toInt() != 0 || bytes[i+1].toInt() != 1) continue
                val header = bytes[i+2].toInt() and 255
                if ((header and 129) != 0 || (bytes[i+3].toInt() and 255) !in 1..7) continue
                when (header shr 1) {
                    32 -> mask = mask or 1
                    33 -> if ((bytes[i+5].toInt() and 31) == 2) mask = mask or 2
                    34 -> mask = mask or 4
                }
            }
        }
        return mask == 7
    }

    fun forDevice(context: Context, input: Format): Format {
        if (input.sampleMimeType != MimeTypes.VIDEO_DOLBY_VISION ||
            !compatibleBase(input.codecs,input.drmInitData != null || input.cryptoType != C.CRYPTO_TYPE_NONE,
                input.initializationData)) return input
        return runCatching {
            fun supported(f: Format) = RendererCapabilities.isFormatSupported(
                MediaCodecVideoRenderer.supportsFormat(context,MediaCodecSelector.DEFAULT,f), true)
            if (supported(input)) return input
            val base = input.buildUpon().setSampleMimeType(MimeTypes.VIDEO_H265).setCodecs(null).build()
            val capable = MediaCodecSelector.DEFAULT.getDecoderInfos(MimeTypes.VIDEO_H265,false,false).any { info ->
                info.hardwareAccelerated && info.capabilities?.profileLevels?.any {
                    it.profile == android.media.MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10
                } == true
            }
            if (capable && supported(base)) base else input
        }.getOrDefault(input)
    }
}

/** The mapping is made before track selection. No second request or seek,
 * and the samples, dimensions, color information and timestamps stay intact. */
@androidx.annotation.OptIn(markerClass = [UnstableApi::class])
internal class PlaybackVideoExtractors(
    private val upstream: ExtractorsFactory, private val context: Context, private val session: String?,
    private val interleaveBytes: java.util.concurrent.atomic.AtomicLong? = null
) : ExtractorsFactory by upstream {
    override fun createExtractors(): Array<Extractor> = wrap(upstream.createExtractors())
    override fun createExtractors(uri: Uri, responseHeaders: Map<String, List<String>>): Array<Extractor> =
        wrap(upstream.createExtractors(uri,responseHeaders))

    private fun wrap(extractors: Array<Extractor>): Array<Extractor> = extractors.map { extractor ->
        val targetExtractor = extractor.underlyingImplementation
        if (targetExtractor !is MatroskaExtractor && targetExtractor !is Mp4Extractor &&
            targetExtractor !is FragmentedMp4Extractor) extractor else object : ForwardingExtractor(extractor) {
            private val interleave = if (targetExtractor is MatroskaExtractor) {
                MatroskaInterleave({ context.cacheDir }, progress = interleaveBytes) { event, timeUs, bytes ->
                    RuntimeDiagnostics.record("PLAYBACK", event, "TIME_US" to timeUs, "BYTES" to bytes, session = session)
                }
            } else null

            override fun seek(position: Long, timeUs: Long) {
                interleave?.reset()
                super.seek(position, timeUs)
            }

            override fun release() {
                try { interleave?.reset() } finally { super.release() }
            }

            override fun read(input: ExtractorInput, seekPosition: PositionHolder): Int {
                val result = super.read(input, seekPosition)
                if (result == Extractor.RESULT_END_OF_INPUT) interleave?.finish()
                return result
            }

            override fun init(output: ExtractorOutput) {
                super.init(object : ForwardingExtractorOutput(output) {
                    override fun seekMap(seekMap: SeekMap) {
                        interleave?.durationUs = seekMap.durationUs
                        super.seekMap(seekMap)
                    }

                    override fun track(id: Int, type: Int): TrackOutput {
                        val target = super.track(id,type)
                        if (type != C.TRACK_TYPE_VIDEO && type != C.TRACK_TYPE_AUDIO) return target
                        val observed = object : ForwardingTrackOutput(target) {
                            private var count = 0
                            private var clear = false
                            private var totalBytes = 0L
                            private var progressReports = 0
                            private var lastProgressNs = 0L
                            private val isMkv = if (targetExtractor is MatroskaExtractor) 1L else 0L

                            override fun sampleMetadata(timeUs: Long, flags: Int, size: Int, offset: Int,
                                                        cryptoData: TrackOutput.CryptoData?) {
                                super.sampleMetadata(timeUs, flags, size, offset, cryptoData)
                                if (!clear || cryptoData != null) return
                                if (size > 0) totalBytes += size.toLong()
                                val currentCount = ++count
                                if (currentCount <= 64) {
                                    when (currentCount) {
                                        1, 16, 64 -> RuntimeDiagnostics.record("PLAYBACK", "TRACK_START_SAMPLE",
                                            "TYPE" to type.toLong(), "TRACK" to id.toLong(), "COUNT" to currentCount.toLong(),
                                            "TIME_US" to timeUs, "BYTES" to size.toLong(), session = session)
                                    }
                                    if (currentCount == 64) lastProgressNs = System.nanoTime()
                                } else if (progressReports < 48) {
                                    val nowNs = System.nanoTime()
                                    if (nowNs - lastProgressNs >= 2_500_000_000L) {
                                        lastProgressNs = nowNs
                                        progressReports++
                                        RuntimeDiagnostics.record("PLAYBACK", "TRACK_PROGRESS",
                                            "TYPE" to type.toLong(), "TRACK" to id.toLong(),
                                            "COUNT" to currentCount.toLong(), "TIME_US" to timeUs,
                                            "TOTAL_BYTES" to totalBytes, "MKV" to isMkv, session = session)
                                    }
                                }
                            }

                            override fun format(format: Format) {
                                clear = format.drmInitData == null && format.cryptoType == C.CRYPTO_TYPE_NONE
                                val mapped = if (type == C.TRACK_TYPE_VIDEO) PlaybackVideoSupport.forDevice(context,format)
                                    else format
                                if (mapped !== format) RuntimeDiagnostics.record("PLAYBACK","DV7_HEVC_BASE",session = session)
                                super.format(mapped)
                            }
                        }
                        return interleave?.track(id, type, observed) ?: observed
                    }
                })
            }
        }
    }.toTypedArray()
}
