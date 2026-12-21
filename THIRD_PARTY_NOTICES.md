# Third-Party Notices & Licensing

## Combined Distribution License

The Kotlin, Java, Compose UI, and C shim source code authored for **OBDWine** in this repository is licensed under the **MIT License** (see [`LICENSE`](LICENSE)).

Compiled APKs distribute **Termux:X11 (`libXlorie` / `LorieView`)**, which is licensed under **GNU General Public License v3.0 (GPLv3)**. In accordance with GPLv3, combined APK distributions (and `full` builds that bundle the runtime archive) are governed by **GPLv3** as a whole; see [`COPYING.GPLv3`](COPYING.GPLv3) for the full license text and source correspondence terms.

---

## Included & Runtime Components

| Component | Purpose | License | Upstream |
|---|---|---|---|
| **Termux:X11 (`libXlorie` / `LorieView`)** | Embedded X11 server & SurfaceView host | GPLv3 | `https://github.com/termux/termux-x11` |
| **Wine 11.18 (Bionic ARM64EC)** | Windows compatibility layer & `winebus.sys` | LGPL-2.1+ | `https://gitlab.winehq.org/wine/wine` |
| **Wine Mono (`11.3.0-arm64`, optional download)** | Optional `.NET` runtime for Windows apps | MIT / Apache-2.0 / LGPL-2.1+ | `https://github.com/wine-mono/wine-mono` |
| **FEXCore (`libwow64fex.dll`, `libarm64ecfex.dll`)** | ARM64EC / WoW64 CPU emulator DLLs | MIT | `https://github.com/FEX-Emu/FEX` |
| **usb-serial-for-android** | Non-root Android `UsbManager` FTDI VCP driver | MIT | `https://github.com/mik3y/usb-serial-for-android` |
| **Apache Commons Compress** | `.tar` / `.7z` archive extraction | Apache-2.0 | `https://commons.apache.org/proper/commons-compress/` |
| **XZ for Java (Tukaani)** | `.xz` stream decompression | 0BSD / Public Domain | `https://tukaani.org/xz/java.html` |
| **zstd-jni** | `.zst` runtime/archive decompression | BSD-2-Clause | `https://github.com/luben/zstd-jni` |
| **7-Zip (`7zz`)** | Installer / archive extraction helper (runtime tarball) | LGPL-2.1+ / BSD-3-Clause (UnRAR excluded) | `https://www.7-zip.org/` |
| **libXau / libXdmcp / libxcb / xkbcommon** | Minimal X11 protocol & keymap libraries for `libXlorie` | MIT / X11 | `https://gitlab.freedesktop.org/xorg/` |

## Non-Included Proprietary Software

No proprietary Windows diagnostic software, firmware, label files, `.lbl`/`.clb`/`.rod` databases, drivers, or loader binaries are included in this repository or its APK releases. Users must supply their own legally obtained Windows software and hardware interfaces.
