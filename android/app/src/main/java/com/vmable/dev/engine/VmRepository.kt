package com.vmable.dev.engine

import android.content.Context
import android.net.Uri
import com.vmable.dev.R
import com.vmable.dev.linux.LinuxSession
import com.vmable.dev.linux.UbuntuSetup
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import java.io.File
import java.util.UUID
import java.util.concurrent.TimeUnit

/**
 * VM storage layout (app-private, fast internal storage):
 *   files/firmware/edk2-code.fd            read-only UEFI code (from assets)
 *   files/vms/<id>/config.json
 *   files/vms/<id>/disk.qcow2
 *   files/vms/<id>/vars.fd                 per-VM UEFI variable store (Microsoft Secure Boot keys)
 *   files/vms/<id>/tpm/                    TPM 2.0 state
 *   files/vms/<id>/run/                    sockets + logs while running
 */
class VmRepository(private val context: Context) {
    private val json = Json { ignoreUnknownKeys = true; prettyPrint = true; encodeDefaults = true }
    private val root = File(context.filesDir, "vms").apply { mkdirs() }
    /**
     * Second location: Android/data/com.vmable.dev/files/vms on shared storage. adb can push a
     * pre-installed VM straight there (no second copy on a nearly full tablet), and QEMU,
     * running in the app's process tree, reads it through FUSE passthrough.
     */
    private val externalRoot: File? = context.getExternalFilesDir("vms")?.apply { mkdirs() }
    private val dirs = java.util.concurrent.ConcurrentHashMap<String, File>()
    val firmwareDir = File(context.filesDir, "firmware")

    private val _vms = MutableStateFlow<List<VmConfig>>(emptyList())
    val vms: StateFlow<List<VmConfig>> = _vms

    val nativeDir: File get() = File(context.applicationInfo.nativeLibraryDir)
    val qemuBinary: File get() = File(nativeDir, "libqemu.so")
    fun qemuBinary(arch: GuestArch): File = File(nativeDir, if (arch == GuestArch.X86_64) "libqemux86.so" else "libqemu.so")
    /** x86 firmware + option ROMs (OVMF, SeaBIOS, VGA BIOS); passed to QEMU with -L. */
    val x86FirmwareDir: File get() = File(firmwareDir, "x86")
    val qemuImg: File get() = File(nativeDir, "libqemuimg.so")

    fun vmDir(id: String): File = dirs[id] ?: File(root, id)
    fun runDir(id: String) = File(vmDir(id), "run").apply { mkdirs() }
    fun diskFile(vm: VmConfig) = File(vmDir(vm.id), vm.diskFile)
    fun varsFile(vm: VmConfig) = File(vmDir(vm.id), "vars.fd")
    /** Persistent TPM 2.0 state (keys, PCR policy, BitLocker secrets) — keep it with the disk. */
    fun tpmDir(vm: VmConfig) = File(vmDir(vm.id), "tpm").apply { mkdirs() }
    val firmwareCode: File get() = File(firmwareDir, "edk2-code.fd")

    suspend fun load() = withContext(Dispatchers.IO) {
        installFirmware()
        val candidates: List<File> = root.listFiles().orEmpty().toList() + (externalRoot?.listFiles()?.toList() ?: emptyList())
        _vms.value = candidates
            .mapNotNull { dir -> File(dir, "config.json").takeIf { it.isFile } }
            .mapNotNull { f ->
                runCatching { json.decodeFromString<VmConfig>(f.readText()) }.getOrNull()
                    ?.also { dirs[it.id] = f.parentFile!! }
            }
            .filter { it.engine != Engine.NATIVE || LinuxSession.installed(context) }
            .sortedBy { it.createdAt }
        // The native Ubuntu is a directory (files/u), not a disk image: list it once it is there.
        if (LinuxSession.installed(context) && _vms.value.none { it.engine == Engine.NATIVE }) {
            save(VmConfig(id = "ubuntu", name = "Ubuntu 26.10", engine = Engine.NATIVE, osFamily = OsFamily.LINUX, osId = "ubuntu",
                memoryMb = 1024, input = InputConfig(captureOnClick = false), hw = HardwareConfig(clipboardSync = false)))
        }
    }

    private fun installFirmware() {
        firmwareDir.mkdirs()
        val stamp = File(firmwareDir, ".version")
        val want = context.packageManager.getPackageInfo(context.packageName, 0).lastUpdateTime.toString()
        if (stamp.isFile && stamp.readText() == want && firmwareCode.isFile && x86FirmwareDir.isDirectory) return
        copyAssets("firmware", firmwareDir)
        stamp.writeText(want)
    }

