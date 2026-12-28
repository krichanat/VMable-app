package com.vmable.dev.linux

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.input.InputManager
import android.os.BatteryManager
import android.os.PowerManager
import android.view.InputDevice
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

/** org.freedesktop.UPower, normally upowerd: the battery of the device, and of its pen, keyboard, headphones and what else is connected. */
class Battery(private val linux: LinuxSession, private val bluetooth: Bluetooth) : Service {
    private val context = linux.context
    private val battery = context.getSystemService(BatteryManager::class.java)
    private val power = context.getSystemService(PowerManager::class.java)
    private val input = context.getSystemService(InputManager::class.java)
    private lateinit var bus: Bus
    private val accessories = HashSet<String>()

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(c: Context, i: Intent) { update(i); bluetooth.lookAgain(); accessories() }
    }
    private val devices = object : InputManager.InputDeviceListener {
        override fun onInputDeviceAdded(id: Int) = accessories()
        override fun onInputDeviceRemoved(id: Int) = accessories()
        override fun onInputDeviceChanged(id: Int) = accessories()
    }

    override fun start(system: Bus, session: Bus) {
        bus = system
        system.export(PATH) {
            iface("org.freedesktop.UPower") {
                prop("DaemonVersion", "s", "1.91.3")
                prop("OnBattery", "b", true)
                prop("LidIsClosed", "b", false)
                prop("LidIsPresent", "b", false)
                method("EnumerateDevices", output = "ao") { listOf(listOf(BATTERY, MAINS) + synchronized(accessories) { accessories.toList() }) }
                method("GetDisplayDevice", output = "o") { listOf(DISPLAY) }
                method("GetCriticalAction", output = "s") { listOf("PowerOff") }
                signal("DeviceAdded", "o"); signal("DeviceRemoved", "o")
            }
        }
        device(BATTERY, "battery", kind = 2, supply = true)
        device(DISPLAY, "", kind = 2, supply = true)
        device(MAINS, "ac", kind = 1, supply = true)
        context.registerReceiver(receiver, IntentFilter(Intent.ACTION_BATTERY_CHANGED))?.let(::update)
        input.registerInputDeviceListener(devices, linux.handler)
        accessories()
        listener = CoroutineScope(Dispatchers.IO).launch { bluetooth.batteries.collect { accessories() } }
        system.own("org.freedesktop.UPower")
    }

    private var listener: Job? = null

    override fun stop() {
        listener?.cancel()
        context.unregisterReceiver(receiver)
        input.unregisterInputDeviceListener(devices)
    }

    private fun device(path: String, native: String, kind: Int, supply: Boolean, model: String = "") = bus.export(path) {
        iface(DEVICE) {
            prop("NativePath", "s", native)
            prop("Vendor", "s", if (native == "battery") android.os.Build.MANUFACTURER else "")
            prop("Model", "s", model.ifEmpty { if (native == "battery") android.os.Build.MODEL else "" })
            prop("Serial", "s", "")
            prop("UpdateTime", "t", System.currentTimeMillis() / 1000)
            prop("Type", "u", kind)
            prop("PowerSupply", "b", supply)
            prop("HasHistory", "b", false)
            prop("HasStatistics", "b", false)
            prop("Online", "b", false)
            for (p in listOf("Energy", "EnergyEmpty", "EnergyFull", "EnergyFullDesign", "EnergyRate", "Voltage", "Luminosity", "Percentage",
                "Temperature", "VoltageMinDesign", "VoltageMaxDesign")) prop(p, "d", 0.0)
            prop("Capacity", "d", 100.0)
            prop("ChargeCycles", "i", -1)
            prop("TimeToEmpty", "x", 0)
            prop("TimeToFull", "x", 0)
            prop("IsPresent", "b", kind != 1)
            prop("State", "u", 0)
            prop("IsRechargeable", "b", kind != 1)
            prop("Technology", "u", 0)
            prop("WarningLevel", "u", 1)
            prop("BatteryLevel", "u", 1)
            prop("IconName", "s", if (kind == 1) "ac-adapter-symbolic" else "battery-missing-symbolic")
            prop("ChargeStartThreshold", "u", 0)
            prop("ChargeEndThreshold", "u", 100)
            prop("ChargeThresholdEnabled", "b", false)
            prop("ChargeThresholdSupported", "b", false)
            prop("CapacityLevel", "s", "")
            method("Refresh") { emptyList() }
            method("GetHistory", "suu", "a(udu)") { listOf(emptyList<Any>()) }
            method("GetStatistics", "s", "a(dd)") { listOf(emptyList<Any>()) }
        }
    }

    private fun update(i: Intent) {
        val b = BatteryNow(i, battery)
        val state = state(b.status, b.plugged)
        val values = arrayOf<Pair<String, Any>>(
            "Percentage" to b.percent, "State" to state, "IconName" to icon(b.percent, state),
            "WarningLevel" to if (b.plugged) 1 else if (b.percent <= 5) 4 else if (b.percent <= 15) 3 else 1,
            "TimeToEmpty" to if (state == DISCHARGING) power.batteryDischargePrediction?.seconds ?: 0L else 0L,
            "TimeToFull" to if (state == CHARGING) battery.computeChargeTimeRemaining().coerceAtLeast(0) / 1000 else 0L,
            "Energy" to b.wattHours, "EnergyFull" to b.wattHoursFull, "EnergyFullDesign" to b.wattHoursFull,
            "EnergyRate" to b.watts, "Voltage" to b.volts, "Temperature" to b.celsius, "ChargeCycles" to b.cycles,
            "Technology" to when (b.technology) { "Li-ion" -> 1; "Li-poly", "Li-polymer" -> 2; else -> 0 },
            "UpdateTime" to System.currentTimeMillis() / 1000,
        )
        bus.update(BATTERY, DEVICE, *values)
        bus.update(DISPLAY, DEVICE, *values)
        bus.update(MAINS, DEVICE, "Online" to b.plugged)
        bus.update(PATH, "org.freedesktop.UPower", "OnBattery" to !b.plugged)
        bus.update("/org/freedesktop/login1", "org.freedesktop.login1.Manager", "OnExternalPower" to b.plugged)
    }

    /** The batteries of what is connected, by Bluetooth or as an input device, as far as Android knows them. */
    private fun accessories() = synchronized(accessories) {
        val seen = HashSet<String>()
        fun show(name: String, kind: Int, model: String, percent: Double, state: Int) {
            val path = "$PATH/devices/$name"
            if (!seen.add(path)) return
            if (accessories.add(path)) {
                device(path, name, kind, supply = false, model = model)
                bus.emit(PATH, "org.freedesktop.UPower", "DeviceAdded", "o", listOf(path))
            }
            bus.update(path, DEVICE, "Percentage" to percent, "State" to state, "IconName" to icon(percent, state), "Model" to model,
                "UpdateTime" to System.currentTimeMillis() / 1000, "WarningLevel" to if (percent <= 5) 4 else if (percent <= 10) 3 else 1)
        }
        val wireless = bluetooth.batteries.value
        for (b in wireless) show("bluetooth_" + b.address.replace(':', '_'), b.kind, b.name, b.percent.toDouble(), 0)
        for (id in InputDevice.getDeviceIds()) {
            val d = InputDevice.getDevice(id) ?: continue
            val b = d.batteryState
            if (!d.isExternal || !b.isPresent || b.capacity.isNaN()) continue
            if (wireless.any { d.name.startsWith(it.name) }) continue        // the same one again, or a part of it
            val kind = when {
                d.supportsSource(InputDevice.SOURCE_STYLUS) || d.supportsSource(InputDevice.SOURCE_BLUETOOTH_STYLUS) -> 13
                d.keyboardType == InputDevice.KEYBOARD_TYPE_ALPHABETIC -> 6
                d.supportsSource(InputDevice.SOURCE_TOUCHPAD) -> 14
                d.supportsSource(InputDevice.SOURCE_MOUSE) -> 5
                d.supportsSource(InputDevice.SOURCE_GAMEPAD) -> 12
                else -> 6
            }
            show("input_" + d.descriptor.take(12), kind, d.name, 100.0 * b.capacity, state(b.status, false))
        }
        for (path in accessories - seen) {
            accessories -= path
            bus.emit(PATH, "org.freedesktop.UPower", "DeviceRemoved", "o", listOf(path))
            bus.unexport(path)
        }
    }

    private fun state(android: Int, plugged: Boolean) = when (android) {
        BatteryManager.BATTERY_STATUS_CHARGING -> CHARGING
        BatteryManager.BATTERY_STATUS_FULL -> 4
        BatteryManager.BATTERY_STATUS_NOT_CHARGING -> if (plugged) 5 else DISCHARGING
        BatteryManager.BATTERY_STATUS_DISCHARGING -> DISCHARGING
        else -> 0
    }

    private fun icon(percent: Double, state: Int): String {
        if (state == 4) return "battery-full-charged-symbolic"
        val level = when { percent < 10 -> "caution"; percent < 30 -> "low"; percent < 60 -> "good"; else -> "full" }
        return "battery-$level${if (state == CHARGING) "-charging" else ""}-symbolic"
    }

    private companion object {
        const val PATH = "/org/freedesktop/UPower"
        const val DEVICE = "org.freedesktop.UPower.Device"
        const val BATTERY = "$PATH/devices/battery_battery"
        const val DISPLAY = "$PATH/devices/DisplayDevice"
        const val MAINS = "$PATH/devices/line_power_ac"
        const val CHARGING = 1
        const val DISCHARGING = 2
    }
}

