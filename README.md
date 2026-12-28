<img src="docs/images/icon.svg" width="96" alt="">

# VMable

**The real Ubuntu Desktop 26.10, running directly on an Android tablet or phone. No root, no virtual machine.**

VMable is an Android app. It downloads the official Ubuntu Desktop image for ARM64, unpacks it, and runs its programs as
ordinary processes of the app, on Android's own kernel. GNOME draws with the device's GPU, so the desktop runs at native
speed. The app stands in for what Ubuntu expects from a PC and Android does not give: a screen, input devices, sound,
cameras, battery, Wi-Fi, Bluetooth, drives.

The app can also run Windows and other systems in an emulated machine ([VM mode](#vm-mode)). That is much slower and is not
being worked on at the moment.

> **Status: experimental, version 0.1.16.** Made and tested on one tablet first, the OPPO Pad 3 Pro. See
> [Devices](#devices) and [Known limits](#known-limits).

[ภาษาไทย](#ภาษาไทย) · [What works](#what-works) · [Install](#install) · [How it works](#how-it-works) ·
[Security](#security) · [Known limits](#known-limits) · [Build](#build) · [Develop and test](#develop-and-test) ·
[Repository](#repository) · [Licenses](#licenses)

---

## ภาษาไทย

VMable คือแอป Android ที่เอา **Ubuntu Desktop 26.10 ตัวจริง** มารันบนแท็บเล็ตหรือมือถือโดยตรง **ไม่ต้อง root และไม่ใช่ VM**
โปรแกรมของ Ubuntu รันเป็น process ของแอปบน kernel ของ Android เลย จึงใช้ CPU และ GPU ได้เต็มความเร็ว

**ต้องมี:** Android 13 ขึ้นไป, ชิป Snapdragon ที่มี GPU Adreno ซีรีส์ 600 ขึ้นไป, ที่ว่างประมาณ 10 GB
ส่วน GPU Mali อยู่ในขั้นทดลอง ลองแล้วเครื่องเดียวคือ OPPO Pad 3 ใช้ได้แต่ **ยังไม่ลื่นเท่าที่ควร** ([ผลทดสอบ](#oppo-pad-3-test-results)) ต้องใช้ v0.1.3 ขึ้นไป

**วิธีลงที่ง่ายที่สุด:** ลากไฟล์ [`claude_auto_install.md`](claude_auto_install.md) ใส่ [Claude Code](https://code.claude.com/docs) บนคอม
มันจะบอกว่าต้องเสียบสายตอนไหนและกดอะไร แล้วลงให้จนเข้าหน้า Ubuntu มีไฟล์แบบนี้สำหรับลงแอป แต่งหน้าตา และ calibrate ซูมด้วย ([ทั้งหมด](skills/README.md))

**ทำอะไรได้บ้าง:** ดู[รายการฟังก์ชันทั้งหมด](docs/features.md) แยกเป็นสิ่งที่ใช้ได้ สิ่งที่สร้างเอง และสิ่งที่ทำให้ทำงานร่วมกับ Ubuntu

**ลงเอง**
1. ลง APK จากหน้า [Releases](https://github.com/krichanat/VMable-app/releases) แล้วเปิดแอป กด **ติดตั้ง Ubuntu** เลือกขนาดดิสก์กับแอปที่อยากได้ แล้วกด **ดาวน์โหลด**
2. แอปโหลดไฟล์ทางการของ Ubuntu (4.6 GB) ตรวจ SHA-256 แตกไฟล์ และตรวจทุกแพ็กเกจให้เอง
3. กด **เริ่ม**
4. ถ้า Ubuntu ปิดเองภายในหนึ่งนาที ให้เปิด **"Disable child process restrictions"** ในตัวเลือกนักพัฒนาของ Android
   (Android จำกัดแอปละ 32 โปรแกรมย่อย แต่ Ubuntu ใช้ราว 60)

**ท่านิ้ว:** แตะค้างแล้วปล่อย = คลิกขวา, แตะค้างแล้วลาก = ย้ายของหรือลากคลุม, แตะแล้วแตะซ้ำลาก = เลือกข้อความ,
สองนิ้วเลื่อน = ล้อเมาส์, สามนิ้วแตะ = ย้อนกลับ, สามนิ้วขึ้น = ดูทุกหน้าต่าง, สามนิ้วซ้าย/ขวา = เปลี่ยนเดสก์ท็อป

**ปากกา:** ลากเพื่อเลื่อน แตะเพื่อคลิก กดปุ่มปากกาค้างแล้วลากเพื่อคลุมดำ ในโปรแกรมวาดหรือจดจะเป็นเมาส์ปากกาที่มีแรงกด ปรับได้ใน การตั้งค่า > การควบคุม

**รหัสผ่าน:** ตอนแรก Ubuntu เปิดเข้าได้เลย ตั้งรหัสได้ใน การตั้งค่า > ล็อกอินและหน้าจอล็อก แล้วจะมีหน้า login ส่วนนี้[ยังทดสอบไม่ครบ](#known-limits) สำรองไฟล์สำคัญก่อนตั้ง

หมุนเครื่องได้ จอ Ubuntu เปลี่ยนเป็นแนวตั้งหรือแนวนอนเต็มจอตามให้ แอปมีทั้งภาษาไทยและอังกฤษ และไม่มีโฆษณา

---

## What works

| | |
|---|---|
| **Desktop** | GNOME on Wayland with the GPU (OpenGL and Vulkan). 120 Hz while it is touched, 60 Hz when nothing moves |
| **Rotation** | Turning the device makes Ubuntu's screen upright or wide, always filling it. On a narrow screen the top bar rearranges itself |
| **Touch** | Right-click, drag, scroll wheel, Back and zoom with fingers, plus three-finger gestures. A real mouse works too |
| **Keyboard** | Android's on-screen keyboard (any language, as text), GNOME's own one, or a real keyboard |
| **Language** | Ubuntu speaks English at first. VMable has a list of about 50 languages for it, and downloads what the chosen one needs from Ubuntu's archive |
| **Second screen** | A monitor that Android reports becomes a second GNOME screen |
| **Sound** | Speaker and microphone through PipeWire. GNOME's volume and Android's are the same |
| **Cameras** | Front and back, up to 1080p at 30 fps, for GNOME Camera, Chrome and OBS. On GNOME Camera's picture: zoom buttons, a zoom ring, pinch, a tap for focus and light, a slide for brightness, a hold that locks both, smooth changes from lens to lens, and its shape (4:3 at first, 16:9, 21:9, 1:1; upright when the device is). Photos at every zoom from 0.6 times on can be made sharper by a network on the device, on its GPU or on a tried NPU (optional, downloaded). It zooms 10 times, further with a telephoto lens, and up to 200 or, for fun, 500 times as an experiment, with the front camera as well; other lenses, if Android lets apps have them, are cameras of their own |
| **Video chip** | Decoding for Chrome (H.264, VP9, AV1) and VLC (also HEVC). H.264 encoding for OBS and GNOME's screen recorder |
| **System menus** | Battery (also of the Bluetooth keyboard, pen, headphones and speakers that report it to Android), power mode, brightness, Wi-Fi, Bluetooth, location, airplane mode, time and host name |
| **Software** | `apt`, `sudo`, GNOME Software, Flatpak from Flathub, updates with "Restart & Update" |
| **Storage** | A size for Ubuntu's disk, more disks beside it, USB drives, memory cards and the files of Android itself (drive "Android") in Files |
| **With Android** | Shared clipboard (text and pictures), one brightness and one Do Not Disturb for both (once you allow each in Settings, Integration), notifications both ways, music controls both ways, "Share" from any Android app to Ubuntu, files and links from Ubuntu to Android's apps, and, with a button on the Apps page, Android's apps in GNOME's list. The other switches are in Settings, Integration |
| **Pen** | In programs for drawing and handwriting a drawing tablet: pressure, tilt, hovering, the eraser and the buttons. In all others it scrolls and taps like a finger; with its button held, dragging selects and a tap right-clicks. A slide on the barrel of an OPPO Pencil 2 Pro moves the page |
| **Login** | Log Out, Lock and Suspend in GNOME's power menu, and a password if you want one: GNOME's login page then asks for it at the start, after Log Out and after a lock. Automatic login and the lock screen have switches in Settings, Login and lock screen. Not fully tested yet, see [Known limits](#known-limits) |
| **Printing** | CUPS, and network printers that announce themselves |
| **Screen off** | Ubuntu rests like a closed laptop, unless it plays sound, downloads, computes, or was asked not to |

The app installs these with one tap, each from its maker or from Ubuntu's own archive: GNOME Software, Google Chrome, Camera,
WPS Office, OBS Studio, Trayscale (Tailscale), Kdenlive, RustDesk, Hugin, Xpano, Visual Studio Code, Claude, Antigravity, Android Studio,
Git, ghq, rustup, adb, scrcpy, yt-dlp, Starship, fastfetch. The bin on a card uninstalls the program again and keeps its files in
your home folder.
Google makes Android Studio for Linux on PC processors only. The app replaces its Java and four native libraries with JetBrains'
ones for ARM, so that projects open; the tools that build an app (aapt2 and others) exist for PC processors only.

The **Customize** page has pointers, icons and GNOME extensions, with pictures. They come from their makers' releases on GitHub and
from extensions.gnome.org, always in the newest version, and are updated once a day if that is wanted. Coverflow Alt-Tab and GSConnect have a **Fix** button there, for bugs in
their own versions.

**Numbers from the OPPO Pad 3 Pro** (single measurements, December 2026):

| | Native Ubuntu | Ubuntu in VM mode |
|---|---|---|
| From start to desktop | about 4 s | about 3 min 40 s |
| Frames per second on the screen | 60 in the first measurement; the panel now goes to 120 Hz | 14 to 20 (glxgears) |

## Devices

| Needs | Why |
|---|---|
| Android 13 or newer, ARM64 | `minSdk` is 33 |
| Qualcomm **Adreno 600 series or newer** | The GPU driver is Mesa's for Adreno. There is none here for PowerVR or Xclipse; the app says so before it downloads anything |
| or an Arm **Mali**: experimental | Drawing goes through Android's own Vulkan driver. Tried on one device only, and not as smooth as it should be. From version 0.1.3 on |
| About 10 GB free | 4.6 GB image, deleted again after the set-up, and about 4 GB for Ubuntu. Apps come on top |

| Device | State |
|---|---|
| OPPO Pad 3 Pro, model **OPD2402** (Snapdragon 8 Gen 3, Android 17) | **Stable**. Main device |
| Xiaomi Pad 6, model **23043RP34G** (Snapdragon 870, Android 14, Linux 4.19) | **Stable**, once Android's limit on child processes is off (see [Install](#install)). Touch gestures, keyboard, sound, cameras, battery life and long use not tested yet |
| OPPO Reno 16 5G, model **CPH2865** (global, Snapdragon 7 Gen 4, Android 17) | **Stable**. Sound and cameras tested. It gets hot. Long use and battery life not measured yet. Only this model: the Chinese one has a Mali GPU and has not been tried |
| OPPO Pad 3, model **OPD2406** (Dimensity 8350, Mali-G615 MC6, 8 GB, Android 16) | **Experimental: it works, but is not as smooth as it should be yet.** GNOME draws with the Mali; animations still drop frames. See the [test results](#oppo-pad-3-test-results) |

### OPPO Pad 3: test results

25 December 2026, development build shortly before 0.1.3, screen 2800x2000. A frame is late when the panel had to
show the one before it for too long; fewer is better. Short runs of a few seconds, with gestures played by a script.

| Test | Panel | Late frames |
|---|---|---|
| Opening and closing the app grid, 7 runs | 60 Hz | 4.5 to 11.3 % (23 to 30 % in the first version that drew) |
| Scrolling the list in Settings, 3 runs | 60 Hz | 5.5 to 6.5 % |
| Three fingers up and down, 1 run | 120 Hz | 15.4 % |

- Single frames still take 50 to 118 ms, which can be seen as a hitch. The first animations after the start are the worst.
- Battery at 33.5 to 33.9 °C during these short tests.
- Memory is tight with 8 GB: about 1.8 GB was available with the desktop and Settings open, and Android's memory reclaim takes
  time from the fast cores.
- Android has ended the whole session once for its child processes. The switch in [Install](#install) is needed here too.
- The GPU load in Resources counts Ubuntu's own work only.
- **Not tested:** Chrome, games, video, cameras, long use, heat and battery life.

## Install

### With Claude

Drag [`claude_auto_install.md`](claude_auto_install.md) into [Claude Code](https://code.claude.com/docs) on a computer. It checks whether the
device can run VMable, says when to plug the cable in and what to tap, installs everything, starts Ubuntu, and suggests what to add.
There are [more files like it](skills/README.md) for apps, themes, the camera, updates and problems.

### By hand

1. Install the APK from the [Releases](https://github.com/krichanat/VMable-app/releases) page. The notes there have its SHA-256.
2. Open VMable and tap **Install Ubuntu**. Pick the size of Ubuntu's disk and the apps to add, then **Download**.
3. Wait for the download, the check of its SHA-256, the unpacking, and `dpkg --verify` over all packages.
4. Tap **Start**. Android asks for the microphone, cameras, location and Bluetooth when something in Ubuntu first needs them.

**If Ubuntu stops within a minute**, Android has ended it for having more than 32 child processes; the desktop has about 60.
Turn on **"Disable child process restrictions"** in Android's developer options. When Ubuntu stops by itself, VMable opens a
page with the reason and the log, and a button that copies it.

**Removing or replacing the app:** uninstalling VMable deletes Ubuntu and all files in it. Installing a newer APK over it keeps them.

**Useful switches**

- *Three fingers:* if the device has three-finger gestures of its own (a screenshot, for instance), turn them off in Android.
- *Work with the screen off:* some makers freeze apps soon after the screen goes dark. VMable's display settings have a switch
  that takes it out of Android's battery optimisation.
- *Drive "Android" and USB drives:* Android only shows them to apps that may manage all files. Every program in Ubuntu can then read and change them. The Storage page leads to that permission.

### Fingers

| Do | Get |
|---|---|
| Touch and hold, then lift | Right-click |
| Touch and hold, then drag | Move things, or select with a box |
| Tap, touch again and drag | Select text |
| Slide two fingers | Mouse wheel |
| Tap with three fingers at once | Back |
| Spread or pinch | Zoom, also the camera on GNOME Camera's picture |
| Three fingers up / down / sideways | All windows / windows of this program / next desktop |

The small button on the desktop opens a toolbar with keyboards and input modes. *Hidden* leaves nothing of VMable on the screen
and uses GNOME's keyboard. *Capture* gives connected mice and keyboards to Ubuntu alone.

### Pen

| Do | Get |
|---|---|
| Drag / tap | Scroll / click, as with a finger |
| Hold the pen's button and drag / tap | Select / right-click |
| Slide on the barrel (OPPO Pencil 2 Pro) | The page moves by a fixed length: the pen tells the direction only, not how far the finger went |
| Draw in a program for drawing or handwriting, such as Krita or Xournal++ | Strokes with pressure and tilt |

*Settings, Input, Pen* can keep the pen a finger or a drawing tablet in every program, and sets how far a slide goes.

### Keyboard and touchpad

A touchpad on a keyboard cover is a real touchpad in Ubuntu: GNOME sets its speed, two fingers scroll and three fingers open the
overview or change the desktop. With the pointer on a title bar, two fingers move the window. How far two fingers scroll: `gsettings set org.gnome.desktop.peripherals.touchpad scroll-speed 0.1` (the default). The pointer then stays in Ubuntu, so tap VMable's button with a finger. Alt+Tab goes to Ubuntu
(Android 16 QPR1 or newer), and a Back key on such a keyboard is Esc.

**Zones on the touchpad (experimental)** (*Settings > Touchpad zones*): parts of the touchpad that do what you choose. Paint a zone of any shape with your
fingers on the real touchpad, see the trails and correct them with the eraser, then tap the screen. Or add a rectangle or circle and set it to half a millimetre. For one to four fingers each, a tap, two taps, a hold and a slide in
each direction can scroll, change volume, brightness or zoom, run one of 182 commands of GNOME, press your own key combination or open a program. One tap opens no
program, since it happens by accident. What you leave empty works as always, a zone can belong to some programs only, and it can
switch off what you do not want there. The switch is also in Ubuntu's quick settings, with one for each zone.

### Mobile data

Ubuntu's top bar draws the signal the way ColorOS does: bars for the first SIM, dots under them for the second, and, when the device is not on Wi-Fi, 5G+, 5G, 4G, 3G or 2G over two arrows for data. The operator's name stands under Mobile in the quick settings, and the menu there adds the strength in dBm and, where the modem tells it and VMable may use the location, about how far away the mast is.

## How it works

```mermaid
flowchart TB
  subgraph app["VMable, an ordinary Android app"]
    subgraph ubuntu["Ubuntu's programs, unmodified"]
      shell["gnome-shell"]
      progs["Chrome, Files, Terminal ..."]
      pw["PipeWire"]
    end
    vmrun["vmrun<br/>makes a directory look like /"]
    mesa["Mesa<br/>OpenGL and Vulkan"]
    kms["vmable-kms<br/>pretends to be a graphics card"]
    cpp["C++ side<br/>screen, input, sound, camera, video"]
    kt["Kotlin side<br/>answers on D-Bus as system services"]
  end
  android["Android: kernel, SurfaceFlinger, AAudio, Camera2, MediaCodec"]
  shell --> kms --> cpp
  progs --> mesa
  shell --> mesa
  pw --> cpp
  progs <--> kt
  shell <--> kt
  ubuntu -. every system call that needs help .-> vmrun
  vmrun --> android
  mesa --> android
  cpp --> android
  kt --> android
```

### Running the programs: `vmrun`

An Android app may not `chroot`, mount, or create namespaces. [`native/vmrun`](native/vmrun/vmrun.c) does without. It loads an
Ubuntu program into memory itself and installs a seccomp filter. System calls that contain a path, or that Android refuses,
trap into vmrun's handler, which makes them with the right path (`/usr/bin` becomes the app's `files/u/usr/bin`) or answers
them in another way. All other calls go straight to the kernel at full speed. There is no ptrace and no emulation.

It also covers what else is missing: hard links, device events, the list of network interfaces, newer terminal requests, the
size of a disk, and calls that older kernels lack.

### The picture: `vmable-kms` and `screen.cpp`

gnome-shell believes it drives a graphics card with two outputs.
[`native/kms`](native/kms/vmable-kms.c) is preloaded into it and turns the card's requests into messages to
[`screen.cpp`](android/app/src/main/cpp/screen.cpp). The buffers are Android's own (`AHardwareBuffer`): the GPU draws into them
and Android's compositor shows them, so no frame is copied. Android's vsync goes back as page flip events and paces GNOME.

When the device is turned, the app gives the card a new shape and reports a hotplug, as if another monitor had been connected.
GNOME switches in about a quarter of a second and remembers its settings for each orientation.

### The GPU: Mesa

Ubuntu's Mesa expects Linux's Adreno driver; Android devices have Qualcomm's (`/dev/kgsl-3d0`). VMable builds Mesa's freedreno
(OpenGL) and Turnip (Vulkan) for that one, with the patches in [`native/mesa`](native/mesa). It is built for plain ARMv8.0,
so that processors of the lower classes can run it.

KGSL sets the GPU's clock by how busy it was, too late for work that comes in short bits. Qualcomm's driver runs such work at
full speed; Turnip here asks for the highest clock too, but only for submissions that compute and draw nothing. On the OPPO Pad 3
Pro that took such work from about 9 ms to 2.1 ms, as on Android ([`gpubench`](native/bench/gpubench.c)). It costs power while it
lasts; `TU_KGSL_SAVE_POWER=1` before a program turns it off.

A Mali has no such driver here. There, Mesa's Zink turns OpenGL into Vulkan and Venus sends that through a socket to a server in
the app (virglrenderer, [`GpuServer.kt`](android/app/src/main/java/com/vmable/dev/linux/GpuServer.kt)), which calls Android's own
Vulkan driver.

### Sound, cameras, video

| Part | In Ubuntu | In the app |
|---|---|---|
| Speaker, microphone | `native/sound`, a PipeWire driver | `sound.cpp`, AAudio, which sets the pace |
| Cameras | `native/camera`, PipeWire sources | `camera.cpp`, Camera2 |
| Decoding | `native/decoder`, a VA-API driver and a VLC plug-in | `decoder.cpp`, MediaCodec; `gpucopy.cpp` copies with the GPU |
| Encoding | `native/encoder`, plug-ins for OBS and GStreamer | `encoder.cpp`, MediaCodec |

### System services

There is no systemd. [`vmable-session`](native/guest/usr/local/bin/vmable-session) starts D-Bus, PipeWire and GNOME. The app
then joins Ubuntu's buses with a small D-Bus implementation of its own ([`DBus.kt`](android/app/src/main/java/com/vmable/dev/linux/DBus.kt))
and answers for the services that need a real PC: logind, GNOME's login manager, UPower, power profiles, NetworkManager, BlueZ, GeoClue, UDisks2,
polkit, RealtimeKit, Accounts, and the ones for host name, time and language. What Android lets no app do, such as joining a
Wi-Fi network, opens Android's own panel on top of the desktop.

### What is changed in Ubuntu

**No file of an Ubuntu package is modified.** VMable adds its own under `/usr/local`, `/opt/vmable` and `/etc`, and a few
plug-ins (OBS, VLC, GStreamer) under names that no package uses. The set-up ends with `dpkg --verify`, which compares every file with its package, and the app shows the
result. Left out are the kernel's modules and firmware, the boot files and snapd.

## Security

- **Android's app sandbox is the wall.** All of Ubuntu lives inside it, with the permissions of one ordinary app. It cannot reach
  other apps or the system.
- **Inside Ubuntu there are no walls.** Everything runs as the same Android user. `sudo` asks for no password, even if Ubuntu has one, and gives no real
  power; it only makes programs believe they are root. polkit always says yes.
- **The sandboxes of Chrome and Flatpak are weaker than on a PC.** Android allows no namespaces. vmrun and the stand-in for
  `bwrap` ([`native/box`](native/box/bwrap.c)) *tell* a program that it is locked in, and show it other files. Its system call
  filter is real; separate processes, network and files are not. Install only programs you trust.
- **Downloads:** the Ubuntu image and WPS Office are pinned by SHA-256 in the source. Other packages come from signed archives.
- **The password of Ubuntu** (optional) is a normal Linux one: a hash in `/etc/shadow`, checked by Ubuntu's own `unix_chkpwd`. It
  keeps people out of the desktop while the device is unlocked. It does not encrypt the files; Android does that.
  Whoever can unlock the device can remove it in the app, which is also the way out if you forgot it.
- **Passwords** that programs save are in GNOME's keyring. It opens with a random password that is encrypted with a key from
  Android's key store.
- VMable has no ads and sends no usage data.

## Known limits

**Android does not allow it, or the kernel lacks it**

- Snaps, FUSE, mounting anything, network ports below 1024.
- Turning Wi-Fi or Bluetooth on or off without Android asking; putting the device to sleep (Suspend stops Ubuntu's programs, and Android
  darkens the screen in its own time); the Home and Power buttons.
- Formatting or partitioning a drive, and drives that Android itself cannot read, such as ext4.
- GPU clock and load in system monitors.

**Not done yet**

- Smooth animations on Mali GPUs ([results](#oppo-pad-3-test-results)). Other GPUs than Adreno and Mali do not work at all.
- HEVC decoding in Chrome; cameras for programs that only know V4L2.
- Formatted text in the shared clipboard, and answering a message from GNOME's notification: its notifications have no text field.
- `df` does not list the extra disks unless it is given their path.

**Written, but not tried with the real thing:** turning the device by hand, a physical printer, a USB stick
or SSD, a pen in a drawing program, its buttons, the batteries of headphones and speakers.
The replacements used so far were simulated displays, a printer simulator, simulated pen strokes, and the device's own storage.

**Tried in part:** the password. A wrong one, locking, logging out and Suspend were tried on the device. Not tried since the last change:
signing in with the right password, changing or removing it in the app, automatic login, and locking together with Android. Back up
important files before you set one.

**Tried in part:** the pen. What the OPPO Pencil 2 Pro sends was measured with the real one; scrolling with its tip and barrel was only
tried with simulated input since then.

**Tried in part:** a monitor on a cable. GNOME sees it as a separate second screen, but behind it was a capture card that showed only
black, so nobody has seen the picture yet.

## VM mode

The *VMs* page runs whole systems in QEMU 10.2.1: Windows 10 and 11, several Linux distributions and FreeBSD, for ARM64 or x64.
Android gives apps no hardware virtualisation, so the processor is emulated and everything is slow. A Windows desktop starts and
can be used with patience; this mode is parked in favour of native Ubuntu.

It has UEFI with Secure Boot, a TPM 2.0, virtio-gpu with OpenGL and Vulkan, a ten-finger touch device, USB passthrough, a fast
path for USB drives, and unattended Windows installation. QEMU is compiled for ARMv8.4 with `i8mm`, so older and smaller
processors cannot run this mode. Details: [`docs/tech-overview.md`](docs/tech-overview.md).

## Build

> **A fresh clone does not build by itself yet.** The parts for Ubuntu need `vm/native/sysroot`, `vm/native/rootfs`,
> `vm/native/apt`, `tools/host` and `tools/venv`, which were put together by hand and are not in Git. There is no script for
> them yet.

**Tools:** Linux on x86-64, JDK 21, Android SDK 37, NDK 29.0.14206865, meson, ninja, lld.

```bash
export ANDROID_HOME=/path/to/Android/Sdk

scripts/build-vmrun.sh             # the loader, into jniLibs
scripts/build-ncnn.sh              # runs the camera's network on the GPU
scripts/build-mesa-native.sh       # Mesa, into vm/native/mesa-inst
scripts/build-venus.sh             # the GPU server for Mali, into jniLibs; needs virglrenderer's patched source
scripts/push-guest.sh build        # everything else for Ubuntu, packed as assets/native/parts.tar

cd android
./gradlew assembleDebug            # app/build/outputs/apk/debug/app-debug.apk; scripts/dev/build.sh does it with a memory limit
```

The order matters: `push-guest.sh build` packs the Mesa that was built before it. The scripts find the SDK through `ANDROID_HOME` or
`android/local.properties`. Release builds are signed with the debug key.

For VM mode, also before Gradle: `fetch-sources.sh`, `build-deps.sh`, `build-tpm.sh android`, `build-gpu.sh`, `build-qemu.sh`,
`build-firmware.sh` (all in `scripts/`). `fetch-sources.sh` does not yet fetch the sources of virglrenderer, libepoxy, OpenSSL
and libtpms.

## Develop and test

These need a debug build on a device that is connected with `adb`. With more than one device, set `ANDROID_SERIAL`.

| Command | What it does |
|---|---|
| `scripts/build-vmrun.sh push` | Puts a new vmrun on the device without installing the app again |
| `scripts/push-guest.sh` | The same for our files in Ubuntu |
| `scripts/ush 'command'` | Runs a command in Ubuntu |
| `scripts/dev/in.sh 10 'command'` | Runs it inside the live desktop, for at most 10 s |
| `scripts/dev/install.sh`, `go.sh` | Installs the app; starts Ubuntu |
| `scripts/dev/smooth.sh`, `scroll.sh`, `power.py` | Measure frames and power |

| Test | What it covers |
|---|---|
| `scripts/check-public.py` | Private data, dead links, missing translations, and whether the labels in `skills/` are those of the app |
| `cd android && ./gradlew :app:testDebugUnitTest` | Finger gestures, typing, passwords, languages, the Customize page, sharing, the camera's settings and zoom, squashfs, screen shapes |
| `scripts/dev/e2e/run.sh desktop` | The app's real code against a real GNOME and real programs, on the PC without a device |
| `scripts/dev/monitor.sh` | A second monitor for the device, as a window on the PC, over a cable or Wi-Fi. Needs `ffplay` |
| `scripts/dev/e2e/run.sh pictures` | Pictures of the app's pages on a tablet and a phone, in Thai and English |
| `native/tests/` | vmrun, the sandbox and the document portal, run inside Ubuntu |
| `native/tests/touchpad-test.sh` | The touchpad with the real libinput, on the PC |
| `native/tests/swipe-test.sh` | How evenly three fingers move the desktop, in a GNOME on the PC |

Logs are in `~/.cache/vmable/` in Ubuntu, and in `adb logcat -s VMableScreen VMableSound VMableDBus VMableLinux`.

## Repository

| Folder | Contents |
|---|---|
| `android/` | The app: Kotlin, Jetpack Compose, Material 3 Expressive. `linux/` is native Ubuntu, `engine/` runs machines, `input/` handles fingers and keys, `ui/` has the pages, `cpp/` the C++ side |
| `native/` | What runs inside Ubuntu: `vmrun`, `kms`, `sound`, `camera`, `decoder`, `encoder`, `box` (bwrap), `documents` (portal), `memory`, `print`, and the Mesa patches |
| `native/guest/` | Our files for Ubuntu as they are placed there: scripts, settings, the GNOME Shell extension |
| `scripts/` | Builds; `scripts/dev/` has tools for measuring and testing |
| `patches/` | Changes to QEMU, EDK2, virglrenderer and libslirp |
| `guest/` | Unattended installation of Windows and Ubuntu in VM mode |
| `skills/` | Instructions for Claude: installing, apps, themes, camera, updates, problems |
| `docs/` | [Technical overview](docs/tech-overview.md), [design notes](docs/design-m3-expressive.md), [other projects and their licenses](docs/third-party.md) |

How to report a problem or send a change: [`CONTRIBUTING.md`](CONTRIBUTING.md).

Not in Git: Ubuntu and Windows images, disks, the sources of other projects, and everything that is built.

## Licenses

| Part | License |
|---|---|
| App, scripts and documents | GPL-3.0-or-later, see [`LICENSE`](LICENSE) |
| `vmrun`, `bwrap`, `gltest`, changes to QEMU | GPL-2.0-or-later |
| `native/documents` | LGPL-2.1-or-later, like the portal it belongs to |
| Changes to EDK2 | BSD-2-Clause-Patent |
| LiteRT, downloaded with that model for devices with a tried Qualcomm NPU | Apache-2.0 |
| Qualcomm's delegate, runtime and 8-bit model for that NPU, downloaded from their makers and not part of this repository or the APK | Qualcomm AI Hub Model License |
| ncnn, and the Real-ESRGAN x4plus model that the app downloads for sharper photos | BSD-3-Clause |
| Pictures on the Customize page (`look_*.webp`), drawn from the themes themselves | GPL-3.0: Bibata, Apple Cursor, Fuchsia and BreezeX by ful1e5, WhiteSur, Colloid, MacTahoe and Fluent by vinceliuice, Papirus. GPL-2.0: Catppuccin. CC-BY-SA-4.0: Phinger by phisch, Yaru by Ubuntu. CC-BY-SA-3.0 or LGPL-3.0: Adwaita by GNOME |

The themes, extensions and programs that the app installs come from their makers and keep their own licenses.
Mesa, QEMU and the other projects used here keep their own licenses: [`docs/third-party.md`](docs/third-party.md) lists them. Ubuntu is a trademark of Canonical, Windows of Microsoft,
Android of Google, macOS and Apple of Apple. VMable is not connected with any of them, nor with the makers of the devices named here.

## Credits

Made by [krichanat](https://github.com/krichanat) together with Claude Opus 5.6 (Anthropic) and GPT-6.2 Astra (OpenAI).
