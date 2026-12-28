package com.vmable.dev.engine

import androidx.annotation.StringRes
import com.vmable.dev.R
import kotlinx.serialization.Serializable

/** Emulated CPU architecture of the guest. ARM64 is the native-ISA fast path; x86 is full emulation. */
@Serializable
enum class GuestArch(@param:StringRes val label: Int, val short: String) {
    AARCH64(R.string.arch_arm64, "ARM64"),
    X86_64(R.string.arch_x64, "x64"),
}

@Serializable
enum class FirmwareType(val label: String) { UEFI("UEFI"), BIOS("Legacy BIOS") }

@Serializable
enum class OsFamily(val label: String) { WINDOWS("Windows"), LINUX("Linux"), BSD("BSD"), OTHER("Other") }

/** VMware "Easy Install": unattended Windows setup answers written to a small drive Windows Setup reads. */
@Serializable
data class EasyInstall(
    val enabled: Boolean = false,
    val userName: String = "User",
    val password: String = "",
    val productKey: String = "",
    val skipOnlineAccount: Boolean = true,
)

@Serializable
@OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)
enum class GpuBackend {
    SOFTWARE_RAMFB,
    // config.json files written before the rename say "WINVM_DISPLAY"
    @kotlinx.serialization.json.JsonNames("WINVM_DISPLAY") VMABLE_DISPLAY,
}

@Serializable
enum class NetworkMode { USER_NAT, NONE }

@Serializable
enum class NicModel { USB_RNDIS, VIRTIO, E1000E }

@Serializable
data class DisplayConfig(
    /** Windows desktop size (UEFI GOP mode). Half of the 3000×2120 panel keeps software rendering fast. */
    val width: Int = 1496,
    val height: Int = 1060,
    val refreshHz: Int = 60,          // how often QEMU pushes frames (and the panel mode we ask for)
    val sharpen: Float = 0.25f,       // upscale sharpening strength 0..1
    val linearFilter: Boolean = true,
    val keepScreenOn: Boolean = true,
    val fullscreen: Boolean = true,
)

@Serializable
data class InputConfig(
    val touchMode: TouchMode = TouchMode.NATIVE_TOUCH,
    val fingersAsMouse: Boolean = true,         // input/Fingers.kt: Ubuntu without a virtual machine; Windows does this itself
    val stylusAsTouch: Boolean = false,
    val pen: PenMode = PenMode.AUTO,            // these two: Ubuntu without a virtual machine
    val penSlide: PenSlideLength = PenSlideLength.MEDIUM,
    val captureOnClick: Boolean = true,
    val naturalScroll: Boolean = false,
    val releaseShortcut: String = "Ctrl+Alt+G",
)

/** VMware-style "Virtual Machine Settings" that map onto QEMU options. Defaults = previous behaviour. */
@Serializable
enum class CpuModel(val qemu: String, @param:StringRes val label: Int) {
    CORTEX_A76("cortex-a76", R.string.cpu_a76),
    NEOVERSE_N1("neoverse-n1", R.string.cpu_n1),
    CORTEX_A72("cortex-a72", R.string.cpu_a72),
    MAX("max,pauth-impdef=on,sve=off,sme=off", R.string.cpu_max),
}

@Serializable
enum class DiskBus(val label: String) { NVME("NVMe"), VIRTIO("VirtIO"), USB("USB") }

@Serializable
enum class DiskCache(val qemu: String) { WRITEBACK("writeback"), NONE("none"), UNSAFE("unsafe"), DIRECTSYNC("directsync") }

@Serializable
enum class MemBackend { ANONYMOUS, MEMFD, FILE }

@Serializable
data class PortForward(val proto: String = "tcp", val hostPort: Int, val guestPort: Int)

@Serializable
data class ExtraDisk(val path: String, val bus: DiskBus = DiskBus.NVME, val readOnly: Boolean = false)

