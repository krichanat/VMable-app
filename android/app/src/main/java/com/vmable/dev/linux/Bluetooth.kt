package com.vmable.dev.linux

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothClass
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.provider.Settings
import kotlinx.coroutines.flow.MutableStateFlow

/**
 * org.bluez, normally bluetoothd: Android's Bluetooth in GNOME. Turning it on and off, searching and
 * pairing work from GNOME (Android asks for confirmation); connecting is Android's to do, which it
 * mostly does by itself, so that opens its Bluetooth settings. Sound, keyboards and mice need
 * nothing more: Android plays and reads them, and the app passes them on.
 *
 * Also org.gnome.SettingsDaemon.Rfkill, the switch behind GNOME's Bluetooth and airplane buttons.
 */
@SuppressLint("MissingPermission")       // allowed() is asked first
class Bluetooth(private val linux: LinuxSession) : Service {
    private val context = linux.context
    private val adapter: BluetoothAdapter? = context.getSystemService(BluetoothManager::class.java)?.adapter
    private lateinit var system: Bus
    private lateinit var session: Bus
    private val connected = HashSet<String>()       // addresses

    /** @param kind as UPower counts them  @param percent of the battery */
    data class Accessory(val address: String, val name: String, val kind: Int, val percent: Int)
    private val levels = HashMap<String, Accessory>()
    /** What is connected and tells Android about its battery: headphones, speakers, keyboards, pens and so on. */
    val batteries = MutableStateFlow<List<Accessory>>(emptyList())

    override fun start(system: Bus, session: Bus) {
        this.system = system
        this.session = session
        val here = adapter != null && context.packageManager.hasSystemFeature(PackageManager.FEATURE_BLUETOOTH)
        session.export(RFKILL_PATH) {
            iface(RFKILL) {
                prop("AirplaneMode", "b", airplane()) { linux.show(Intent(Settings.ACTION_AIRPLANE_MODE_SETTINGS)) }
                prop("HasAirplaneMode", "b", true)
                prop("HardwareAirplaneMode", "b", false)
                prop("ShouldShowAirplaneMode", "b", true)
                prop("BluetoothAirplaneMode", "b", adapter?.isEnabled != true) { power(!(it as Boolean)) }
                prop("BluetoothHasAirplaneMode", "b", here)
                prop("BluetoothHardwareAirplaneMode", "b", false)
                prop("WwanAirplaneMode", "b", false) {}
                prop("WwanHasAirplaneMode", "b", false)
                prop("WwanHardwareAirplaneMode", "b", false)
            }
        }
        session.own(RFKILL)
        context.registerReceiver(receiver, IntentFilter(Intent.ACTION_AIRPLANE_MODE_CHANGED).apply {
            for (a in listOf(BluetoothAdapter.ACTION_STATE_CHANGED, BluetoothAdapter.ACTION_LOCAL_NAME_CHANGED, BluetoothAdapter.ACTION_SCAN_MODE_CHANGED,
                BluetoothAdapter.ACTION_DISCOVERY_STARTED, BluetoothAdapter.ACTION_DISCOVERY_FINISHED, BluetoothDevice.ACTION_FOUND,
                BluetoothDevice.ACTION_BOND_STATE_CHANGED, BluetoothDevice.ACTION_ACL_CONNECTED, BluetoothDevice.ACTION_ACL_DISCONNECTED,
                BluetoothDevice.ACTION_NAME_CHANGED, BluetoothDevice.ACTION_ALIAS_CHANGED, BluetoothDevice.ACTION_UUID, BATTERY_CHANGED)) addAction(a)
        }, null, linux.handler)
        if (!here) return

        system.manage("/", "/org/bluez")
        system.export("/org/bluez") {
            iface("org.bluez.AgentManager1") {
                method("RegisterAgent", "os") { emptyList() }       // Android shows the pairing codes
                method("UnregisterAgent", "o") { emptyList() }
                method("RequestDefaultAgent", "o") { emptyList() }
            }
            iface("org.bluez.ProfileManager1") {
                method("RegisterProfile", "osa{sv}") { emptyList() }
                method("UnregisterProfile", "o") { emptyList() }
            }
        }
        system.export(HCI) { iface(ADAPTER) { adapter() } }
        linux.handler.post(::refresh)
        system.own("org.bluez")
    }