    private fun copyAssets(path: String, dst: File) {
        val children = context.assets.list(path).orEmpty()
        if (children.isEmpty()) {
            context.assets.open(path).use { input -> dst.outputStream().use { input.copyTo(it) } }
            return
        }
        dst.mkdirs()
        for (c in children) copyAssets("$path/$c", File(dst, c))
    }

    /** Fresh UEFI variable store for a new VM (Microsoft keys on ARM64; empty OVMF store on x86). */
    fun newVarsTemplate(arch: GuestArch, secureBoot: Boolean = true): File = when {
        arch == GuestArch.X86_64 -> File(x86FirmwareDir, "edk2-i386-vars.fd")
        secureBoot -> File(firmwareDir, "edk2-vars.fd")          // Microsoft KEK/db enrolled: Secure Boot enforced
        else -> File(firmwareDir, "edk2-vars-nosb.fd")             // no PK: firmware in setup mode, Secure Boot off
    }

    /**
     * Virtual Secure Boot switch. ARM64: swaps the UEFI variable store between the enrolled-keys and the
     * empty template (boot entries are rebuilt from \EFI\BOOT\BOOTAA64.EFI on the next start).
     * x86: chooses the OVMF Secure Boot build (QemuCommand) — its store starts without keys.
     */
    suspend fun setSecureBoot(vm: VmConfig, on: Boolean) = withContext(Dispatchers.IO) {
        if (vm.arch == GuestArch.AARCH64 && vm.firmware == FirmwareType.UEFI) newVarsTemplate(vm.arch, on).copyTo(varsFile(vm), overwrite = true)
        save(vm.copy(secureBoot = on))
    }

    suspend fun save(vm: VmConfig) = withContext(Dispatchers.IO) {
        val dir = vmDir(vm.id).apply { mkdirs() }
        val tmp = File(dir, "config.json.tmp")
        tmp.writeText(json.encodeToString(VmConfig.serializer(), vm))
        tmp.renameTo(File(dir, "config.json"))
        _vms.value = (_vms.value.filterNot { it.id == vm.id } + vm).sortedBy { it.createdAt }
    }

    /** Creates config, UEFI vars and an empty sparse qcow2 disk. */
    suspend fun create(name: String, cores: Int, memoryMb: Int, diskGb: Int, iso: String?): Result<VmConfig> =
        create(VmConfig(id = newId(), name = name, cpuCores = cores, memoryMb = memoryMb, diskSizeGb = diskGb, installIso = iso))

    fun newId(): String = UUID.randomUUID().toString().take(8)

    /** New VM from the wizard: writes config, vars and a sparse qcow2 of [VmConfig.diskSizeGb]. */
    suspend fun create(template: VmConfig): Result<VmConfig> = withContext(Dispatchers.IO) {
        runCatching {
            val vm = template.copy(createdAt = System.currentTimeMillis())
            val dir = vmDir(vm.id).apply { mkdirs() }
            if (vm.firmware == FirmwareType.UEFI) newVarsTemplate(vm.arch, vm.secureBoot).copyTo(varsFile(vm), overwrite = true)
            runQemuImg("create", "-f", "qcow2", "-o", "cluster_size=65536,lazy_refcounts=on",
                File(dir, vm.diskFile).absolutePath, "${vm.diskSizeGb}G")
            if (vm.easyInstall.enabled && vm.osFamily == OsFamily.WINDOWS) EasyInstallWriter.write(File(dir, "unattend"), vm, context)
            save(vm)
            vm
        }
    }

    suspend fun delete(vm: VmConfig) = withContext(Dispatchers.IO) {
        if (vm.engine == Engine.NATIVE) (context.applicationContext as com.vmable.dev.VmableApp).ubuntu.remove()
        vmDir(vm.id).deleteRecursively()
        _vms.value = _vms.value.filterNot { it.id == vm.id }
    }

