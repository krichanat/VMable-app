package com.vmable.dev.engine

import java.io.File

/** Builds the qemu-system-aarch64 command line from the VM settings (VMware-style hardware model). */
object QemuCommand {
    fun build(repo: VmRepository, vm: VmConfig, run: File): List<String> = buildList {
        val hw = vm.hw
        val x86 = vm.arch == GuestArch.X86_64
        val linuxLike = vm.osFamily != OsFamily.WINDOWS
        // virtio-gpu 3D: virgl (OpenGL) + Venus (Vulkan) rendered by the tablet GPU. Linux guests only:
        // Windows has no virtio-gpu 3D driver.
        val gpu3d = linuxLike && hw.gpuAccel
        val venus = gpu3d && hw.vulkan
        add(repo.qemuBinary(vm.arch).absolutePath)
        if (x86) addAll(listOf("-L", repo.x86FirmwareDir.absolutePath))
        addAll(listOf("-name", "vmable-${vm.id},debug-threads=on"))

        // ---- Memory (backend goes into -M) -----------------------------------------------------
        val machine = StringBuilder(
            if (x86) "q35" + (if (vm.firmware == FirmwareType.UEFI && vm.secureBoot) ",smm=on" else ",smm=off")
            else "virt,highmem=on,gic-version=3,virtualization=off")
        when (if (venus && hw.memBackend == MemBackend.ANONYMOUS) MemBackend.MEMFD else hw.memBackend) {
            MemBackend.ANONYMOUS -> Unit
            MemBackend.MEMFD -> {
                addAll(listOf("-object", "memory-backend-memfd,id=ram,size=${vm.memoryMb}M,share=on" +
                    if (hw.memPrealloc) ",prealloc=on" else ""))
                machine.append(",memory-backend=ram")
            }
            MemBackend.FILE -> {
                // Guest RAM in a file on UFS: under memory pressure Android writes pages back to
                // flash instead of compressing them into zram.
                addAll(listOf("-object", "memory-backend-file,id=ram,size=${vm.memoryMb}M,share=on," +
                    "mem-path=${File(repo.vmDir(vm.id), "ram.img").absolutePath}" +
                    if (hw.memPrealloc) ",prealloc=on" else ""))
                machine.append(",memory-backend=ram")
            }
        }
        addAll(listOf("-M", machine.toString()))

        // ---- Processor -------------------------------------------------------------------------
        // No KVM on this device (Gunyah owns EL2): TCG with a large translation cache.
        addAll(listOf("-accel", "tcg,thread=${if (hw.tcgMultiThread) "multi" else "single"},tb-size=${vm.tbCacheMb}"))
        // x86 guests: "max" = every x86-64-v3 feature TCG emulates (SSE4.2/POPCNT/AVX2 for Windows 11).
        // Linux works around the Cortex-A76's faults by doing every broadcast TLB flush twice, and here each one stops all the
        // virtual CPUs. The features stay the A76's, but the number Linux looks its faults up by is the A35's, which has none.
        val quirkFree = if (vm.osFamily == OsFamily.LINUX && hw.cpuModel == CpuModel.CORTEX_A76) ",midr=0x411fd040" else ""
        addAll(listOf("-cpu", if (x86) "max" else hw.cpuModel.qemu + quirkFree))
        addAll(listOf("-smp", "${vm.cpuCores}"))
        addAll(listOf("-m", "${vm.memoryMb}M"))

        // ---- Firmware & security ---------------------------------------------------------------
        when {
            !x86 -> {
                addAll(listOf("-drive", "if=pflash,format=raw,readonly=on,file=${repo.firmwareCode.absolutePath}"))
                addAll(listOf("-drive", "if=pflash,format=raw,file=${repo.varsFile(vm).absolutePath}"))
            }
            vm.firmware == FirmwareType.UEFI -> {
                // OVMF; the Secure Boot build needs SMM and a locked flash.
                val code = if (vm.secureBoot) "edk2-x86_64-secure-code.fd" else "edk2-x86_64-code.fd"
                if (vm.secureBoot) addAll(listOf("-global", "driver=cfi.pflash01,property=secure,value=on"))
                addAll(listOf("-drive", "if=pflash,format=raw,unit=0,readonly=on,file=${File(repo.x86FirmwareDir, code).absolutePath}"))
                addAll(listOf("-drive", "if=pflash,format=raw,unit=1,file=${repo.varsFile(vm).absolutePath}"))
            }
            else -> Unit   // SeaBIOS (bios-256k.bin from -L)
        }
        if (hw.tpm) {
            // TPM 2.0 (libtpms inside QEMU): Windows 11 requirement.
            addAll(listOf("-tpmdev", "libtpms,id=tpm0,path=${repo.tpmDir(vm).absolutePath}"))
            addAll(listOf("-device", if (x86) "tpm-tis,tpmdev=tpm0" else "tpm-tis-device,tpmdev=tpm0"))
        }

        // ---- Display ---------------------------------------------------------------------------
        if (linuxLike) {
            // virtio-gpu: UEFI GOP (VirtioGpuDxe), resizable KMS in Linux; -gl variant renders on the host GPU.
            val dev = when {
                gpu3d && venus -> "virtio-gpu-gl-pci,venus=on,blob=on,hostmem=${hw.gpuHostMemMb}M"
                gpu3d -> "virtio-gpu-gl-pci"
                else -> "virtio-gpu-pci"
            }
            addAll(listOf("-device", "$dev,xres=${vm.display.width},yres=${vm.display.height}"))
        } else if (x86) {
            // Bochs/std VGA: BIOS + UEFI GOP, and every guest OS can change its resolution.
            addAll(listOf("-device", "VGA,vgamem_mb=32,xres=${vm.display.width},yres=${vm.display.height}"))
        } else {
            addAll(listOf("-device", "ramfb"))
            // Read by our EDK2 build (QemuRamfbDxe) to create and select the desktop mode.
            addAll(listOf("-fw_cfg", "name=opt/vmable/resolution,string=${vm.display.width}x${vm.display.height}"))
        }
        addAll(listOf("-object", "vmable-bridge,id=wb,path=${File(run, "bridge.sock").absolutePath},refresh-ms=${1000 / vm.display.refreshHz.coerceIn(10, 144)}" +
            if (gpu3d) ",gl=on" else ""))
        addAll(listOf("-display", "none"))
        if (hw.vnc) addAll(listOf("-vnc", "127.0.0.1:0"))

        // ---- USB -------------------------------------------------------------------------------
        val ports = hw.usbPorts.coerceIn(4, 15)
        addAll(listOf("-device", "qemu-xhci,id=xhci,p2=$ports,p3=$ports"))
        addAll(listOf("-device", "usb-kbd,bus=xhci.0"))
        addAll(listOf("-device", "usb-tablet,bus=xhci.0"))
        addAll(listOf("-device", "usb-mouse,bus=xhci.0"))
        addAll(listOf("-device", "usb-vmable-touch,bus=xhci.0"))

        // ---- Storage ---------------------------------------------------------------------------
        // Empty PCIe hot-plug ports for USB drives attached later as fast NVMe disks (UsbController).
        QemuHotplug.PORTS.forEachIndexed { i, id ->
            addAll(listOf("-device", "pcie-root-port,id=$id,chassis=${QemuHotplug.FIRST_CHASSIS + i}"))
        }
        val discard = if (hw.diskDiscard) ",discard=unmap,detect-zeroes=unmap" else ""
        addAll(listOf("-drive",
            "file=${repo.diskFile(vm).absolutePath},if=none,id=sys,format=qcow2,cache=${hw.diskCache.qemu}$discard,aio=threads,l2-cache-size=8M"))
        addDisk(this, hw.diskBus, "sys", "VMABLE0001")
        hw.extraDisks.forEachIndexed { i, d ->
            val id = "disk$i"
            val fmt = if (d.path.endsWith(".qcow2")) "qcow2" else "raw"
            addAll(listOf("-drive", "file=${d.path},if=none,id=$id,format=$fmt,cache=${hw.diskCache.qemu}" +
                (if (d.readOnly) ",readonly=on" else "")))
            addDisk(this, d.bus, id, "VMABLE%04d".format(i + 2))
        }
        vm.installIso?.takeIf { hw.isoAtPowerOn && File(it).isFile }?.let { iso ->
            addAll(listOf("-drive", "file=$iso,if=none,id=cd,media=cdrom,readonly=on"))
            addAll(listOf("-device", "usb-storage,drive=cd,bus=xhci.0,removable=on"))
        }
        // Easy Install answers (autounattend.xml + guest tools) as a small read-only USB drive.
        File(repo.vmDir(vm.id), "unattend").takeIf { it.isDirectory && vm.installIso != null && hw.isoAtPowerOn }?.let { dir ->
            addAll(listOf("-drive", "file=fat:$dir,if=none,id=answers,format=raw,readonly=on"))
            addAll(listOf("-device", "usb-storage,drive=answers,bus=xhci.0,removable=on"))
        }
        // Linux guest tools (clipboard extension + installer), see GuestTools.
        GuestTools.dir(repo, vm).takeIf { GuestTools.wanted(vm) && it.isDirectory }?.let { dir ->
            addAll(listOf("-drive", "if=none,id=tools,format=raw,readonly=on,file.driver=vvfat,file.dir=$dir,file.label=${GuestTools.LABEL}"))
            addAll(listOf("-device", "usb-storage,drive=tools,bus=xhci.0,removable=on"))
        }
        vm.sharedFolder?.let { dir ->
            addAll(listOf("-drive", "file=fat:rw:$dir,if=none,id=share,format=raw"))
            addAll(listOf("-device", "usb-storage,drive=share,bus=xhci.0,removable=on"))
        }

        // ---- Network ---------------------------------------------------------------------------
        when (vm.network) {
            NetworkMode.USER_NAT -> {
                val netdev = StringBuilder("user,id=net0")
                if (hw.clipboardSync) {
                    // Clipboard channel: guest TCP 10.0.2.100:7777 -> chardev unix socket the app connects to.
                    addAll(listOf("-chardev", "socket,id=clip,path=${File(run, "clip.sock").absolutePath},server=on,wait=off"))
                    netdev.append(",guestfwd=tcp:10.0.2.100:7777-chardev:clip")
                }
                hw.portForwards.forEach { f ->
                    netdev.append(",hostfwd=${f.proto}:127.0.0.1:${f.hostPort}-:${f.guestPort}")
                }
                addAll(listOf("-netdev", netdev.toString()))
                val mac = hw.macAddress?.takeIf { it.matches(Regex("([0-9a-fA-F]{2}:){5}[0-9a-fA-F]{2}")) }
                    ?.let { ",mac=$it" } ?: ""
                when (vm.nic) {
                    NicModel.USB_RNDIS -> addAll(listOf("-device", "usb-net,netdev=net0,bus=xhci.0$mac"))
                    // ARM64 UEFI has its own virtio/e1000 drivers: no x86 PXE option ROM (QEMU would look for efi-*.rom)
                    NicModel.VIRTIO -> addAll(listOf("-device", "virtio-net-pci,netdev=net0$mac" + if (x86) "" else ",romfile="))
                    NicModel.E1000E -> addAll(listOf("-device", "e1000e,netdev=net0$mac" + if (x86) "" else ",romfile="))
                }
            }
            NetworkMode.NONE -> addAll(listOf("-nic", "none"))
        }

        // ---- Paravirtual helpers (Linux/BSD have the drivers built in) ---------------------------
        if (linuxLike) {
            addAll(listOf("-device", "virtio-rng-pci"))
            // Keyboard events in batches on an interrupt instead of one scancode per USB poll:
            // fast typing under TCG no longer outruns the guest. QEMU sends keys to whichever
            // keyboard was activated last, so usb-kbd still serves UEFI/GRUB until Linux loads
            // virtio_input, and takes over again after a reboot.
            addAll(listOf("-device", "virtio-keyboard-pci"))
            // Free page reporting: the guest hands unused RAM back, so Android does not push it into zram.
            addAll(listOf("-device", "virtio-balloon-pci,free-page-reporting=on,deflate-on-oom=on"))
        }

        // ---- Advanced --------------------------------------------------------------------------
        // Windows keeps the RTC in local time; Linux/BSD read it as UTC (with localtime Ubuntu in
        // Bangkok ran 7 h ahead).
        addAll(listOf("-rtc", "base=${if (linuxLike) "utc" else "localtime"},clock=host"))
        addAll(listOf("-qmp", "unix:${File(run, "qmp.sock").absolutePath},server=on,wait=off"))
        addAll(listOf("-serial", if (hw.serialLog) "file:${File(run, "serial.log").absolutePath}" else "null"))
        if (hw.qemuDebugLog) addAll(listOf("-d", "guest_errors,unimp", "-D", File(run, "qemu-debug.log").absolutePath))
        addAll(listOf("-pidfile", File(run, "qemu.pid").absolutePath))
        add("-no-user-config")
        add("-nodefaults")
        addAll(splitArgs(hw.extraArgs))
    }

    private fun addDisk(list: MutableList<String>, bus: DiskBus, drive: String, serial: String) {
        when (bus) {
            DiskBus.NVME -> list.addAll(listOf("-device", "nvme,drive=$drive,serial=$serial"))
            DiskBus.VIRTIO -> list.addAll(listOf("-device", "virtio-blk-pci,drive=$drive,serial=$serial"))
            DiskBus.USB -> list.addAll(listOf("-device", "usb-storage,drive=$drive,bus=xhci.0"))
        }
    }

    /** Expert mode: split extra QEMU arguments on whitespace, honouring "double quotes". */
    fun splitArgs(s: String): List<String> {
        val out = mutableListOf<String>()
        val cur = StringBuilder()
        var quoted = false
        for (c in s) {
            when {
                c == '"' -> quoted = !quoted
                c.isWhitespace() && !quoted -> if (cur.isNotEmpty()) { out += cur.toString(); cur.clear() }
                else -> cur.append(c)
            }
        }
        if (cur.isNotEmpty()) out += cur.toString()
        return out
    }
}

/** Spare PCIe root ports created at boot so disks can be hot-plugged into a running VM. */
object QemuHotplug {
    val PORTS = listOf("hp0", "hp1")
    const val FIRST_CHASSIS = 20
}
