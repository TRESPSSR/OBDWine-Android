# VagWine

> ⚠️ **STATUS: ALPHA / EXPERIMENTAL (`v0.2.0-alpha.1`)** — Active testing build. No guarantees. Expect bugs, vehicle communication quirks, and broken USB passthrough on untested adapters.

**VagWine** is an open-source standalone Android ARM64 compatibility runner (`Native Bionic ARM64EC Wine 11.18` + `FEXCore` / `WowBox64`) with embedded X11 (`libXlorie.so`) and non-root USB-OTG bridges for running Windows VAG diagnostic tools on an Android phone or head unit. It does not bundle proprietary executables, installers, label files (`.lbl`/`.clb`), or ODX/ROD data; you supply your own Windows files.

---

## Verified Capabilities & Status

### Working
- **Single-APK Embedded X11 (`libXlorie.so` + `:x11` service):** Renders desktop windows directly inside the app via `EmbeddedX11Activity` (`Touch` / `Trackpad` toggle, right-click, on-screen keyboard, pinch-zoom reset, live USB banner pill). No external Termux:X11 app installation is needed (`Termux:X11` remains selectable only as an optional fallback).
- **Native Android Bionic ARM64EC Wine `11.18` (`BionicArm64ecEngine`):** Single-layer NDK API 28 runtime (`arm64-v8a`) with zero Debian rootfs, zero PRoot, and zero root access required. Wine `11.18` avoids `<=11.12` `hidclass.sys` Security Access (`0xFFFFFF91`) errors and `>=11.21` config UI freezes.
- **Patched `FEXCore` (Default) + Optional `WowBox64` Fallback:**
  - Bundles `libwow64fex.dll` (32-bit x86), `libarm64ecfex.dll` (64-bit x86_64), and `wowbox64.dll` (`fex-patches/` adds Win32 `#DE` divide-by-zero exception forwarding and nonfatal app-config handling).
  - Verified live on Pixel 8 Pro launching `VCDSLoader.exe` and `VCDS.exe` (`25.3.2 RUS`, `23.3.1`, `22.3.1`) under `FEXCore`; loader launches automatically select `FEXCore` even if `WowBox64` is toggled in Settings.
- **Fast Native NSIS Extraction (`bin/7zz`):** Bundles native Android Bionic ARM64 `7zz` (`24.09`) inside the Wine runtime bundle to extract split (`VCDS-32.exe`) and single-arch (`VCDS.exe`) 32-bit NSIS installers directly into `drive_c` without running the Windows GUI installer.
- **USB-OTG FTDI D2XX Bridge (`FtdiD2xxBroker` + `rt-usb.dll` / `rtus64.dll`):** Bridges `0403:FA24`, `0403:FA20`, `0403:FA23`, `0403:FA25`, and `0403:FA30` over Android `UsbManager` -> loopback TCP with 64 KB client RX prefetch and bulk USB IN draining.
  - **Vehicle-tested on an Audi Q5 (`8R`) with `0403:FA24` (`HEX-USB+CAN` v1.96):** `Options -> USB -> Test` (`K1: OK`, `K2: OK`, `CAN: OK`), individual ECUs (`01-Engine`, `09-Cent. Elect.`, `17-Instruments`), Live Measuring Values, `VC-Scope`, and `LCode`.
- **Russian / Cyrillic Support (`CP1251` / `ru_RU.UTF-8`):** Guided EN + RU interface (`values-ru/strings.xml`), automatic Russian build detection (`Code-RUS.dat`, `Labels/RUS`, `*-RUS.rod`), and Wine registry synchronization (`ACP=1251`, `OEMCP=866`, `Language=0419`, Cyrillic `FontSubstitutes`) synced cleanly before `wineserver` startup.
- **In-App Files & Reports Browser + 6-Stage System Check:** Browse, view, share, save, or delete files inside `Logs`, `Debug`, `Scans`, `App Folder`, `Drive C`, and `App Logs`; includes a 6-stage self-test verifying Wine `11.18`, `7zz`, FEXCore/WowBox64 WoW64, `VCDS_BLOCK_ROSSTECH=1` DNS sinkhole, PE entry parser, `X0` socket, and USB transport.

### Experimental / `[Untested]`
- **Auto-Scan over `0403:FA24` `[Pending vehicle re-test]`:** 64 KB RX prefetch, bulk IN drain, and non-blocking buffered log I/O are included for CAN Gateway TP2.0 Installation List stalls and await live vehicle verification.
- **FTDI VCP Serial Bridge (`FtdiPtyUsbTransport`) `[Untested]`:** Maps `0403:6001` via `usb-serial-for-android` (`3.12.0`) + JNI PTY (`libvagwine_pty.so`) to Wine `COM1` with baud/line-coding/DTR/RTS forwarding. Not tested on live vehicles.
- **STM32 USB HID Bridge (`HidBrokerUsbTransport` + native `winebus.so` `bus_android_usb.c`) `[Untested]`:** Connects `$TMPDIR/vcds-hid.sock` directly from Android `UsbManager` to Wine `11.18` `winebus.so` (`0483:A0CB`, `0483:A00F`, USB HID class `0x03`, 64-byte interrupt reports). Tested with loopback HID probe; untested on physical STM32 cables and vehicles.