/**
 * org.freedesktop.UPower.PowerProfiles, normally power-profiles-daemon: the "Power Mode" button.
 * An app cannot set the CPU governor; what it can choose, and what costs the most, is the refresh rate.
 */
class PowerProfiles(private val linux: LinuxSession) : Service {
    private class Hold(val profile: String, val reason: String, val app: String)

    private val names = mapOf(
        "org.freedesktop.UPower.PowerProfiles" to "/org/freedesktop/UPower/PowerProfiles",
        "net.hadess.PowerProfiles" to "/net/hadess/PowerProfiles",       // its name until 2023
    )
    private val prefs = linux.context.getSharedPreferences("linux", Context.MODE_PRIVATE)
    private val power = linux.context.getSystemService(PowerManager::class.java)
    private var chosen = prefs.getString("powerProfile", null) ?: "balanced"
    private val holds = LinkedHashMap<Int, Hold>()
    private var cookie = 0
    private lateinit var bus: Bus
    private val hot = PowerManager.OnThermalStatusChangedListener { status ->
        for ((name, path) in names) bus.update(path, name, "PerformanceDegraded" to degraded(status))
    }

    override fun start(system: Bus, session: Bus) {
        bus = system
        for ((name, path) in names) {
            system.export(path) {
                iface(name) {
                    prop("ActiveProfile", "s", chosen) { choose(it as String) }
                    prop("PerformanceInhibited", "s", "")
                    prop("PerformanceDegraded", "s", degraded(power.currentThermalStatus))
                    prop("Profiles", "aa{sv}", PROFILES.map { mapOf("Profile" to Variant("s", it), "Driver" to Variant("s", "vmable")) })
                    prop("Actions", "as", emptyList<String>())
                    prop("ActiveProfileHolds", "aa{sv}", emptyList<Any>())
                    prop("Version", "s", "0.30")
                    method("HoldProfile", "sss", "u") { c ->
                        synchronized(holds) { holds[++cookie] = Hold(c.arg(0), c.arg(1), c.arg(2)) }
                        apply()
                        listOf(cookie)
                    }
                    method("ReleaseProfile", "u") { c -> synchronized(holds) { holds.remove(c.arg<Long>(0).toInt()) }; apply(); emptyList() }
                    signal("ProfileReleased", "u")
                }
            }
        }
        power.addThermalStatusListener(linux.context.mainExecutor, hot)
        linux.context.registerReceiver(saver, IntentFilter(PowerManager.ACTION_POWER_SAVE_MODE_CHANGED), null, linux.handler)
        apply()
        names.keys.forEach(system::own)
    }