    /** Import a disk image (qcow2/raw/vhdx) picked through the Storage Access Framework. */
    suspend fun importDisk(name: String, uri: Uri, onProgress: (Float) -> Unit): Result<VmConfig> =
        withContext(Dispatchers.IO) {
            runCatching {
                val vm = VmConfig(id = UUID.randomUUID().toString().take(8), name = name)
                val dir = vmDir(vm.id).apply { mkdirs() }
                val target = File(dir, vm.diskFile)
                val total = context.contentResolver.openAssetFileDescriptor(uri, "r")?.use { it.length } ?: -1L
                context.contentResolver.openInputStream(uri)!!.use { input ->
                    target.outputStream().use { out ->
                        val buf = ByteArray(4 shl 20)
                        var done = 0L
                        while (true) {
                            val n = input.read(buf)
                            if (n < 0) break
                            out.write(buf, 0, n)
                            done += n
                            if (total > 0) onProgress(done.toFloat() / total)
                        }
                    }
                }
                val info = runQemuImg("info", "--output=json", target.absolutePath)
                val fmt = Regex("\"format\":\\s*\"(\\w+)\"").find(info)?.groupValues?.get(1)
                require(fmt != null) { context.getString(R.string.vms_not_disk) }
                if (fmt != "qcow2") {
                    val conv = File(dir, "disk.converting.qcow2")
                    runQemuImg("convert", "-p", "-O", "qcow2", target.absolutePath, conv.absolutePath)
                    target.delete()
                    conv.renameTo(target)
                }
                File(firmwareDir, "edk2-vars.fd").copyTo(varsFile(vm), overwrite = true)
                save(vm)
                vm
            }
        }

    /** Export the VM disk (compressed qcow2) to a SAF document. */
    suspend fun exportDisk(vm: VmConfig, uri: Uri, onProgress: (Float) -> Unit) = withContext(Dispatchers.IO) {
        val src = diskFile(vm)
        val total = src.length().coerceAtLeast(1)
        context.contentResolver.openOutputStream(uri, "w")!!.use { out ->
            src.inputStream().use { input ->
                val buf = ByteArray(4 shl 20)
                var done = 0L
                while (true) {
                    val n = input.read(buf)
                    if (n < 0) break
                    out.write(buf, 0, n)
                    done += n
                    onProgress(done.toFloat() / total)
                }
            }
        }
    }

    /** Export the whole VM (settings, disk, UEFI vars, TPM state) as one .vmable file. */
    suspend fun exportBundle(vm: VmConfig, uri: Uri, onProgress: (Float) -> Unit) = withContext(Dispatchers.IO) {
        val manifest = """{"format":"vmable","version":1,"name":${kotlinx.serialization.json.JsonPrimitive(vm.name)},"arch":"${vm.arch}","exportedAt":${System.currentTimeMillis()}}"""
        context.contentResolver.openOutputStream(uri, "w")!!.buffered(1 shl 20).use { out ->
            VmBundle.write(out, VmBundle.members(vmDir(vm.id)), mapOf(VmBundle.MANIFEST to manifest.toByteArray()), onProgress)
        }
    }

    /**
     * Import a .vmable bundle or a plain disk image (qcow2/raw/vhdx/vmdk). A bundle becomes a new VM
     * with its own id, keeping its hardware settings, NVRAM and TPM (so BitLocker/Windows Hello survive).
     */
    suspend fun importAny(name: String, uri: Uri, onProgress: (Float) -> Unit): Result<VmConfig> = withContext(Dispatchers.IO) {
        val head = ByteArray(512)
        context.contentResolver.openInputStream(uri)!!.use { var n = 0; while (n < 512) { val r = it.read(head, n, 512 - n); if (r < 0) break; n += r } }
        val isTar = String(head, 257, 5, Charsets.US_ASCII) == "ustar"
        if (!isTar) return@withContext importDisk(name, uri, onProgress)
        runCatching {
            val id = newId()
            val dir = File(root, id).apply { mkdirs() }
            val total = context.contentResolver.openAssetFileDescriptor(uri, "r")?.use { it.length } ?: -1L
            var done = 0L
            var cfg: VmConfig? = null
            try {
                context.contentResolver.openInputStream(uri)!!.buffered(1 shl 20).use { input ->
                    VmBundle.read(input) { entry, _, data ->
                        val safe = entry.split('/').filter { it.isNotEmpty() && it != ".." && it != "." }.joinToString("/")
                        if (safe.isEmpty() || safe == VmBundle.MANIFEST) return@read
                        if (safe == "config.json") { cfg = json.decodeFromString<VmConfig>(data.readBytes().decodeToString()); return@read }
                        val f = File(dir, safe).apply { parentFile?.mkdirs() }
                        f.outputStream().use { o ->
                            val buf = ByteArray(4 shl 20)
                            while (true) { val n = data.read(buf); if (n < 0) break; o.write(buf, 0, n); done += n; if (total > 0) onProgress(done.toFloat() / total) }
                        }
                    }
                }
                val base = cfg ?: error(context.getString(R.string.vms_not_bundle))
                val vm = base.copy(
                    id = id, name = if (vms.value.any { it.name == base.name }) "${base.name} (imported)" else base.name,
                    installIso = base.installIso?.takeIf { File(it).isFile },
                    sharedFolder = base.sharedFolder?.takeIf { File(it).isDirectory },
                    hw = base.hw.copy(autoStart = false, extraDisks = base.hw.extraDisks.filter { File(it.path).isFile }),
                )
                if (!varsFile(vm).isFile && vm.firmware == FirmwareType.UEFI) newVarsTemplate(vm.arch).copyTo(varsFile(vm))
                require(diskFile(vm).isFile) { context.getString(R.string.vms_no_disk) }
                dirs[vm.id] = dir
                save(vm)
                vm
            } catch (e: Throwable) {
                dir.deleteRecursively(); throw e
            }
        }
    }

