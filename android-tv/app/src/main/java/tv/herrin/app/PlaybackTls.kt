package tv.herrin.app

import javax.net.ssl.*
import java.security.cert.CertificateException
import java.security.cert.CertPathValidatorException

/** A protocol-only compatibility attempt still uses OkHttp's original socket
 * factory, TLS versions, trust manager, hostname verification and pinning. */
internal enum class PlaybackTls {
    TRUST, PEER, TIMEOUT, PROTOCOL, HANDSHAKE, TRANSPORT;
    companion object {
        fun classify(error: Throwable): PlaybackTls {
            val causes = PlaybackFailureHints.causes(error)
            return when {
                causes.any { it is CertificateException || it is CertPathValidatorException } -> TRUST
                causes.any { it is SSLPeerUnverifiedException } -> PEER
                causes.any { it is java.io.InterruptedIOException } -> TIMEOUT
                causes.any { it is SSLProtocolException } -> PROTOCOL
                causes.any { it is SSLHandshakeException } -> HANDSHAKE
                else -> TRANSPORT
            }
        }
    }
}