### Not Implemented
- **Native Diagnostic Protocols:** None. VagWine does not implement KWP1281, KWP2000, ISO 9141-2, TP2.0, UDS, or CAN in Kotlin or C. All diagnostic protocols execute inside the user-supplied Windows binary under Wine.

---

## Hardware & OS Requirements

- **Device:** 64-bit ARM (`arm64-v8a`) Android phone or head unit running **Android 8.0+ (API 26)** (`targetSdk = 28`, tested on Pixel 8 Pro / Android 14–16).
- **Root:** Not required.
- **USB-OTG Cable:** USB-C OTG adapter connected to one of:
  - **FTDI D2XX cables:** `0403:FA24` (live-tested on Audi Q5 `8R` single ECUs), plus `0403:FA20`, `0403:FA23`, `0403:FA25`, `0403:FA30` (`[Untested]`).
  - **FTDI VCP cables:** `0403:6001` (`COM1`, `[Untested]`).
  - **STM32 USB HID cables:** `0483:A0CB`, `0483:A00F` (`[Untested]`).
- **Plug Order (`0403:FA24` / FTDI):** Plug the USB cable into the Android device **first**, accept the Android USB permission dialog inside VagWine, and **then** connect to the vehicle OBD-II port (ignition ON).

---

## Installation

### Option A: Pre-Built APK
1. Download an APK from **[GitHub Releases](https://github.com/TRESPSSR/VagWine-Android/releases)**:
   - **Lean APK (`app-lean-debug.apk`):** Small single APK (~15 MB) with embedded `libXlorie.so`; downloads and SHA-256-verifies `vagwine-11.18-bionic-arm64ec.tar.xz` on Step 1.
   - **Full Offline APK (`app-full-release.apk`):** Bundles the Wine `11.18` + `FEXCore` + `7zz` runtime inside the APK for offline garage/head-unit installs.
   - CI builds use a persistent signing keystore configuration so updates install in-place without wiping your Wine prefix.
2. Allow **"Install from Unknown Sources"** if Android prompts.
3. Open VagWine and follow Steps 1–4 (`Install Runtime Engine` -> `Install App (.exe)` / `Add Helper (.exe)` -> `Allow USB Access` -> `Launch`).

### Option B: Build from Source

Requires Android SDK Platform 35, NDK, `mingw-w64` (`i686-w64-mingw32-gcc`, `x86_64-w64-mingw32-gcc`), `bison`, `ninja`, and `xkb-data` (see [android-apk.yml](.github/workflows/android-apk.yml)):

```bash
git clone https://github.com/TRESPSSR/VagWine-Android.git
cd VagWine-Android
./scripts/build-xlorie.sh                  # Builds embedded arm64-v8a libXlorie.so + XKB assets
./android-app/native-shims/build-shims.sh  # Cross-compiles rt-usb.dll and rtus64.dll PE shims
cd android-app
./gradlew :app:testLeanDebugUnitTest :app:assembleLeanDebug
```

The Wine `11.18` Bionic ARM64EC + patched `FEXCore` + `7zz` runtime tarball is built by [build-wine-bionic-arm64ec.yml](.github/workflows/build-wine-bionic-arm64ec.yml) from pinned upstream Wine `wine-11.18`, [wine-bionic-patches/](wine-bionic-patches/), and [fex-patches/](fex-patches/).

---

## Disclaimer & Legal

- **Trademarks:** This project is independent open-source software. It is not affiliated with, endorsed by, or connected to **Ross-Tech, LLC** or **Volkswagen AG**. `"VCDS"`, `"VAG-COM"`, `"HEX-V2"`, and `"HEX-NET"` are registered trademarks of Ross-Tech, LLC.
- **ECU Safety Warning:** ⚠️ Writing coding, adaptations, security access commands, or basic settings to vehicle control modules over an emulated USB bridge can corrupt EEPROM/flash or permanently brick ECUs. Maintain stable battery voltage (`>12.5 V`), never unplug USB cables during writes, and back up original coding before making changes. **Use entirely at your own risk.**
- **Proprietary Files:** No copyrighted diagnostic executables, label files (`.lbl`/`.clb`), or ODX/ROD data are included in this repository.

---

## Contributing & Status

Pull requests and vehicle/cable field test reports (attach `Logs -> Share` session logs) are welcome via GitHub Issues and PRs.
