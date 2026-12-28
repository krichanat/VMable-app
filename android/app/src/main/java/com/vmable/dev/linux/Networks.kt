package com.vmable.dev.linux

import android.telephony.SubscriptionManager
import android.Manifest
import android.annotation.SuppressLint
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkCapabilities.TRANSPORT_CELLULAR
import android.net.NetworkCapabilities.TRANSPORT_ETHERNET
import android.net.NetworkCapabilities.TRANSPORT_WIFI
import android.net.NetworkRequest
import android.net.TrafficStats
import android.net.wifi.ScanResult
import android.net.wifi.WifiInfo
import android.net.wifi.WifiManager
import android.provider.Settings
import java.net.Inet4Address
import java.util.UUID

/**
 * org.freedesktop.NetworkManager: Android's networks as GNOME knows them, so its Wi-Fi menu, its
 * Settings page and "am I online?" work. Android lets no app switch or join Wi-Fi by itself: those
 * requests open Android's own Wi-Fi panel on top of the desktop.
 */
class Networks(private val linux: LinuxSession) : Service {
    private val context = linux.context
    private val wifi = context.getSystemService(WifiManager::class.java)
    private val connectivity = context.getSystemService(ConnectivityManager::class.java)
    private lateinit var bus: Bus
    private var numbers = 0

    /** A network Android is on. NetworkManager's view: a device, with an active connection, made from saved settings. */
    private class Link(val transport: Int, val device: String, val number: Int) {
        val active = "$ROOT/ActiveConnection/$number"
        val settings = "$ROOT/Settings/$number"
        val ip4 = "$ROOT/IP4Config/$number"
        val ip6 = "$ROOT/IP6Config/$number"
        val since = System.currentTimeMillis() / 1000
        var name = ""
        var caps: NetworkCapabilities? = null
    }

    // All of this is used on linux.handler only.
    private val links = LinkedHashMap<Network, Link>()
    private var default: Network? = null
    private val accessPoints = LinkedHashMap<String, String>()      // BSSID -> object path
    private var joining: Link? = null                               // chosen in GNOME, not there yet
    private var bssid: String? = null
    private var sims = emptyList<Mobile>()
    private val mobile get() = SubscriptionManager.getActiveDataSubscriptionId().let { id -> sims.find { it.sim == id } } ?: sims.firstOrNull()

