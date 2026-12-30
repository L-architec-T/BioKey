package org.pcbu.libreclient.unlock

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.wifi.WifiManager
import java.io.IOException
import java.net.InetSocketAddress
import java.net.MulticastSocket
import java.net.NetworkInterface
import java.net.SocketAddress

/** Opens an [UnlockCastSession] on the phone's Wi-Fi, whatever the default network is (mobile, VPN). */
object UnlockCastConnector {
    fun open(context: Context, port: Int, deviceId: String, encKey: String, timeoutMs: Long): UnlockSession {
        val connectivity = context.getSystemService(ConnectivityManager::class.java)
        @Suppress("DEPRECATION") // the callback version would only add a wait
        val wifi = connectivity.allNetworks.firstOrNull { network ->
            connectivity.getNetworkCapabilities(network)?.let {
                it.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) && !it.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
            } == true
        } ?: throw UnlockSessionError.Network(IOException("not on Wi-Fi"))
        // Without it, Android drops multicast packets to save the battery.
        val lock = context.applicationContext.getSystemService(WifiManager::class.java)
            .createMulticastLock("biokey:unlock_cast").apply { setReferenceCounted(false) }
        val socket = MulticastSocket(null as SocketAddress?)
        try {
            val card = connectivity.getLinkProperties(wifi)?.interfaceName?.let { NetworkInterface.getByName(it) }
                ?: throw IOException("no Wi-Fi interface")
            lock.acquire()
            wifi.bindSocket(socket)
            socket.reuseAddress = true
            socket.bind(InetSocketAddress(port))
            return Locked(UnlockCastSession.open(socket, card, port, deviceId, encKey, timeoutMs), lock)
        } catch (e: Exception) {
            socket.close()
            if (lock.isHeld) lock.release()
            throw e as? UnlockSessionError ?: UnlockSessionError.Network(e)
        }
    }

    /** The PC's acknowledgement is multicast too: the lock lives as long as the session. */
    private class Locked(private val session: UnlockSession, private val lock: WifiManager.MulticastLock) : UnlockSession by session {
        override fun close() {
            session.close()
            if (lock.isHeld) lock.release()
        }
    }
}
