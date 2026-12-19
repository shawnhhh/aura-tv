package tv.herrin.app

import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.UnstableApi
import androidx.media3.common.util.Util
import androidx.media3.exoplayer.audio.AudioOffloadSupport
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.ForwardingAudioSink
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * Controls whether compressed audio passthrough/offload is permitted on the active
 * Media3 AudioSink. When speed != 1.0x is requested, passthrough is disabled so
 * Media3 decodes via MediaCodec/FFmpeg to PCM and runs SonicAudioProcessor reliably
 * without resetting PlaybackParameters.speed back to 1.0f.
 */
@OptIn(markerClass = [UnstableApi::class])
class AudioSpeedController {
    private val passthroughAllowed = AtomicBoolean(true)
    private val currentOutputMode = AtomicReference("UNKNOWN")

    fun setAllowPassthrough(allow: Boolean) {
        passthroughAllowed.set(allow)
    }

    fun isPassthroughAllowed(): Boolean = passthroughAllowed.get()

    fun recordOutputConfig(config: AudioSink.AudioTrackConfig) {
        val mode = when {
            config.offload -> "OFFLOAD"
            Util.isEncodingLinearPcm(config.encoding) -> "PCM"
            config.encoding == C.ENCODING_INVALID -> "UNKNOWN"
            else -> "PASSTHROUGH"
        }
        currentOutputMode.set(mode)
    }

    fun outputMode(): String = currentOutputMode.get()

    fun resetOutputMode() {
        currentOutputMode.set("UNKNOWN")
    }
}

@OptIn(markerClass = [UnstableApi::class])
internal fun needsTclPcm(manufacturer: String, brand: String, mime: String?): Boolean =
    (mime == MimeTypes.AUDIO_E_AC3 || mime == MimeTypes.AUDIO_E_AC3_JOC) &&
        (manufacturer.startsWith("TCL", ignoreCase = true) || brand.equals("TCL", ignoreCase = true))

@OptIn(markerClass = [UnstableApi::class])
internal class SwitchableAudioSink(
    delegate: AudioSink,
    private val controller: AudioSpeedController
) : ForwardingAudioSink(delegate) {
    private var stagingBuffer: java.nio.ByteBuffer? = null
    private var pendingStaging = false
    private var pendingPtsUs = C.TIME_UNSET
    private var pendingAccessUnits = 1

    private fun obtainStaging(needed: Int): java.nio.ByteBuffer {
        val current = stagingBuffer
        if (current != null && current.capacity() >= needed) {
            current.clear()
            current.order(java.nio.ByteOrder.LITTLE_ENDIAN)
            return current
        }
        val allocated = java.nio.ByteBuffer
            .allocateDirect(maxOf(needed, 64 * 1024))
            .order(java.nio.ByteOrder.LITTLE_ENDIAN)
        stagingBuffer = allocated
        return allocated
    }

    override fun handleBuffer(
        buffer: java.nio.ByteBuffer,
        presentationTimeUs: Long,
        encodedAccessUnitCount: Int
    ): Boolean {
        if (pendingStaging) {
            val staged = stagingBuffer
            if (staged == null) {
                pendingStaging = false
            } else if (presentationTimeUs == pendingPtsUs) {
                val handled = super.handleBuffer(staged, presentationTimeUs, pendingAccessUnits)
                if (handled) {
                    pendingStaging = false
                    pendingPtsUs = C.TIME_UNSET
                    buffer.position(buffer.limit())
                }
                return handled
            } else {
                val drained = super.handleBuffer(staged, pendingPtsUs, pendingAccessUnits)
                if (!drained) return false
                pendingStaging = false
                pendingPtsUs = C.TIME_UNSET
            }
        }
        if (!buffer.hasRemaining()) {
            return super.handleBuffer(buffer, presentationTimeUs, encodedAccessUnitCount)
        }
        val needed = buffer.remaining()
        val staged = obtainStaging(needed)
        staged.put(buffer.slice())
        staged.flip()
        pendingStaging = true
        pendingPtsUs = presentationTimeUs
        pendingAccessUnits = encodedAccessUnitCount
        val handled = super.handleBuffer(staged, presentationTimeUs, encodedAccessUnitCount)
        if (handled) {
            pendingStaging = false
            pendingPtsUs = C.TIME_UNSET
            buffer.position(buffer.limit())
        }
        return handled
    }

    override fun flush() {
        pendingStaging = false
        pendingPtsUs = C.TIME_UNSET
        stagingBuffer?.clear()
        super.flush()
    }

    override fun reset() {
        pendingStaging = false
        pendingPtsUs = C.TIME_UNSET
        stagingBuffer?.clear()
        super.reset()
    }

    override fun release() {
        pendingStaging = false
        pendingPtsUs = C.TIME_UNSET
        stagingBuffer = null
        super.release()
    }

    override fun supportsFormat(format: Format): Boolean =
        getFormatSupport(format) != AudioSink.SINK_FORMAT_UNSUPPORTED

    // Prevent the TCL HAL stall before it blocks audio writes. A protected
    // stream retains its original capability path. PCM itself is never filtered.
    private fun compressedAllowed(format: Format) = controller.isPassthroughAllowed() &&
        !(format.drmInitData == null && format.cryptoType == C.CRYPTO_TYPE_NONE &&
            needsTclPcm(android.os.Build.MANUFACTURER.orEmpty(), android.os.Build.BRAND.orEmpty(), format.sampleMimeType))

    override fun getFormatSupport(format: Format): Int {
        if (format.sampleMimeType != MimeTypes.AUDIO_RAW && !compressedAllowed(format)) {
            return AudioSink.SINK_FORMAT_UNSUPPORTED
        }
        return super.getFormatSupport(format)
    }

    override fun getFormatOffloadSupport(format: Format): AudioOffloadSupport {
        if (!compressedAllowed(format)) {
            return AudioOffloadSupport.DEFAULT_UNSUPPORTED
        }
        return super.getFormatOffloadSupport(format)
    }
}
