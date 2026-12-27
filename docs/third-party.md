# Other projects in VMable

What the APK contains or downloads that other people wrote. The build scripts name the exact sources, and our changes are the patches
listed here. `scripts/fetch-sources.sh` does not fetch all of them yet, see [Build](../README.md#build).

## In the APK

| Project | Version | License | Changes, build |
|---|---|---|---|
| [Mesa](https://github.com/lfdevs/mesa-for-android-container), a fork with KGSL support | commit `cfd685a26d` | MIT, some files with others | [`native/mesa/`](../native/mesa), `scripts/build-mesa-native.sh` |
| [QEMU](https://www.qemu.org) | 10.2.1 | GPL-2.0, some files with others | [`patches/qemu-10.2.1-vmable.patch`](../patches/qemu-10.2.1-vmable.patch), `scripts/build-qemu.sh` |
| SeaBIOS, SeaVGABIOS and iPXE, as QEMU ships them | from QEMU 10.2.1 | LGPL-3.0, LGPL-3.0, GPL-2.0 | none |
| [EDK2](https://github.com/tianocore/edk2) | from QEMU 10.2.1 | BSD-2-Clause-Patent | [`patches/edk2-vmable.patch`](../patches/edk2-vmable.patch), `scripts/build-firmware.sh` |
| [virglrenderer](https://gitlab.freedesktop.org/virgl/virglrenderer) | 1.2.0 | MIT | [`patches/virglrenderer-1.2.0-vmable.patch`](../patches/virglrenderer-1.2.0-vmable.patch), `scripts/build-gpu.sh`, `build-venus.sh` |
| [libslirp](https://gitlab.freedesktop.org/slirp/libslirp) | 4.9.1 | BSD-3-Clause | [`patches/libslirp-4.9.1-vmable.patch`](../patches/libslirp-4.9.1-vmable.patch), `scripts/build-deps.sh` |
| [libepoxy](https://github.com/anholt/libepoxy) | 1.5.10 | MIT | none |
| [GLib](https://gitlab.gnome.org/GNOME/glib) | 2.86.3 | LGPL-2.1-or-later | none |
| [PCRE2](https://github.com/PCRE2Project/pcre2) | 10.46 | BSD-3-Clause | none |
| [libffi](https://github.com/libffi/libffi) | 3.5.2 | MIT | none |
| [Pixman](https://www.pixman.org) | 0.46.4 | MIT | none |
| [libusb](https://github.com/libusb/libusb) | 1.0.29 | LGPL-2.1-or-later | none |
| [OpenSSL](https://github.com/openssl/openssl) | 3.5.4 | Apache-2.0 | none |
| [libtpms](https://github.com/stefanberger/libtpms) | 0.10.1 | BSD-3-Clause and TCG's license | none |
| [ncnn](https://github.com/Tencent/ncnn) | 20261020 | BSD-3-Clause | none, `scripts/build-ncnn.sh` |
| [xdg-desktop-portal](https://github.com/flatpak/xdg-desktop-portal), its document portal | 1.21.1 | LGPL-2.1-or-later | [`native/documents/`](../native/documents), `scripts/build-documents.sh` |
| `dbus-daemon`, Ubuntu's package | 1.16.2-5ubuntu2 | AFL-2.1 or GPL-2.0-or-later | none |
| `libxcb-keysyms`, from Ubuntu's package | as in Ubuntu 26.10 | MIT | none |
| AndroidX, Jetpack Compose, Material 3, Kotlin and its libraries | [`libs.versions.toml`](../android/gradle/libs.versions.toml) | Apache-2.0 | none |
| [XZ for Java](https://tukaani.org/xz/java.html) | 1.13 | 0BSD | none |

The pictures on the Customize page are listed under [Licenses](../README.md#licenses) in the README.

## Downloaded by the app

None of this is in the repository or the APK.

| What | When | From | License |
|---|---|---|---|
| Ubuntu Desktop 26.10 for ARM64 | Set-up | cdimage.ubuntu.com | [Ubuntu's](https://ubuntu.com/legal/intellectual-property-policy) and that of each package |
| Programs on the Apps page | When chosen | Their makers or Ubuntu's archive | Their own. Chrome, WPS Office, Claude, Antigravity and Android Studio are not free software |
| Pointers, icons, extensions | When chosen | GitHub, extensions.gnome.org | Shown on each card |
| Real-ESRGAN x4plus | "Sharper photos with AI" | github.com/xinntao/Real-ESRGAN | BSD-3-Clause |
| LiteRT | "Use the NPU" | dl.google.com | Apache-2.0 |
| Qualcomm's delegate, runtime and 8-bit model | "Use the NPU" | repo1.maven.org, Qualcomm AI Hub | Qualcomm AI Hub Model License. Not free software |

VMable works without the last two; the GPU then does that work.
