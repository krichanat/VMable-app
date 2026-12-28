# VMable: technical overview (28 December 2026, version 0.1.16)

VMable runs systems in two ways. **Native Ubuntu** (part 1) is the app's purpose. **VM mode** (parts 2 to 4) is parked.
The [README](../README.md) introduces both; this page has the details that a developer looks up.

## 1. Native Ubuntu

**From start to desktop**
1. `VmService` (a foreground service) calls `LinuxSession.run()`, which starts `libvmrun.so --root files/u ... vmable-session`.
2. `vmable-session` describes the virtual devices in `/sys` and `/run` (`vmable-devices`) and starts a system and a session D-Bus.
3. It prints `@ready`. The app joins both buses as logind, GDM, UPower and the others, and answers with the keyring's password.
4. Updates that were prepared with "Restart & Update" are installed now, if there are any (`@update N`).
5. PipeWire, sound, camera, CUPS and the memory guard start, then gnome-shell with `libvmable-kms.so`.
6. At the end the script stops everything that is left in its session. An end that nobody ordered opens the log page (`StopReports`).

**Where things are on the device** (inside the app's private `files/`)

| Path | Contents |
|---|---|
| `u/` | Ubuntu's `/` |
| `u/.vmable/` | vmrun's own: files with several names (`links/`), stand-ins for `/proc`, the disk's size (`disk`), `drives/`, `panel-rate` |
| `u.new`, `u.old` | An Ubuntu that is being unpacked or deleted |
| `disks/ID`, `disks/ID.space` | A disk the user made, and the space that is kept free for it |

**Sockets between Ubuntu and the app** (below `u/`)

| Path | Between |
|---|---|
| `/dev/dri/card1`, `/dev/input/event*` | `native/kms` and `cpp/screen.cpp` |
| `/run/vmable/sound` | `native/sound` and `cpp/sound.cpp` |
| `/run/vmable/camera` | `native/camera` and `cpp/camera.cpp` |
| `/run/vmable/decoder`, `/run/vmable/encoder` | `native/decoder`, `native/encoder` and the files of the same name in `cpp/` |
| `/run/dbus/system_bus_socket`, `/run/user/UID/bus` | Ubuntu's D-Bus and `linux/DBus.kt` |

The messages are in the header files of the folders in `native/`; both sides include the same ones.

**Shape of the screen.** `PanelMode.of()` turns Android's display into a mode, upright or wide, and leaves out up to 16 lines of
the long side where the two sides have no useful common divisor (720x1604 becomes 720x1600). When the window changes its shape,
`Server::reshape()` changes the shared description of the output and sends a hotplug event, and `vmable-kms.c` makes a new list
of modes. The EDID has another serial number when upright, so GNOME keeps settings for each orientation.

**Refresh rate.** 60 Hz after 3 s without input, 120 Hz (or what the panel has) from the first touch. GNOME's Power Saver keeps 60.

**Login.** The login page is GNOME's own lock screen over a desktop that is already loaded. GNOME offers one only when it finds
`org.gnome.DisplayManager`, so `DisplayManager.kt` plays GDM and gives it a private D-Bus connection for each attempt. `Password.kt` sets the
password with Ubuntu's `chpasswd` and checks it with `unix_chkpwd`. `login.js` in our GNOME extension keeps the on-screen keyboard alive while locked.
Suspend (`Rest.kt`) locks, stops all of Ubuntu's programs with `SIGSTOP`, and lets go of the wake lock.

**Pen.** `InputRouter.kt` decides: a finger in ordinary programs, or the virtual device "VMable Pen" (`Pen.kt`, `VK_PEN` in `native/kms`), which is
a drawing tablet to libinput. `drawing.js` tells the app whether the window in front is a program for drawing, by its categories and name.
The barrel of an OPPO Pencil 2 Pro is a Bluetooth mouse that sends one wheel notch per slide; `PenSlide.kt` turns that into a short glide with
Android's `OverScroller`.

**Batteries of other devices.** `Bluetooth.kt` reads them with `BluetoothDevice.getBatteryLevel()`, which is hidden from the SDK, and with the
broadcast that Android sends when a level changes. `Power.kt` offers them as UPower devices. Where Android refuses, they are just missing.

**Set-up.** `UbuntuSetup.kt` reads the ISO and its squashfs layers without mounting them (`SquashFs.kt`), adds `parts.tar`, and runs
`vmable-setup`, which ends with `dpkg --verify`. After an update of the app, `refresh()` brings our newer files into an Ubuntu
that exists.

## 2. VM mode: architecture

**Folders**
| Folder | Contents |
|---|---|
| `android/` | Android app (Gradle). `engine/` starts QEMU and manages VMs, `linux/` is native Ubuntu, `ui/` is Compose screens, `input/` handles touch/key mapping, `host/` watches temperature and performance, `usb/` passes USB disks through, `cpp/` is JNI (display bridge, USB disk) |
| `android/app/src/main/jniLibs/arm64-v8a/` | Prebuilt binaries: `libqemu.so` (qemu-system-aarch64), `libqemux86.so`, `libqemuimg.so`, `libvirgl_render_server.so`, and `libvmrun.so` for native Ubuntu |
| `qemu/` | QEMU source tree with the VMable patches (the `ui/vmable-bridge.c` display bridge, virtio-gpu, HID, etc.) |
| `patches/` | Patches against upstream: `qemu-10.2.1-vmable.patch`, `virglrenderer-1.2.0-vmable.patch`, `edk2-vmable.patch`, `libslirp-4.9.1-vmable.patch` |
| `scripts/` | Build scripts (`build-qemu.sh`, `build-gpu.sh`, `build-firmware.sh`, ...) and PC test scripts |
| `firmware/` | EDK2 UEFI for aarch64 (code/vars) |
| `guest/` | Unattended setup files for Windows and Ubuntu (`guest/linux/user-data` = autoinstall) |
| `claude_auto_install.md`, `skills/` | Instructions for Claude, for people who install or set up VMable |

**Languages / frameworks**
- App: Kotlin 2.4 + Jetpack Compose with Material 3 (Expressive). AGP 9.5.3, minSdk 33, targetSdk 37.
- Native: C++ (NDK r29), linked through JNI. Handles the display (EGL/GLES + AHardwareBuffer) and input.
- QEMU / virglrenderer patches: C.
- Build and test scripts: Bash and Python.

**QEMU:** 10.2.1, patched, cross-compiled for Android arm64, and run as `libqemu.so`. GPU support comes from virglrenderer 1.2.0, with Venus/Vulkan running in `libvirgl_render_server.so`.

**How it is launched:** `QemuCommand.kt` builds the argument list, and `VmService` (a foreground service) runs it as a separate process. Command line for an Ubuntu VM (sizes and counts come from its settings):
```
-M virt,highmem=on,gic-version=3,virtualization=off,memory-backend=ram
-object memory-backend-memfd,id=ram,size=3072M,share=on
-accel tcg,thread=multi,tb-size=512  -cpu cortex-a76,midr=0x411fd040  -smp 6  -m 3072M
-drive if=pflash,...edk2-code.fd (ro)  -drive if=pflash,...vars.fd
-device virtio-gpu-gl-pci,venus=on,blob=on,hostmem=1024M,xres=1496,yres=1060
-object vmable-bridge,path=.../bridge.sock,refresh-ms=16,gl=on  -display none
-device qemu-xhci + usb-kbd, usb-tablet, usb-mouse, usb-vmable-touch
-drive disk.qcow2 (cache=writeback, aio=threads, discard=unmap, l2-cache-size=8M) -device nvme
-drive vvfat VMABLETOOLS (guest tools) -device usb-storage
-netdev user (+guestfwd clipboard) -device virtio-net-pci
-device virtio-rng-pci  -device virtio-keyboard-pci  -device virtio-balloon-pci,free-page-reporting=on,deflate-on-oom=on
-rtc base=utc,clock=host  -qmp unix:qmp.sock  -serial file:serial.log  -nodefaults
```

**Backend:** **TCG** (multi-threaded, one thread per vCPU). KVM is not available because Android does not let apps use `/dev/kvm` without root.

**Boot:** **UEFI** (EDK2 aarch64, patched) → GRUB → Linux.

## 3. VM mode: at run time
- **Host CPU:** ARM64 (Snapdragon 8 Gen 3: 1× Cortex-X4, 5× A720, 2× A520), 8 cores.
- **Guest CPU:** ARM64, emulated as `cortex-a76` with 6 vCPUs. A76 has no pointer authentication and no SVE, which makes TCG faster. Linux gets another chip number (`midr`), or it would work around the A76's faults with costly TLB flushes.
- **VM RAM:** 3 GB in a memfd backend. virtio-balloon with free-page-reporting returns unused RAM to Android.
- **Virtual disk:** qcow2 on NVMe (`aio=threads`, writeback cache, 8 MB L2 cache, discard/unmap). Real USB disks connect as NBD and then hot-plug as NVMe.
- **Display / graphics:** virtio-gpu-gl with virgl (OpenGL) and Venus (Vulkan) on the tablet's Adreno 750.
  - The guest frame goes through `vmable-bridge` as a GL texture to an AHardwareBuffer, which the app draws on a SurfaceView.
  - The frame is copied only on changes, and the guest waits for an ACK from the app.
- **Input:**
  - Touch: a custom `usb-vmable-touch` device (USB HID multi-touch, 10 points).
  - Mouse: `usb-tablet` (absolute) and `usb-mouse` (relative).
  - Keyboard: `usb-kbd` (for UEFI/GRUB) and `virtio-keyboard` (inside Linux).
  - The app sends events through a unix socket to QEMU.

**Speed of an Ubuntu VM on the OPPO Pad 3 Pro** (25 December 2026, after the last round of work)

| | Before | After |
|---|---|---|
| Start to desktop | 8 min 8 s | 3 min 42 s |
| Frames per second on the screen (glxgears) | 9 to 10 | 14 to 20 |

What helped: TLB flushes that skip virtual CPUs that do not need them, a larger jump cache, vector instructions done with NEON
(`target/arm/tcg/vmable_neon.c`), and a lighter guest. It stays slow because every instruction is translated.

**Known:** after the boot the screen can stay black until the display page is opened again. The cause is not known.
`virtio_input_hid_handle_status: unknown type 20` in QEMU's log is harmless.

## 4. Main device
| Item | Value |
|---|---|
| Device | OPPO Pad 3 Pro (OPD2402) |
| Android | 17 (API 37) |
| Kernel | 6.1.157-android14-11 (GKI) |
| SoC | Qualcomm Snapdragon 8 Gen 3 (SM8650, "pineapple") |
| RAM | 12 GB (MemTotal 11.8 GB) |
| GPU | Adreno 750, OpenGL ES 3.2 / Vulkan 1.3, driver V@0762.49 |
