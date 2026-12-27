package com.vmable.dev

import androidx.activity.ComponentActivity
import androidx.compose.ui.test.*
import androidx.test.core.app.ActivityScenario
import com.vmable.dev.engine.*
import com.vmable.dev.usb.*
import org.junit.*
import org.junit.runner.RunWith
import org.robolectric.*
import org.robolectric.annotation.*

/** Tall screens, so that a whole page is in one picture. */
val TALL = listOf(
    arrayOf("pad-en", "en-rUS-w1143dp-h2300dp-port-notnight-hdpi"),
    arrayOf("pad-th", "th-rTH-w1143dp-h2300dp-port-night-hdpi"),
    arrayOf("phone-en", "en-rUS-w412dp-h2900dp-port-night-hdpi"),
    arrayOf("phone-th", "th-rTH-w412dp-h2900dp-port-notnight-hdpi"),
)

abstract class Old(name: String, qualifiers: String) : Shots(name, qualifiers) {
    protected val windows = VmConfig(id = "win", name = "Windows 11", osId = "windows11", installIso = "/data/user/0/com.vmable.dev/files/isos/Win11_25H2_English_Arm64.iso", createdAt = 1,
        hw = HardwareConfig(extraDisks = listOf(ExtraDisk("/data/user/0/com.vmable.dev/files/vms/win/data.qcow2", readOnly = true)),
            portForwards = listOf(PortForward(hostPort = 3389, guestPort = 3389)), usbAutoConnect = listOf("0951:1666")))
    protected val phone get() = name.startsWith("phone")
    protected lateinit var scenario: ActivityScenario<MainActivity>
    /** Or its dialog would still be there in the next test, and get the touches. */
    @After fun close() { if (::scenario.isInitialized) scenario.close() }

    protected fun open(vararg vms: VmConfig) {
        kotlinx.coroutines.runBlocking { vms.forEach { app.repo.save(it) } }
        scenario = ActivityScenario.launch(MainActivity::class.java); settle()
    }
    protected fun run(vm: VmConfig, phase: VmPhase = VmPhase.RUNNING) = app.controller.update {
        it.copy(vmId = vm.id, phase = phase, bridgeConnected = true, guestWidth = 1496, guestHeight = 1060, startedAt = System.currentTimeMillis() - 4_000_000)
    }
    /** A tab of the page about emulated machines. */
    protected fun machines(tab: Int) {
        tap(R.string.nav_vms)
        rule.onAllNodes(hasText(app.getString(tab)) and hasAnySibling(hasText(app.getString(if (tab == R.string.nav_isos) R.string.nav_machines else R.string.nav_isos))))[0].performClick(); settle()
    }
    protected fun back() { scenario.onActivity { (it as ComponentActivity).onBackPressedDispatcher.onBackPressed() }; settle() }
}

@RunWith(ParameterizedRobolectricTestRunner::class) @GraphicsMode(GraphicsMode.Mode.NATIVE) @Config(sdk = [36])
class OldPages(name: String, qualifiers: String) : Old(name, qualifiers) {
    companion object { @JvmStatic @ParameterizedRobolectricTestRunner.Parameters(name = "{0}") fun all() = TALL }

    @Test fun pages() {
        open(); shot("p-home-empty")
        kotlinx.coroutines.runBlocking { app.repo.save(windows); app.repo.save(VmConfig(id = "deb", name = "Debian", osFamily = OsFamily.LINUX, osId = "debian", createdAt = 2)) }
        shot("p-home-stopped"); run(windows); shot("p-home-running"); run(windows, VmPhase.PAUSED); shot("p-home-paused"); run(windows)
        machines(R.string.nav_machines); shot("p-machines"); tap("Windows 11"); shot("p-machine")
        rule.onAllNodesWithText(app.getString(R.string.delete)).fetchSemanticsNodes().size.let { println("$name: delete buttons $it") }
        if (phone) { back(); println("$name: back to the list: " + there(app.getString(R.string.vms_title))) }
        if (!phone) { tap(R.string.nav_performance); shot("p-performance") }        // a phone has it on Ubuntu's page only
        back(); println("$name: back to home: " + there(app.getString(R.string.home_about)))
        flow<List<IsoItem>>(app.isos, "_items").value = listOf(
            IsoItem("a", "Windows 11", "Win11_25H2_English_Arm64.iso", "windows11", GuestArch.AARCH64, totalBytes = 7_900_000_000, doneBytes = 3_100_000_000, state = IsoState.DOWNLOADING,
                segStarts = listOf(0, 1, 2, 3), speedBps = 31_000_000),
            IsoItem("b", "Ubuntu Desktop", "ubuntu-26.10-desktop-arm64.iso", "ubuntu-desktop", GuestArch.AARCH64, sha256 = "00", totalBytes = 4_601_491_456, doneBytes = 4_601_491_456, state = IsoState.READY),
            IsoItem("c", "Debian", "debian-13.3.0-arm64-netinst.iso", "debian", GuestArch.AARCH64, totalBytes = 700_000_000, doneBytes = 100_000_000, state = IsoState.PAUSED),
            IsoItem("d", "Kali Linux", "kali.iso", "kali", GuestArch.X86_64, totalBytes = 4_000_000_000, doneBytes = 100_000_000, state = IsoState.FAILED, error = app.getString(R.string.isos_refused, 503)),
            IsoItem("e", "Fedora Workstation", "fedora.iso", "fedora-workstation", GuestArch.AARCH64, state = IsoState.QUEUED),
            IsoItem("f", "Alpine Linux", "alpine.iso", "alpine", GuestArch.AARCH64, totalBytes = 90_000_000, doneBytes = 90_000_000, state = IsoState.VERIFYING))
        machines(R.string.nav_isos); shot("p-isos"); tap(R.string.download_os); shot("p-catalogue")
        rule.onAllNodesWithText(app.getString(R.string.close))[0].performClick(); settle()
        machines(R.string.nav_usb)
        shot("p-usb-empty")
        flow<List<UsbEntry>>(app.usb, "_devices").value = listOf(
            UsbEntry("1", "Portable SSD T7", "Samsung", 0x04e8, 0x4001, app.getString(R.string.storage), true, UsbPassState.IN_WINDOWS, isStorage = true, mode = UsbAttachMode.FAST_DISK, diskBytes = 1_000_204_886_016, diskBus = "NVMe"),
            UsbEntry("2", "DataTraveler 3.0", "Kingston", 0x0951, 0x1666, app.getString(R.string.storage), true, UsbPassState.AVAILABLE, isStorage = true),
            UsbEntry("3", "USB Receiver", "Logitech", 0x046d, 0xc52b, app.getString(R.string.usb_class_input), false, UsbPassState.NEEDS_PERMISSION),
            UsbEntry("4", "USB Serial", "1a86", 0x1a86, 0x7523, app.getString(R.string.usb_class_vendor), true, UsbPassState.ERROR, error = app.getString(R.string.usb_refused)),
            UsbEntry("5", "HD Webcam", null, 0x046d, 0x0825, app.getString(R.string.usb_class_camera), true, UsbPassState.AVAILABLE))
        shot("p-usb")
    }
}

