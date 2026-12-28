package com.vmable.dev

import android.app.Application
import android.util.Log
import com.vmable.dev.engine.NativeBridge
import com.vmable.dev.engine.StopReports
import com.vmable.dev.engine.VmController
import com.vmable.dev.engine.VmPhase
import com.vmable.dev.engine.VmRepository
import com.vmable.dev.host.HostMonitor
import com.vmable.dev.usb.UsbController
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch

class VmableApp : Application() {
    lateinit var repo: VmRepository
        private set
    lateinit var controller: VmController
        private set
    lateinit var reports: StopReports
        private set
    lateinit var monitor: HostMonitor
        private set
    lateinit var usb: UsbController
        private set
    lateinit var clipboard: com.vmable.dev.engine.ClipboardSync
        private set
    lateinit var isos: com.vmable.dev.engine.IsoManager
        private set
    lateinit var ubuntu: com.vmable.dev.linux.UbuntuSetup
        private set
    lateinit var apps: com.vmable.dev.linux.Apps
        private set
    lateinit var camera: com.vmable.dev.linux.CameraSettings
        private set
    lateinit var looks: com.vmable.dev.linux.Looks
        private set
    lateinit var languages: com.vmable.dev.linux.Languages
        private set
    lateinit var sharing: com.vmable.dev.linux.Sharing
        private set
    /** Of Ubuntu's user. */
    lateinit var password: com.vmable.dev.linux.Password
        private set

    lateinit var touchMaps: com.vmable.dev.input.TouchMaps
        private set

    override fun onCreate() {
        super.onCreate()
        repo = VmRepository(this)
        controller = VmController(this, repo)
        reports = StopReports(this, controller.scope)
        monitor = HostMonitor(this, controller, controller.scope)
        usb = UsbController(this, controller)
        clipboard = com.vmable.dev.engine.ClipboardSync(this, controller.scope)
        isos = com.vmable.dev.engine.IsoManager(this)
        ubuntu = com.vmable.dev.linux.UbuntuSetup(this)
        apps = com.vmable.dev.linux.Apps(this)
        camera = com.vmable.dev.linux.CameraSettings(this)
        looks = com.vmable.dev.linux.Looks(this)
        languages = com.vmable.dev.linux.Languages(this)
        sharing = com.vmable.dev.linux.Sharing(this)
        password = com.vmable.dev.linux.Password(this)
        touchMaps = com.vmable.dev.input.TouchMaps(this)
        controller.scope.launch(Dispatchers.IO) {
            reports.load()      // first: no machine can start before the list of them is there
            repo.load()
            NativeBridge.serveNetlink()
            runCatching { apps.look() }.onFailure { Log.w("VMable", "Ubuntu's programs", it) }
            ubuntu.tidy()
        }
        usb.register()
        monitor.start()
        // Give every passed-through USB device back to Android when the VM is gone.
        controller.scope.launch {
            controller.state.map { it.phase }.distinctUntilChanged().collect { phase ->
                if (phase == VmPhase.STOPPED || phase == VmPhase.CRASHED) {
                    usb.releaseAll()
                    clipboard.stop()
                }
            }
        }
    }
}