    suspend fun resizeDisk(vm: VmConfig, newGb: Int) = withContext(Dispatchers.IO) {
        runQemuImg("resize", diskFile(vm).absolutePath, "${newGb}G")
        save(vm.copy(diskSizeGb = newGb))
    }

    /** Checks the qcow2 metadata; returns qemu-img's report. Repairs leaks only. */
    suspend fun checkDisk(vm: VmConfig): String = withContext(Dispatchers.IO) {
        runCatching { runQemuImg("check", "-r", "leaks", diskFile(vm).absolutePath) }
            .getOrElse { it.message ?: "check failed" }
    }

    // ---- Snapshots (internal qcow2 snapshots; VM must be stopped) -----------------------------
    data class Snapshot(val id: String, val tag: String, val size: String, val date: String)

    suspend fun listSnapshots(vm: VmConfig): List<Snapshot> = withContext(Dispatchers.IO) {
        runCatching { runQemuImg("snapshot", "-l", diskFile(vm).absolutePath) }.getOrDefault("")
            .lines().drop(2).mapNotNull { line ->
                val f = line.trim().split(Regex("\\s+"))
                if (f.size >= 5) Snapshot(f[0], f[1], f[2], f[3] + " " + f[4]) else null
            }
    }

    suspend fun createSnapshot(vm: VmConfig, tag: String) = withContext(Dispatchers.IO) {
        runQemuImg("snapshot", "-c", tag, diskFile(vm).absolutePath)
    }

    suspend fun revertSnapshot(vm: VmConfig, tag: String) = withContext(Dispatchers.IO) {
        runQemuImg("snapshot", "-a", tag, diskFile(vm).absolutePath)
    }

    suspend fun deleteSnapshot(vm: VmConfig, tag: String) = withContext(Dispatchers.IO) {
        runQemuImg("snapshot", "-d", tag, diskFile(vm).absolutePath)
    }

    // ---- Firmware maintenance ----------------------------------------------------------------
    /** Restore UEFI variables (boot entries, Secure Boot keys) to the factory template. */
    suspend fun resetNvram(vm: VmConfig) = withContext(Dispatchers.IO) {
        newVarsTemplate(vm.arch, vm.secureBoot).copyTo(varsFile(vm), overwrite = true)
    }

    /** Clear the virtual TPM (BitLocker / Windows Hello keys stored in it are lost). */
    suspend fun resetTpm(vm: VmConfig) = withContext(Dispatchers.IO) {
        tpmDir(vm).listFiles()?.forEach { it.delete() }
    }

    /** Bytes actually used on the host for this VM. */
    fun usedBytes(vm: VmConfig): Long = if (vm.engine == Engine.NATIVE) UbuntuSetup.sizeOf(LinuxSession.root(context)) else vmDir(vm.id).walkTopDown().filter { it.isFile }.sumOf { it.length() }

    private fun runQemuImg(vararg args: String): String {
        val p = ProcessBuilder(listOf(qemuImg.absolutePath) + args)
            .redirectErrorStream(true).start()
        val out = p.inputStream.bufferedReader().readText()
        if (!p.waitFor(30, TimeUnit.MINUTES) || p.exitValue() != 0) {
            error("qemu-img ${args.first()} failed: $out")
        }
        return out
    }
}