@Serializable
data class HardwareConfig(
    // Processor
    val cpuModel: CpuModel = CpuModel.CORTEX_A76,
    val tcgMultiThread: Boolean = true,
    // Memory
    val memBackend: MemBackend = MemBackend.ANONYMOUS,
    val memPrealloc: Boolean = false,
    // Storage
    val diskBus: DiskBus = DiskBus.NVME,
    val diskCache: DiskCache = DiskCache.WRITEBACK,
    val diskDiscard: Boolean = true,
    val extraDisks: List<ExtraDisk> = emptyList(),
    val isoAtPowerOn: Boolean = true,
    // Firmware & security
    val tpm: Boolean = true,
    // Network
    val macAddress: String? = null,
    val portForwards: List<PortForward> = emptyList(),
    // USB
    val usbPorts: Int = 8,
    val usbAutoConnect: List<String> = emptyList(),   // "VVVV:PPPP"
    /** USB drives become NVMe disks served by VMable (fast) instead of emulated USB devices. */
    val usbStorageFastDisk: Boolean = true,
    // Display: virtio-gpu with host GPU (Adreno) acceleration for Linux guests
    val gpuAccel: Boolean = true,          // virgl: OpenGL in the guest -> GLES on the tablet GPU
    val vulkan: Boolean = true,            // Venus: Vulkan in the guest -> Vulkan on the tablet GPU
    val gpuHostMemMb: Int = 1024,          // blob/host-visible memory window for Venus
    // Integration
    val clipboardSync: Boolean = true,
    val batteryPassthrough: Boolean = true,
    // Power
    val autoStart: Boolean = false,
    val closeOnShutdown: Boolean = false,
    // Advanced
    val serialLog: Boolean = true,
    val vnc: Boolean = false,
    val qemuDebugLog: Boolean = false,
    val extraArgs: String = "",
)

/** What runs the system: an emulated computer, or Android's own kernel (Ubuntu only, see linux/LinuxSession). */
@Serializable
enum class Engine { QEMU, NATIVE }

@Serializable
enum class PerfProfile { BALANCED, MAXIMUM, ADAPTIVE }

@Serializable
enum class TouchMode { NATIVE_TOUCH, TRACKPAD, DIRECT_POINTER }

/** AUTO: a drawing tablet's pen in programs for drawing and writing by hand, and like a finger in all others. */
@Serializable
enum class PenMode { AUTO, FINGER, TABLET }

/** How hard a slide on the pen's barrel pushes the page, in mm a second. */
@Serializable
enum class PenSlideLength(val speed: Int) { SHORT(330), MEDIUM(500), LONG(750) }

@Serializable
data class VmConfig(
    val id: String,
    val name: String,
    val engine: Engine = Engine.QEMU,
    val arch: GuestArch = GuestArch.AARCH64,
    val osFamily: OsFamily = OsFamily.WINDOWS,
    val osId: String? = null,            // OsCatalog id the VM was created for (icon, defaults)
    val firmware: FirmwareType = FirmwareType.UEFI,
    val secureBoot: Boolean = true,
    val easyInstall: EasyInstall = EasyInstall(),
    val cpuCores: Int = 6,
    val memoryMb: Int = 4096,
    val diskFile: String = "disk.qcow2",
    val diskSizeGb: Int = 64,
    val installIso: String? = null,      // absolute path of an attached installer ISO
    val gpu: GpuBackend = GpuBackend.SOFTWARE_RAMFB,
    val network: NetworkMode = NetworkMode.USER_NAT,
    val nic: NicModel = NicModel.USB_RNDIS,
    val sharedFolder: String? = null,    // exposed to Windows as a read/write FAT-less USB drive image
    val display: DisplayConfig = DisplayConfig(),
    val input: InputConfig = InputConfig(),
    val pinBigCores: Boolean = true,
    val profile: PerfProfile = PerfProfile.ADAPTIVE,
    val hw: HardwareConfig = HardwareConfig(),
    val tbCacheMb: Int = 512,
    val createdAt: Long = System.currentTimeMillis(),
)