    override fun stop() { power.removeThermalStatusListener(hot); linux.context.unregisterReceiver(saver) }

    /** Android's own battery saver is on: then Ubuntu saves as well, whatever is chosen there. */
    private val saver = object : BroadcastReceiver() { override fun onReceive(c: Context, i: Intent) = apply() }

    private fun choose(profile: String) {
        if (profile !in PROFILES) throw DBusError.invalidArgs("no profile $profile")
        chosen = profile
        prefs.edit().putString("powerProfile", profile).apply()
        val released = synchronized(holds) { holds.keys.toList().also { holds.clear() } }
        for (c in released) for ((name, path) in names) bus.emit(path, name, "ProfileReleased", "u", listOf(c))
        apply()
    }

    private fun apply() {
        val held = synchronized(holds) { holds.values.toList() }
        val active = if (power.isPowerSaveMode) "power-saver" else held.map { it.profile }.let { h -> if ("power-saver" in h) "power-saver" else h.firstOrNull() } ?: chosen
        linux.refreshRate.value = when (active) { "power-saver" -> 60; "balanced" -> 120; else -> Int.MAX_VALUE }
        val list = held.map { mapOf("Profile" to Variant("s", it.profile), "Reason" to Variant("s", it.reason), "ApplicationId" to Variant("s", it.app)) }
        for ((name, path) in names) bus.update(path, name, "ActiveProfile" to active, "ActiveProfileHolds" to list)
    }

    private fun degraded(status: Int) = if (status >= PowerManager.THERMAL_STATUS_SEVERE) "high-operating-temperature" else ""

    private companion object { val PROFILES = listOf("power-saver", "balanced", "performance") }
}

/** Screen brightness 0..1000 <-> what a window can ask Android for. */
internal fun brightnessNow(context: Context): Int {
    val r = context.contentResolver
    val now = android.provider.Settings.System.getInt(r, android.provider.Settings.System.SCREEN_BRIGHTNESS, 128)
    return (1000f * now / brightest(now)).roundToInt().coerceIn(10, 1000)
}

/** What Android's own setting is for 0..1000. Never quite dark: nobody could find the way back. */
internal fun systemBrightness(value: Int, max: Int) = (value.coerceIn(10, 1000) * max / 1000f).roundToInt()

/** Android's setting counts to 255, but some makers' to 4095 or more. ColorOS says how far. */
internal fun brightest(now: Int) = oplusBrightest ?: generateSequence(255) { it * 2 + 1 }.first { it >= now }   // shortcut: too low on another maker's dark screen, when one turns up that says its own maximum elsewhere
private val oplusBrightest by lazy {
    runCatching { Runtime.getRuntime().exec(arrayOf("getprop", "sys.oplus.multibrightness")).inputStream.bufferedReader().use { it.readText() }.trim().toInt() }
        .getOrNull()?.takeIf { it >= 255 }
}