@RunWith(ParameterizedRobolectricTestRunner::class) @GraphicsMode(GraphicsMode.Mode.NATIVE) @Config(sdk = [36])
class OldSettings(name: String, qualifiers: String) : Old(name, qualifiers) {
    companion object { @JvmStatic @ParameterizedRobolectricTestRunner.Parameters(name = "{0}") fun all() = TALL }

    @Test fun settings() {
        open(windows); run(windows); machines(R.string.nav_settings); shot("s-list")
        for ((what, title) in listOf("cpu" to R.string.set_cpu_about, "memory" to R.string.set_memory_about, "storage" to R.string.set_storage_about, "display" to R.string.set_display_about,
            "input" to R.string.set_input_about, "network" to R.string.set_network_about, "usb" to R.string.set_usb_about, "firmware" to R.string.set_firmware_about,
            "integration" to R.string.set_integration_about, "power" to R.string.set_power_about, "advanced" to R.string.set_advanced_about)) {
            tap(title); shot("s-$what")
            if (phone) { back(); if (!there(app.getString(title))) error("$what: Back did not go to the list") }
        }
    }

    @Test fun native() {
        java.io.File(app.filesDir, "u/.vmable").mkdirs()
        kotlinx.coroutines.runBlocking { app.repo.load() }
        open(); tap(R.string.nav_settings); shot("n-settings")
        tap(R.string.set_input_about); shot("n-input"); if (phone) back()
        app.controller.update { it.copy(vmId = "ubuntu", phase = VmPhase.RUNNING, bridgeConnected = true, guestWidth = 3000, guestHeight = 2120, startedAt = System.currentTimeMillis() - 4_000_000) }
        if (!phone) { tap(R.string.nav_performance); shot("n-performance") }; tap(R.string.nav_ubuntu); shot("n-home")
        flow<List<UsbEntry>>(app.usb, "_devices").value = listOf(
            UsbEntry("1", "Portable SSD T7", "Samsung", 0x04e8, 0x4001, app.getString(R.string.storage), true, UsbPassState.AVAILABLE, isStorage = true),
            UsbEntry("3", "USB Receiver", "Logitech", 0x046d, 0xc52b, app.getString(R.string.usb_class_input), true, UsbPassState.AVAILABLE))
        machines(R.string.nav_usb); shot("n-usb")
    }
}

@RunWith(ParameterizedRobolectricTestRunner::class) @GraphicsMode(GraphicsMode.Mode.NATIVE) @Config(sdk = [36])
class OldWizard(name: String, qualifiers: String) : Old(name, qualifiers) {
    companion object { @JvmStatic @ParameterizedRobolectricTestRunner.Parameters(name = "{0}") fun all() = TALL.map { arrayOf(it[0], it[1].replace("h2300dp", "h1300dp").replace("h2900dp", "h1300dp")) } }

    @Test fun wizard() {
        open(); machines(R.string.nav_machines); tap(R.string.new_vm); shot("w-type"); tap(R.string.new_custom)
        for (what in listOf("source", "guest", "easy", "name", "firmware", "cpu", "network", "disk", "summary")) {
            tap(R.string.new_next)
            if (what == "guest") { shot("w-$what"); tap("Windows 11") }
            shot("w-$what" + if (what == "guest") "-chosen" else "")
        }
    }
}