    override fun start(system: Bus, session: Bus) {
        bus = system
        system.manage("/org/freedesktop", ROOT)
        system.export(ROOT) { iface(NM) { manager() } }
        system.export("$ROOT/Settings") { iface("$NM.Settings") { settings() } }
        system.export("$ROOT/AgentManager") {
            iface("$NM.AgentManager") {
                method("Register", "s") { emptyList() }
                method("RegisterWithCapabilities", "su") { emptyList() }
                method("Unregister") { emptyList() }
            }
        }
        system.export("$ROOT/DnsManager") {
            iface("$NM.DnsManager") { prop("Mode", "s", "default"); prop("RcManager", "s", "file"); prop("Configuration", "aa{sv}", emptyList<Any>()) }
        }
        if (context.packageManager.hasSystemFeature(PackageManager.FEATURE_WIFI)) device(WIFI, 2, "wlan0")
        system.export(MODEM) { modem() }
        system.own(NM)
        system.own(MM)

        linux.handler.post { lookForSims(); showRadio(); showAccessPoints() }
        for (t in listOf(TRANSPORT_WIFI, TRANSPORT_ETHERNET, TRANSPORT_CELLULAR)) {
            val c = Callback(t).also { callbacks += it }
            val request = NetworkRequest.Builder().addTransportType(t).addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                .removeCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN).build()
            connectivity.registerNetworkCallback(request, c, linux.handler)
        }
        connectivity.registerDefaultNetworkCallback(defaults, linux.handler)
        context.registerReceiver(receiver, IntentFilter().apply {
            addAction(WifiManager.SCAN_RESULTS_AVAILABLE_ACTION)
            addAction(WifiManager.WIFI_STATE_CHANGED_ACTION)
            addAction(SIM_STATE)
            addAction(Intent.ACTION_AIRPLANE_MODE_CHANGED)
        }, null, linux.handler)
        scan()
    }

    override fun stop() {
        for (c in callbacks + defaults) runCatching { connectivity.unregisterNetworkCallback(c) }
        runCatching { context.unregisterReceiver(receiver) }
        sims.forEach(Mobile::end)
    }

    /** The user answered Android's permission question. */
    fun permissionsChanged() {
        // Only callbacks registered from now on include the network's name.
        for (c in callbacks) runCatching { connectivity.unregisterNetworkCallback(c) }
        callbacks.clear()
        linux.handler.post { links.keys.toList().forEach(::remove) }
        val t = TRANSPORT_WIFI
        for (x in listOf(t, TRANSPORT_ETHERNET, TRANSPORT_CELLULAR)) {
            val c = Callback(x).also { callbacks += it }
            connectivity.registerNetworkCallback(NetworkRequest.Builder().addTransportType(x).build(), c, linux.handler)
        }
        scan()
    }

    // ---------------------------------------------------------------- what Android reports

    private val callbacks = ArrayList<ConnectivityManager.NetworkCallback>()

    private inner class Callback(val transport: Int) : ConnectivityManager.NetworkCallback(FLAG_INCLUDE_LOCATION_INFO) {
        override fun onCapabilitiesChanged(n: Network, c: NetworkCapabilities) {
            val link = links[n] ?: add(n, transport)
            link.caps = c
            showLink(n, link)
        }
        override fun onLinkPropertiesChanged(n: Network, p: LinkProperties) { links[n]?.let { showAddresses(it, p) } }
        override fun onLost(n: Network) = remove(n)
    }
    private val defaults = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(n: Network) { default = n; showState() }
        override fun onLost(n: Network) { if (default == n) default = null; showState() }
    }
    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(c: Context, i: Intent) {
            if (i.action == SIM_STATE) lookForSims()
            showSignal(); showRadio(); showAccessPoints()
        }
    }

    private fun add(n: Network, transport: Int): Link {
        val device = when (transport) { TRANSPORT_WIFI -> WIFI; TRANSPORT_ETHERNET -> WIRED; else -> MOBILE }
        if (transport != TRANSPORT_WIFI) device(device, if (transport == TRANSPORT_CELLULAR) 8 else 1, connectivity.getLinkProperties(n)?.interfaceName ?: "eth0")
        joining?.takeIf { it.device == device }?.let(::dropJoining)
        val link = Link(transport, device, ++numbers)
        links[n] = link
        exportLink(link, ACTIVATED)
        return link
    }

    private fun remove(n: Network) {
        val link = links.remove(n) ?: return
        unexportLink(link)
        if (link.transport == TRANSPORT_WIFI) {
            bssid = null
            bus.update(WIFI, "$NM.Device.Wireless", "ActiveAccessPoint" to "/")
            showAccessPoints()
        } else {
            bus.unexport(link.device)
        }
        showState()
    }

    private fun showLink(n: Network, link: Link) {
        val c = link.caps ?: return
        if (link.transport == TRANSPORT_WIFI) (c.transportInfo as? WifiInfo)?.let { info ->
            val name = info.ssid?.removeSurrounding("\"")?.takeIf { it != WifiManager.UNKNOWN_SSID } ?: "Wi-Fi"
            link.name = name
            bssid = info.bssid?.takeIf { it != "02:00:00:00:00:00" } ?: UNNAMED
            accessPoint(bssid!!, name.toByteArray(), strength(info.rssi), info.frequency, security(info.currentSecurityType), info.maxSupportedRxLinkSpeedMbps)
            bus.update(WIFI, "$NM.Device.Wireless", "ActiveAccessPoint" to accessPoints[bssid!!]!!, "Bitrate" to info.linkSpeed.coerceAtLeast(0) * 1000,
                "AccessPoints" to accessPoints.values.toList())
            bus.update(link.active, "$NM.Connection.Active", "SpecificObject" to accessPoints[bssid!!]!!)
        } else {
            link.name = if (link.transport == TRANSPORT_ETHERNET) "Ethernet" else "Mobile data"
        }
        if (bus.get(link.active, "$NM.Connection.Active", "Id") != link.name) {
            bus.update(link.active, "$NM.Connection.Active", "Id" to link.name)
            bus.emit(link.settings, "$NM.Settings.Connection", "Updated")
        }
        showState()
    }

    private fun lookForSims() {
        val now = runCatching { Mobile.sims(context) }.getOrDefault(emptyList())
        if (now == sims.map { it.sim }) return
        sims.forEach(Mobile::end)
        sims = now.map { Mobile(linux, it, ::showMobile) }.onEach(Mobile::begin)
        showSignal()
    }

    private fun showMobile(m: Mobile) {
        if (m != mobile) return showSignal()
        val technology = when (m.generation) { "5G", "5G+" -> 0x8000; "4G" -> 0x4000; "3G" -> 0x20; "2G" -> 0x2; else -> 0 }
        bus.update(MODEM, "$MM.Modem", "SignalQuality" to listOf(m.quality, true), "AccessTechnologies" to technology)
        bus.update(MODEM, "$MM.Modem.Modem3gpp", "OperatorName" to m.operator, "OperatorCode" to m.operatorCode)
        showSignal()
    }

    /** The bars of every SIM; more words only while Ubuntu is online that way. */
    private fun showSignal() {
        val m = mobile
        val off = m == null || Settings.Global.getInt(context.contentResolver, Settings.Global.AIRPLANE_MODE_ON, 0) != 0
        linux.mapping.signal.value = if (off) Signal()
            else links[default]?.transport.let { by ->
                Signal(if (by == null || by == TRANSPORT_CELLULAR) m.generation else "", if (by == TRANSPORT_CELLULAR) m.words else "", sims.take(2).map { it.bars }, m.flow)
            }
    }

    private fun showAddresses(link: Link, p: LinkProperties) {
        fun data(v4: Boolean): Array<Pair<String, Any>> = arrayOf(
            "AddressData" to p.linkAddresses.filter { (it.address is Inet4Address) == v4 }
                .map { mapOf("address" to Variant("s", it.address.hostAddress!!.substringBefore('%')), "prefix" to Variant("u", it.prefixLength)) },
            "Gateway" to (p.routes.firstOrNull { it.isDefaultRoute && it.gateway?.isAnyLocalAddress == false && (it.gateway is Inet4Address) == v4 }
                ?.gateway?.hostAddress?.substringBefore('%') ?: ""),
            "NameserverData" to p.dnsServers.filter { (it is Inet4Address) == v4 }.map { mapOf("address" to Variant("s", it.hostAddress!!.substringBefore('%'))) },
            "Domains" to p.domains.orEmpty().split(',').filter { it.isNotEmpty() },
        )
        bus.update(link.ip4, "$NM.IP4Config", *data(true))
        bus.update(link.ip6, "$NM.IP6Config", *data(false))
        p.interfaceName?.let { bus.update(link.device, "$NM.Device", "Interface" to it, "IpInterface" to it) }
    }

    /** The overall answer to "am I online?" */
    private fun showState() {
        val link = links[default]
        val c = link?.caps
        val reach = when {
            link == null -> 1
            c?.hasCapability(NetworkCapabilities.NET_CAPABILITY_CAPTIVE_PORTAL) == true -> 2
            c?.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) == true -> 4
            else -> 3
        }
        for ((n, l) in links) bus.update(l.active, "$NM.Connection.Active", "Default" to (n == default), "Default6" to (n == default))
        val state = when { link != null -> if (reach == 4) 70 else 60; joining != null -> 40; links.isNotEmpty() -> 50; else -> 20 }
        val old = bus.get(ROOT, NM, "State")
        bus.update(ROOT, NM, "Devices" to devices(), "AllDevices" to devices(), "State" to state, "Connectivity" to reach,
            "ActiveConnections" to (links.values + listOfNotNull(joining)).map { it.active },
            "PrimaryConnection" to (link?.active ?: "/"), "PrimaryConnectionType" to (link?.let(::typeOf) ?: ""),
            "ActivatingConnection" to (joining?.active ?: "/"),
            "Metered" to if (c?.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED) == false) 1 else 2)
        bus.update("$ROOT/Settings", "$NM.Settings", "Connections" to (links.values + listOfNotNull(joining)).map { it.settings })
        showSignal()
        if (old != state) bus.emit(ROOT, NM, "StateChanged", "u", listOf(state))
    }

    private fun devices() = listOf(WIFI, WIRED, MOBILE).filter { bus.find(it) != null }

    // ---------------------------------------------------------------- Wi-Fi around us

    private fun showRadio() {
        val on = wifi.isWifiEnabled
        bus.update(ROOT, NM, "WirelessEnabled" to on)
        if (links.values.none { it.transport == TRANSPORT_WIFI } && joining == null) deviceState(WIFI, if (on) 30 else 20)
    }

    private fun mayScan() = linux.allowed(Manifest.permission.ACCESS_FINE_LOCATION)

    @Suppress("DEPRECATION") private fun scan() { if (mayScan()) wifi.startScan() }

    @SuppressLint("MissingPermission")
    private fun showAccessPoints() {
        val found = if (mayScan() && wifi.isWifiEnabled) wifi.scanResults.filter { !it.wifiSsid?.bytes.isNullOrEmpty() } else emptyList()
        for (r in found) accessPoint(r.BSSID, r.wifiSsid!!.bytes, strength(r.level), r.frequency, security(r), 0)
        for (id in accessPoints.keys - found.map { it.BSSID }.toSet() - setOfNotNull(bssid)) {
            val path = accessPoints.remove(id)!!
            bus.emit(WIFI, "$NM.Device.Wireless", "AccessPointRemoved", "o", listOf(path))
            bus.unexport(path)
        }
        bus.update(WIFI, "$NM.Device.Wireless", "AccessPoints" to accessPoints.values.toList(), "LastScan" to android.os.SystemClock.elapsedRealtime())
    }

    private fun ByteArray?.isNullOrEmpty() = this == null || isEmpty() || all { it == 0.toByte() }

    private fun accessPoint(id: String, ssid: ByteArray, strength: Int, frequency: Int, security: Int, rate: Int) {
        val path = accessPoints[id]
        if (path != null) {
            bus.update(path, "$NM.AccessPoint", "Strength" to strength, "Ssid" to ssid, "LastSeen" to (android.os.SystemClock.elapsedRealtime() / 1000).toInt())
            return
        }
        val fresh = "$ROOT/AccessPoint/${++numbers}"
        accessPoints[id] = fresh
        bus.export(fresh) {
            iface("$NM.AccessPoint") {
                prop("Flags", "u", if (security != 0) 1 else 0)
                prop("WpaFlags", "u", 0)
                prop("RsnFlags", "u", security)
                prop("Ssid", "ay", ssid)
                prop("Frequency", "u", frequency.coerceAtLeast(0))
                prop("HwAddress", "s", id.uppercase())
                prop("Mode", "u", 2)
                prop("MaxBitrate", "u", rate.coerceAtLeast(0) * 1000)
                prop("Bandwidth", "u", 0)
                prop("Strength", "y", strength)
                prop("LastSeen", "i", (android.os.SystemClock.elapsedRealtime() / 1000).toInt())
            }
        }
        bus.emit(WIFI, "$NM.Device.Wireless", "AccessPointAdded", "o", listOf(fresh))
    }

    private fun strength(dbm: Int) = ((dbm + 100) * 100 / 60).coerceIn(0, 100)

    /** NM_802_11_AP_SEC_*: CCMP for one and for all, and how the key is agreed on. */
    private fun security(r: ScanResult): Int {
        val c = r.capabilities
        val keys = (if ("PSK" in c) 0x100 else 0) or (if ("SAE" in c) 0x400 else 0) or (if ("EAP" in c) 0x200 else 0) or (if ("OWE" in c) 0x800 else 0)
        return if (keys == 0) 0 else keys or 0x88
    }
    private fun security(type: Int) = when (type) {
        WifiInfo.SECURITY_TYPE_OPEN, WifiInfo.SECURITY_TYPE_UNKNOWN -> 0
        WifiInfo.SECURITY_TYPE_SAE -> 0x488
        WifiInfo.SECURITY_TYPE_EAP, WifiInfo.SECURITY_TYPE_EAP_WPA3_ENTERPRISE -> 0x288
        WifiInfo.SECURITY_TYPE_OWE -> 0x888
        else -> 0x188
    }

    // ---------------------------------------------------------------- what GNOME asks for

    private fun panel() = linux.show(Intent(Settings.Panel.ACTION_WIFI))
    /** The one with mobile data in it. */
    private fun internet() = linux.show(Intent(Settings.Panel.ACTION_INTERNET_CONNECTIVITY))

    /** The user picked a network: Android has to do it, and its panel says so. */
    private fun join(ap: String): Link {
        val ssid = bus.get(ap, "$NM.AccessPoint", "Ssid") as? ByteArray
        panel()
        val link = Link(TRANSPORT_WIFI, WIFI, ++numbers).apply { name = ssid?.decodeToString() ?: "Wi-Fi" }
        linux.handler.post {
            joining?.let(::dropJoining)
            joining = link
            exportLink(link, ACTIVATING, ap)
            showState()
            linux.handler.postDelayed({ if (joining === link) { dropJoining(link); restoreWifi() } }, 45_000)
        }
        return link
    }

    private fun dropJoining(link: Link) {
        joining = null
        unexportLink(link)
        showState()
    }

    private fun restoreWifi() {
        links.values.firstOrNull { it.transport == TRANSPORT_WIFI }?.let {
            bus.update(WIFI, "$NM.Device", "ActiveConnection" to it.active)
            deviceState(WIFI, ACTIVATED)
        } ?: showRadio()
    }

    private fun Interface.manager() {
        prop("Devices", "ao", emptyList<String>())
        prop("AllDevices", "ao", emptyList<String>())
        prop("Checkpoints", "ao", emptyList<String>())
        prop("NetworkingEnabled", "b", true)
        prop("WirelessEnabled", "b", wifi.isWifiEnabled) { panel() }
        prop("WirelessHardwareEnabled", "b", true)
        prop("WwanEnabled", "b", true) {}
        prop("WwanHardwareEnabled", "b", true)
        prop("WimaxEnabled", "b", false) {}
        prop("WimaxHardwareEnabled", "b", false)
        prop("RadioFlags", "u", 1)
        prop("ActiveConnections", "ao", emptyList<String>())
        prop("PrimaryConnection", "o", "/")
        prop("PrimaryConnectionType", "s", "")
        prop("Metered", "u", 0)
        prop("ActivatingConnection", "o", "/")
        prop("Startup", "b", false)
        prop("Version", "s", "1.58.1")
        prop("VersionInfo", "au", listOf(0x013a01))
        prop("Capabilities", "au", emptyList<Int>())
        prop("State", "u", 20)
        prop("Connectivity", "u", 1)
        prop("ConnectivityCheckAvailable", "b", true)
        prop("ConnectivityCheckEnabled", "b", true) {}
        prop("ConnectivityCheckUri", "s", "http://connectivity-check.ubuntu.com./")
        prop("GlobalDnsConfiguration", "a{sv}", emptyMap<String, Variant>()) {}
        method("GetDevices", output = "ao") { listOf(devices()) }
        method("GetAllDevices", output = "ao") { listOf(devices()) }
        method("GetDeviceByIpIface", "s", "o") { c ->
            listOf(devices().firstOrNull { bus.get(it, "$NM.Device", "Interface") == c.args[0] } ?: throw DBusError("$NM.UnknownDevice", "No device ${c.args[0]}"))
        }
        method("ActivateConnection", "ooo", "o") { listOf(join(it.arg(2)).active) }
        method("AddAndActivateConnection", "a{sa{sv}}oo", "oo") { c -> join(c.arg(2)).let { listOf(it.settings, it.active) } }
        method("AddAndActivateConnection2", "a{sa{sv}}ooa{sv}", "ooa{sv}") { c -> join(c.arg(2)).let { listOf(it.settings, it.active, emptyMap<String, Variant>()) } }
        method("DeactivateConnection", "o") { c -> if (bus.get(c.arg(0), "$NM.Connection.Active", "Type") == "gsm") internet() else panel(); emptyList() }
        method("Sleep", "b") { emptyList() }
        method("Enable", "b") { emptyList() }
        method("Reload", "u") { emptyList() }
        method("GetPermissions", output = "a{ss}") {
            listOf(listOf("enable-disable-network", "enable-disable-wifi", "enable-disable-wwan", "network-control", "wifi.scan", "wifi.share.open",
                "wifi.share.protected", "settings.modify.own", "settings.modify.system", "settings.modify.hostname", "settings.modify.global-dns", "reload",
                "enable-disable-connectivity-check", "enable-disable-statistics").associate { "$NM.$it" to "yes" })
        }
        method("CheckConnectivity", output = "u") { listOf(bus.get(ROOT, NM, "Connectivity")!!) }
        method("state", output = "u") { listOf(bus.get(ROOT, NM, "State")!!) }
        method("GetLogging", output = "ss") { listOf("INFO", "") }
        method("SetLogging", "ss") { emptyList() }
        signal("CheckPermissions"); signal("StateChanged", "u"); signal("DeviceAdded", "o"); signal("DeviceRemoved", "o")
    }

    private fun Interface.settings() {
        prop("Connections", "ao", emptyList<String>())
        prop("Hostname", "s", linux.hostName)
        prop("CanModify", "b", true)
        prop("VersionId", "t", 1)
        method("ListConnections", output = "ao") { listOf(bus.get("$ROOT/Settings", "$NM.Settings", "Connections")!!) }
        method("GetConnectionByUuid", "s", "o") { throw DBusError("$NM.Settings.InvalidConnection", "No such connection") }
        // A network typed in by hand: Android keeps the list of networks, so it goes there.
        for ((name, input, output) in listOf(Triple("AddConnection", "a{sa{sv}}", "o"), Triple("AddConnectionUnsaved", "a{sa{sv}}", "o"))) {
            method(name, input, output) { panel(); throw DBusError("$NM.Settings.NotSupported", "Android keeps the list of networks") }
        }
        method("AddConnection2", "a{sa{sv}}ua{sv}", "oa{sv}") { panel(); throw DBusError("$NM.Settings.NotSupported", "Android keeps the list of networks") }
        method("LoadConnections", "as", "bas") { listOf(true, emptyList<String>()) }
        method("ReloadConnections", output = "b") { listOf(true) }
        method("SaveHostname", "s") { emptyList() }
        signal("NewConnection", "o"); signal("ConnectionRemoved", "o")
    }

    // ---------------------------------------------------------------- objects

    private fun typeOf(l: Link) = when (l.transport) { TRANSPORT_WIFI -> "802-11-wireless"; TRANSPORT_CELLULAR -> "gsm"; else -> "802-3-ethernet" }
    private fun uuidOf(l: Link) = UUID.nameUUIDFromBytes("${typeOf(l)}/${l.name}".toByteArray()).toString()

    private fun device(path: String, type: Int, name: String) {
        if (bus.find(path) != null) return
        bus.export(path) {
            iface("$NM.Device") {
                prop("Udi", "s", if (type == 8) MODEM else "/sys/devices/virtual/net/$name")
                prop("Path", "s", "")
                prop("Interface", "s", name)
                prop("IpInterface", "s", name)
                prop("Driver", "s", "android")
                prop("DriverVersion", "s", "")
                prop("FirmwareVersion", "s", "")
                prop("Capabilities", "u", 3)
                prop("Ip4Address", "u", 0)
                prop("State", "u", 30)
                prop("StateReason", "(uu)", listOf(30, 0))
                for (p in listOf("ActiveConnection", "Ip4Config", "Dhcp4Config", "Ip6Config", "Dhcp6Config")) prop(p, "o", "/")
                prop("Managed", "b", true) {}
                prop("Autoconnect", "b", true) {}
                prop("FirmwareMissing", "b", false)
                prop("NmPluginMissing", "b", false)
                prop("DeviceType", "u", type)
                prop("AvailableConnections", "ao", emptyList<String>())
                prop("PhysicalPortId", "s", "")
                prop("Mtu", "u", 1500)
                prop("Metered", "u", 0)
                prop("LldpNeighbors", "aa{sv}", emptyList<Any>())
                prop("Real", "b", true)
                prop("Ip4Connectivity", "u", 0)
                prop("Ip6Connectivity", "u", 0)
                prop("InterfaceFlags", "u", 0x10003)
                prop("HwAddress", "s", "02:00:00:00:00:00")
                prop("Ports", "ao", emptyList<String>())
                method("Disconnect") { if (type == 8) internet() else panel(); emptyList() }
                method("Delete") { throw DBusError.notSupported("a real device") }
                method("Reapply", "a{sa{sv}}tu") { emptyList() }
                signal("StateChanged", "uuu")
            }
            iface("$NM.Device.Statistics") {
                prop("RefreshRateMs", "u", 0) { watchTraffic((it as Long).toInt()) }
                prop("TxBytes", "t", 0)
                prop("RxBytes", "t", 0)
            }
            if (type == 2) iface("$NM.Device.Wireless") {
                prop("HwAddress", "s", "02:00:00:00:00:00")
                prop("PermHwAddress", "s", "02:00:00:00:00:00")
                prop("Mode", "u", 2)
                prop("Bitrate", "u", 0)
                prop("AccessPoints", "ao", emptyList<String>())
                prop("ActiveAccessPoint", "o", "/")
                prop("WirelessCapabilities", "u", 0x2f3f)       // WPA2/3 with CCMP, 2.4, 5 and 6 GHz
                prop("LastScan", "x", -1)
                method("GetAccessPoints", output = "ao") { listOf(bus.get(WIFI, name, "AccessPoints")!!) }
                method("GetAllAccessPoints", output = "ao") { listOf(bus.get(WIFI, name, "AccessPoints")!!) }
                method("RequestScan", "a{sv}") {
                    // Android counts "which networks are around" as a location.
                    linux.ask(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION)
                    scan()
                    emptyList()
                }
                signal("AccessPointAdded", "o"); signal("AccessPointRemoved", "o")
            } else if (type == 8) iface("$NM.Device.Modem") {
                for (p in listOf("ModemCapabilities", "CurrentCapabilities")) prop(p, "u", 0x4c)        // GSM/UMTS, LTE, 5G NR
                for (p in listOf("DeviceId", "OperatorCode", "Apn")) prop(p, "s", "")
            } else iface("$NM.Device.Wired") {
                prop("HwAddress", "s", "02:00:00:00:00:00")
                prop("PermHwAddress", "s", "02:00:00:00:00:00")
                prop("Speed", "u", 1000)
                prop("S390Subchannels", "as", emptyList<String>())
                prop("Carrier", "b", true)
            }
        }
        bus.emit(ROOT, NM, "DeviceAdded", "o", listOf(path))
        bus.update(ROOT, NM, "Devices" to devices(), "AllDevices" to devices())
    }

    /**
     * org.freedesktop.ModemManager1, as much of it as GNOME's bars read. It is not in a list of modems, so that Settings does not offer
     * to unlock a SIM card or to choose an operator: that is Android's.
     */
    private fun BusObject.modem() {
        iface("$MM.Modem") {
            prop("SignalQuality", "(ub)", listOf(0, false))
            prop("AccessTechnologies", "u", 0)
            prop("State", "i", 11)      // connected
            for (p in listOf("Manufacturer", "Model", "Revision", "EquipmentIdentifier", "DeviceIdentifier", "Device", "PrimaryPort")) prop(p, "s", "")
        }
        iface("$MM.Modem.Modem3gpp") {
            prop("OperatorName", "s", "")
            prop("OperatorCode", "s", "")
            prop("RegistrationState", "u", 1)
        }
        iface("$MM.Modem.ModemCdma") { prop("Sid", "u", 0); prop("Nid", "u", 0) }
    }

    private var trafficMs = 0
    private fun watchTraffic(ms: Int) {
        val idle = trafficMs == 0
        trafficMs = ms
        for (d in devices()) bus.update(d, "$NM.Device.Statistics", "RefreshRateMs" to ms)
        if (idle && ms > 0) linux.handler.post(traffic)
    }
    private val traffic: Runnable = object : Runnable {
        override fun run() {
            for (d in devices()) {
                val name = bus.get(d, "$NM.Device", "Interface") as String
                bus.update(d, "$NM.Device.Statistics", "RxBytes" to TrafficStats.getRxBytes(name).coerceAtLeast(0), "TxBytes" to TrafficStats.getTxBytes(name).coerceAtLeast(0))
            }
            if (trafficMs > 0) linux.handler.postDelayed(this, trafficMs.coerceAtLeast(500).toLong())
        }
    }

    private fun deviceState(path: String, state: Int) {
        val old = (bus.get(path, "$NM.Device", "State") as? Number)?.toInt() ?: return
        if (old == state) return
        bus.update(path, "$NM.Device", "State" to state, "StateReason" to listOf(state, 0))
        bus.emit(path, "$NM.Device", "StateChanged", "uuu", listOf(state, old, 0))
    }

    private fun exportLink(l: Link, state: Int, ap: String = "/") {
        val ip: (Boolean) -> BusObject.() -> Unit = { v4 -> {
            iface(if (v4) "$NM.IP4Config" else "$NM.IP6Config") {
                prop("AddressData", "aa{sv}", emptyList<Any>())
                prop("Gateway", "s", "")
                prop("RouteData", "aa{sv}", emptyList<Any>())
                prop("NameserverData", "aa{sv}", emptyList<Any>())
                for (p in listOf("Domains", "Searches", "DnsOptions")) prop(p, "as", emptyList<String>())
                prop("DnsPriority", "i", 100)
            }
        } }
        bus.export(l.ip4, ip(true))
        bus.export(l.ip6, ip(false))
        bus.export(l.settings) {
            iface("$NM.Settings.Connection") {
                prop("Unsaved", "b", false)
                prop("Flags", "u", 0)
                prop("Filename", "s", "")
                method("GetSettings", output = "a{sa{sv}}") { listOf(settingsOf(l)) }
                method("GetSecrets", "s", "a{sa{sv}}") { listOf(emptyMap<String, Any>()) }
                method("ClearSecrets") { emptyList() }
                method("Save") { emptyList() }
                method("Update", "a{sa{sv}}") { panel(); emptyList() }
                method("UpdateUnsaved", "a{sa{sv}}") { panel(); emptyList() }
                method("Update2", "a{sa{sv}}ua{sv}", "a{sv}") { panel(); listOf(emptyMap<String, Any>()) }
                method("Delete") { panel(); emptyList() }
                signal("Updated"); signal("Removed")
            }
        }
        bus.emit("$ROOT/Settings", "$NM.Settings", "NewConnection", "o", listOf(l.settings))
        bus.export(l.active) {
            iface("$NM.Connection.Active") {
                prop("Connection", "o", l.settings)
                prop("SpecificObject", "o", ap)
                prop("Id", "s", l.name)
                prop("Uuid", "s", uuidOf(l))
                prop("Type", "s", typeOf(l))
                prop("Devices", "ao", listOf(l.device))
                prop("State", "u", if (state == ACTIVATED) 2 else 1)
                prop("StateFlags", "u", if (state == ACTIVATED) 0xc else 0)
                prop("Default", "b", false)
                prop("Default6", "b", false)
                prop("Ip4Config", "o", l.ip4)
                prop("Ip6Config", "o", l.ip6)
                prop("Dhcp4Config", "o", "/")
                prop("Dhcp6Config", "o", "/")
                prop("Vpn", "b", false)
                prop("Controller", "o", "/")
                prop("Master", "o", "/")
                signal("StateChanged", "uu")
            }
        }
        bus.update(l.device, "$NM.Device", "ActiveConnection" to l.active, "Ip4Config" to l.ip4, "Ip6Config" to l.ip6, "AvailableConnections" to listOf(l.settings))
        deviceState(l.device, state)
    }

    private fun unexportLink(l: Link) {
        bus.update(l.active, "$NM.Connection.Active", "State" to 4)
        bus.emit(l.active, "$NM.Connection.Active", "StateChanged", "uu", listOf(4, 2))
        if (bus.get(l.device, "$NM.Device", "ActiveConnection") == l.active) {
            bus.update(l.device, "$NM.Device", "ActiveConnection" to "/", "Ip4Config" to "/", "Ip6Config" to "/", "AvailableConnections" to emptyList<String>())
            deviceState(l.device, 30)
        }
        bus.emit(l.settings, "$NM.Settings.Connection", "Removed")
        bus.emit("$ROOT/Settings", "$NM.Settings", "ConnectionRemoved", "o", listOf(l.settings))
        for (p in listOf(l.active, l.settings, l.ip4, l.ip6)) bus.unexport(p)
    }

    private fun settingsOf(l: Link): Map<String, Map<String, Variant>> = buildMap {
        put("connection", mapOf("id" to Variant("s", l.name.ifEmpty { "Network" }), "uuid" to Variant("s", uuidOf(l)), "type" to Variant("s", typeOf(l)),
            "timestamp" to Variant("t", l.since)))
        if (l.transport == TRANSPORT_WIFI) {
            put("802-11-wireless", mapOf("ssid" to Variant("ay", l.name.ifEmpty { "Wi-Fi" }.toByteArray()), "mode" to Variant("s", "infrastructure")))
            val keys = bssid?.let { accessPoints[it] }?.let { bus.get(it, "$NM.AccessPoint", "RsnFlags") as? Number }?.toInt() ?: 0
            if (keys != 0) put("802-11-wireless-security", mapOf("key-mgmt" to Variant("s",
                when { keys and 0x100 != 0 -> "wpa-psk"; keys and 0x400 != 0 -> "sae"; keys and 0x800 != 0 -> "owe"; else -> "wpa-eap" })))
        } else put(typeOf(l), emptyMap())
        for (ip in listOf("ipv4", "ipv6")) put(ip, mapOf("method" to Variant("s", "auto")))
    }

    private companion object {
        const val NM = "org.freedesktop.NetworkManager"
        const val ROOT = "/org/freedesktop/NetworkManager"
        const val MM = "org.freedesktop.ModemManager1"
        const val MODEM = "/org/freedesktop/ModemManager1/Modem/0"
        const val WIFI = "$ROOT/Devices/1"
        const val WIRED = "$ROOT/Devices/2"
        const val SIM_STATE = "android.intent.action.SIM_STATE_CHANGED"
        const val MOBILE = "$ROOT/Devices/3"
        const val UNNAMED = "02:00:00:00:00:01"     // the access point we are on, when Android does not say which
        const val ACTIVATING = 50
        const val ACTIVATED = 100
    }
}
