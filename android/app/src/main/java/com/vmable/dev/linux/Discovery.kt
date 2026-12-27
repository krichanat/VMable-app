package com.vmable.dev.linux

import android.net.ConnectivityManager
import android.net.LinkAddress
import android.net.LinkProperties
import android.net.Network
import android.net.wifi.WifiManager
import android.system.Os
import android.system.OsConstants
import java.io.File

/**
 * Printers and other devices that announce themselves in the local network (mDNS). Ubuntu's avahi-daemon looks for them; D-Bus
 * starts it when a program wants to know. Android's part: Wi-Fi throws such messages away unless an app holds a lock, which costs
 * power, so it is held only while avahi runs. And Android 17 lets an app talk to the local network only if the user agrees.
 */
class Discovery(private val linux: LinuxSession) : Service {
    private val connectivity = linux.context.getSystemService(ConnectivityManager::class.java)
    private val lock = linux.context.getSystemService(WifiManager::class.java).createMulticastLock("vmable:avahi").apply { setReferenceCounted(false) }
    private var addresses: List<LinkAddress>? = null

    private val network = object : ConnectivityManager.NetworkCallback() {
        override fun onLinkPropertiesChanged(n: Network, p: LinkProperties) {
            if (addresses != null && addresses != p.linkAddresses) quit()       // it would go on with the old ones
            addresses = p.linkAddresses
        }
    }

    override fun start(system: Bus, session: Bus) {
        system.onSignal("sender='org.freedesktop.DBus',member='NameOwnerChanged',arg0='$NAME'", { it.member == "NameOwnerChanged" && it.args.firstOrNull() == NAME }) {
            if (it.args[2] == "") lock.release() else lock.acquire()
        }
        connectivity.registerDefaultNetworkCallback(network, linux.handler)
    }

    override fun stop() {
        connectivity.unregisterNetworkCallback(network)
        lock.release()
    }

    /** The next program that asks starts it again. */
    fun quit() {
        val pid = runCatching { File(linux.root, "run/avahi-daemon/pid").readText().trim().toInt() }.getOrNull() ?: return
        // The file may be an old one, and its number another program's by now.
        if (runCatching { File("/proc/$pid/comm").readText().trim() }.getOrNull() == "avahi-daemon") runCatching { Os.kill(pid, OsConstants.SIGTERM) }
    }

    companion object {
        private const val NAME = "org.freedesktop.Avahi"
        /** android.permission.ACCESS_LOCAL_NETWORK, new in Android 17: other devices at home, not only printers. */
        fun permission(): String? = "android.permission.ACCESS_LOCAL_NETWORK".takeIf { android.os.Build.VERSION.SDK_INT >= 37 }
    }
}
