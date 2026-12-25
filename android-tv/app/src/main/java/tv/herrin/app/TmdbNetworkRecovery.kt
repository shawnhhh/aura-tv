package tv.herrin.app

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.Handler
import android.os.Looper
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.callbackFlow

/** Emits only when the default route gains Internet access after observation has started. */
internal fun tmdbNetworkRecoveries(context: Context) = callbackFlow {
    val manager = context.getSystemService(ConnectivityManager::class.java) ?: run {
        close()
        return@callbackFlow
    }
    val handler = Handler(Looper.getMainLooper())
    val initialNetwork = manager.activeNetwork
    var validatedNetwork = initialNetwork?.takeIf { network ->
        manager.getNetworkCapabilities(network)?.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) == true
    }
    val callback = object : ConnectivityManager.NetworkCallback() {
        override fun onCapabilitiesChanged(network: Network, capabilities: NetworkCapabilities) {
            if (!capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)) {
                if (network == validatedNetwork) validatedNetwork = null
            } else if (network != validatedNetwork) {
                validatedNetwork = network
                trySend(Unit)
            }
        }

        override fun onLost(network: Network) {
            if (network == validatedNetwork) validatedNetwork = null
        }
    }
    manager.registerDefaultNetworkCallback(callback, handler)
    awaitClose { manager.unregisterNetworkCallback(callback) }
}