    override fun stop() = context.unregisterReceiver(receiver)

    private fun allowed(p: String = Manifest.permission.BLUETOOTH_CONNECT) = linux.allowed(p)
    private fun ask() = linux.ask(Manifest.permission.BLUETOOTH_CONNECT, Manifest.permission.BLUETOOTH_SCAN)
    private fun airplane() = Settings.Global.getInt(context.contentResolver, Settings.Global.AIRPLANE_MODE_ON, 0) != 0

    /** The user answered Android's permission question. */
    fun permissionsChanged() { linux.handler.post(::refresh) }

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(c: Context, i: Intent) {
            if (i.action == Intent.ACTION_AIRPLANE_MODE_CHANGED) return session.update(RFKILL_PATH, RFKILL, "AirplaneMode" to airplane())
            val d = i.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE, BluetoothDevice::class.java) ?: return refresh()
            when (i.action) {
                BluetoothDevice.ACTION_ACL_CONNECTED -> connected += d.address
                BluetoothDevice.ACTION_ACL_DISCONNECTED -> { connected -= d.address; level(d, -1) }
                BluetoothDevice.ACTION_FOUND -> return show(d, rssi = i.getShortExtra(BluetoothDevice.EXTRA_RSSI, 0).toInt())
                BATTERY_CHANGED -> return battery(d, i.getIntExtra("android.bluetooth.device.extra.BATTERY_LEVEL", -1))
                BluetoothDevice.ACTION_BOND_STATE_CHANGED ->
                    if (i.getIntExtra(BluetoothDevice.EXTRA_BOND_STATE, 0) == BluetoothDevice.BOND_NONE &&
                        i.getIntExtra(BluetoothDevice.EXTRA_PREVIOUS_BOND_STATE, 0) == BluetoothDevice.BOND_BONDED) return system.unexport(path(d))
            }
            show(d)
        }
    }

    private fun refresh() {
        val a = adapter ?: return
        val on = a.isEnabled
        session.update(RFKILL_PATH, RFKILL, "BluetoothAirplaneMode" to !on)
        system.update(HCI, ADAPTER, "Powered" to on, "PowerState" to if (on) "on" else "off")
        if (!on) { connected.clear(); levels.clear(); batteries.value = emptyList() }
        if (!allowed()) return
        val name = a.name ?: linux.hostName
        system.update(HCI, ADAPTER, "Name" to name, "Alias" to name)
        if (allowed(Manifest.permission.BLUETOOTH_SCAN))
            system.update(HCI, ADAPTER, "Discovering" to (on && a.isDiscovering), "Discoverable" to (a.scanMode == BluetoothAdapter.SCAN_MODE_CONNECTABLE_DISCOVERABLE))
        val bonded = if (on) a.bondedDevices.orEmpty() else emptySet()
        for (d in bonded) {
            // Hidden from apps in the SDK; without it devices show as connected from their next connection on.
            if (runCatching { BluetoothDevice::class.java.getMethod("isConnected").invoke(d) == true }.getOrDefault(false)) connected += d.address
            show(d)
            battery(d, level(d))
        }
    }

    /** Hidden from apps in the SDK as well; without it the first word comes when the level changes. */
    private fun level(d: BluetoothDevice) = runCatching { BluetoothDevice::class.java.getMethod("getBatteryLevel").invoke(d) as Int }.getOrDefault(-1)

    /** Now and then, for what Android did not announce. */
    fun lookAgain() { linux.handler.post { if (allowed() && adapter?.isEnabled == true) for (d in adapter.bondedDevices.orEmpty()) if (d.address in connected) battery(d, level(d)) } }

    private fun level(d: BluetoothDevice, percent: Int) {
        if (percent in 0..100 && d.address in connected) levels[d.address] = Accessory(d.address, d.alias ?: d.name ?: return, kind(d), percent)
        else levels -= d.address
        batteries.value = levels.values.sortedBy { it.name }
    }

    private fun isPen(d: BluetoothDevice) = PEN.containsMatchIn(d.alias ?: d.name ?: "")

    private fun kind(d: BluetoothDevice): Int {
        val c = d.bluetoothClass
        if (isPen(d)) return 13
        return when (c?.majorDeviceClass) {
            BluetoothClass.Device.Major.AUDIO_VIDEO -> when (c.deviceClass) {
                BluetoothClass.Device.AUDIO_VIDEO_HEADPHONES -> 19
                BluetoothClass.Device.AUDIO_VIDEO_WEARABLE_HEADSET, BluetoothClass.Device.AUDIO_VIDEO_HANDSFREE -> 17
                else -> 18
            }
            BluetoothClass.Device.Major.PERIPHERAL -> when (c.deviceClass and 0xc0) { 0x40, 0xc0 -> 6; 0x80 -> 5; else -> 12 }
            BluetoothClass.Device.Major.PHONE -> 8
            BluetoothClass.Device.Major.COMPUTER -> 11
            BluetoothClass.Device.Major.WEARABLE -> 26
            else -> 28
        }
    }

    private fun path(d: BluetoothDevice) = "$HCI/dev_" + d.address.replace(':', '_')

    private fun show(d: BluetoothDevice, rssi: Int? = null) {
        if (!allowed()) return
        val path = path(d)
        val name = d.alias ?: d.name ?: return          // GNOME lists only devices that have a name
        val paired = d.bondState == BluetoothDevice.BOND_BONDED
        val uuids = d.uuids.orEmpty().map { it.toString() }
        val c = d.bluetoothClass
        if (system.find(path) == null) system.export(path) {
            iface(DEVICE) {
                prop("Address", "s", d.address)
                prop("AddressType", "s", if (d.type == BluetoothDevice.DEVICE_TYPE_LE) "random" else "public")
                prop("Name", "s", d.name ?: name)
                prop("Alias", "s", name) { linux.show(Intent(Settings.ACTION_BLUETOOTH_SETTINGS)) }
                prop("Icon", "s", if (isPen(d)) "input-tablet" else icon(c))
                prop("Class", "u", classOf(c))
                prop("UUIDs", "as", uuids)
                prop("Paired", "b", paired)
                prop("Bonded", "b", paired)
                prop("Connected", "b", d.address in connected)
                prop("Trusted", "b", paired) {}
                prop("Blocked", "b", false) {}
                prop("Adapter", "o", HCI)
                prop("LegacyPairing", "b", false)
                prop("ServicesResolved", "b", uuids.isNotEmpty())
                if (rssi != null) prop("RSSI", "n", rssi)
                method("Connect") { if (d.address !in connected) settings(); emptyList() }
                method("ConnectProfile", "s") { settings(); emptyList() }
                method("Disconnect") { settings(); emptyList() }
                method("DisconnectProfile", "s") { settings(); emptyList() }
                method("Pair") {
                    if (d.bondState != BluetoothDevice.BOND_BONDED && !d.createBond()) throw DBusError("org.bluez.Error.Failed", "Android did not start pairing")
                    emptyList()
                }
                method("CancelPairing") { emptyList() }
            }
        } else system.update(path, DEVICE, "Alias" to name, "Paired" to paired, "Bonded" to paired, "Trusted" to paired,
            "Connected" to (d.address in connected), "UUIDs" to uuids, "Icon" to if (isPen(d)) "input-tablet" else icon(c), "Class" to classOf(c), *(rssi?.let { arrayOf("RSSI" to it) } ?: emptyArray()))
    }

    private fun battery(d: BluetoothDevice, percent: Int) {
        level(d, percent)
        val o = system.find(path(d)) ?: return
        if (percent !in 0..100) return
        if (BATTERY !in o.interfaces) {
            o.iface(BATTERY) { prop("Percentage", "y", percent); prop("Source", "s", "Android") }
            system.export(o)            // announces the new interface
        } else system.update(o.path, BATTERY, "Percentage" to percent)
    }

    private fun settings() = linux.show(Intent(Settings.ACTION_BLUETOOTH_SETTINGS))

    private fun power(on: Boolean) {
        if (adapter == null || adapter.isEnabled == on) return
        if (!allowed()) return ask()
        // Android asks the user; the second action is the documented first one's undocumented twin.
        val i = Intent(if (on) BluetoothAdapter.ACTION_REQUEST_ENABLE else "android.bluetooth.adapter.action.REQUEST_DISABLE")
        if (i.resolveActivity(context.packageManager) != null) linux.show(i) else settings()
    }

    private fun Interface.adapter() {
        prop("Address", "s", "02:00:00:00:00:00")
        prop("AddressType", "s", "public")
        prop("Name", "s", linux.hostName)
        prop("Alias", "s", linux.hostName) { v -> if (allowed()) adapter?.name = v as String }
        prop("Class", "u", 0x1c011c)
        prop("Powered", "b", adapter?.isEnabled == true) { power(it as Boolean) }
        prop("PowerState", "s", if (adapter?.isEnabled == true) "on" else "off")
        prop("Connectable", "b", true) {}
        prop("Discoverable", "b", false) {
            if (it as Boolean && allowed(Manifest.permission.BLUETOOTH_SCAN)) linux.show(Intent(BluetoothAdapter.ACTION_REQUEST_DISCOVERABLE))
        }
        prop("DiscoverableTimeout", "u", 120) {}
        prop("Pairable", "b", true) {}
        prop("PairableTimeout", "u", 0) {}
        prop("Discovering", "b", false)
        prop("UUIDs", "as", emptyList<String>())
        prop("Modalias", "s", "usb:v1D6Bp0246d0557")
        prop("Roles", "as", listOf("central", "peripheral"))
        method("StartDiscovery") {
            ask()
            if (!allowed(Manifest.permission.BLUETOOTH_SCAN) || adapter?.startDiscovery() != true) throw DBusError("org.bluez.Error.Failed", "Not allowed by Android")
            emptyList()
        }
        method("StopDiscovery") { if (allowed(Manifest.permission.BLUETOOTH_SCAN)) adapter?.cancelDiscovery(); emptyList() }
        method("SetDiscoveryFilter", "a{sv}") { emptyList() }
        method("GetDiscoveryFilters", output = "as") { listOf(emptyList<String>()) }
        method("RemoveDevice", "o") { c ->
            val address = c.arg<String>(0).substringAfter("/dev_").replace('_', ':')
            val d = adapter?.getRemoteDevice(address) ?: throw DBusError("org.bluez.Error.DoesNotExist", address)
            // Hidden from apps as well; Android's own list is the way out.
            if (runCatching { BluetoothDevice::class.java.getMethod("removeBond").invoke(d) == true }.getOrDefault(false).not()) settings()
            emptyList()
        }
    }

    private fun classOf(c: BluetoothClass?) = c?.let { it.majorDeviceClass or (it.deviceClass and 0xfc) } ?: 0

    private fun icon(c: BluetoothClass?) = when (c?.majorDeviceClass) {
        BluetoothClass.Device.Major.COMPUTER -> "computer"
        BluetoothClass.Device.Major.PHONE -> "phone"
        BluetoothClass.Device.Major.AUDIO_VIDEO -> when (c.deviceClass) {
            BluetoothClass.Device.AUDIO_VIDEO_HEADPHONES -> "audio-headphones"
            BluetoothClass.Device.AUDIO_VIDEO_WEARABLE_HEADSET, BluetoothClass.Device.AUDIO_VIDEO_HANDSFREE -> "audio-headset"
            else -> "audio-speakers"
        }
        BluetoothClass.Device.Major.PERIPHERAL -> when (c.deviceClass and 0xc0) { 0x40 -> "input-keyboard"; 0x80 -> "input-mouse"; 0xc0 -> "input-keyboard"; else -> "input-gaming" }
        BluetoothClass.Device.Major.IMAGING -> "printer"
        BluetoothClass.Device.Major.WEARABLE -> "watch"
        else -> "bluetooth"
    }

    private companion object {
        const val HCI = "/org/bluez/hci0"
        const val ADAPTER = "org.bluez.Adapter1"
        const val DEVICE = "org.bluez.Device1"
        const val BATTERY = "org.bluez.Battery1"
        const val RFKILL = "org.gnome.SettingsDaemon.Rfkill"
        const val RFKILL_PATH = "/org/gnome/SettingsDaemon/Rfkill"
        /** A pen says of itself that it is a game controller, or a keyboard. */
        val PEN = Regex("pencil|stylus|\\bpen\\b", RegexOption.IGNORE_CASE)
        const val BATTERY_CHANGED = "android.bluetooth.device.action.BATTERY_LEVEL_CHANGED"
    }
}
