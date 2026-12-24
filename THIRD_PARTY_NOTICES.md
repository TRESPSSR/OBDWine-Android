# Third-Party Notices & Licensing

## Project & Combined Distribution License

The Kotlin, Java, Compose UI, and C shim source code authored for **OBDWine** in this repository, as well as compiled APK distributions (and `full` builds bundling the runtime archive), are licensed under the **GNU General Public License v3.0 or later (`GPL-3.0-or-later`)**; see [`LICENSE`](LICENSE) for the full license text and source correspondence terms.

Earlier repository snapshots and releases prior to the license switch (up through `v0.2.1` and `v0.3.0-beta.7`) were published with MIT-licensed app sources and GPLv3-governed combined APKs; those already-distributed snapshots retain their original terms.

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

## Prior MIT-Licensed Contributions

French localization and the native Android interface language picker (PR #2, commits `b3450e9`–`b0ff5de`) were contributed by **VeDoxe** under the MIT License prior to the switch to GPL-3.0-or-later, and are incorporated into this GPLv3+ codebase under the following MIT terms:

> Copyright (c) 2026 VeDoxe (PR #2) and OBDWine contributors
>
> Permission is hereby granted, free of charge, to any person obtaining a copy of this software and associated documentation files (the "Software"), to deal in the Software without restriction, including without limitation the rights to use, copy, modify, merge, publish, distribute, sublicense, and/or sell copies of the Software, and to permit persons to whom the Software is furnished to do so, subject to the following conditions:
>
> The above copyright notice and this permission notice shall be included in all copies or substantial portions of the Software.
>
> THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY, FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM, OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN THE SOFTWARE.
