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
internal class AudioSpeedController {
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
internal class SwitchableAudioSink(
    delegate: AudioSink,
    private val controller: AudioSpeedController
) : ForwardingAudioSink(delegate) {
    override fun supportsFormat(format: Format): Boolean =
        getFormatSupport(format) != AudioSink.SINK_FORMAT_UNSUPPORTED

    override fun getFormatSupport(format: Format): Int {
        if (!controller.isPassthroughAllowed() && format.sampleMimeType != MimeTypes.AUDIO_RAW) {
            return AudioSink.SINK_FORMAT_UNSUPPORTED
        }
        return super.getFormatSupport(format)
    }

    override fun getFormatOffloadSupport(format: Format): AudioOffloadSupport {
        if (!controller.isPassthroughAllowed()) {
            return AudioOffloadSupport.DEFAULT_UNSUPPORTED
        }
        return super.getFormatOffloadSupport(format)
    }
}
