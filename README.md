# VagWine-Android

> ⚠️ **STATUS: ALPHA / EXPERIMENTAL (`feat/bionic-arm64ec-ui`)** — Active testing build. No guarantees. Expect bugs, X11 display stalls, and broken USB passthrough on untested adapters.

**VagWine-Android** is an open-source Android ARM64 compatibility runner (`Wine 11.18 WoW64` + `Box64` / `FEXCore`) with non-root USB-OTG bridges for running Windows VAG (VW, Audi, SEAT, Škoda) diagnostic tools on a phone without carrying a Windows laptop. It does not bundle proprietary Ross-Tech binaries, diagnostic software, or `.lbl`/`.clb`/`.rod` data files; you must supply your own Windows diagnostic files.

---

## Supported Capabilities

### Working / Implemented
- **Dual Runtime Engines (`RuntimeEngine`):**
  - **Direct Glibc Engine (Default / Tested):** Bootstraps an isolated ARM64 Debian Bookworm glibc runtime, `box64-android` (ARM64 Dynarec + Box32), and pinned Kron4ek Wine `11.18-staging-amd64-wow64` (`SHA-256: 15f312effe798838d4877a37126509618b3f98759744b37aeda0c6f55875d99a`, chosen specifically to avoid Wine `<=11.12` `hidclass.sys` `0xFFFFFF91` failures and `>=11.21` config UI hangs).
  - **Native Bionic ARM64EC Engine (`[WIP]` Selectable in Settings):** Runs native Android NDK API 28 Bionic Wine `11.18` (`build-wine-bionic-arm64ec.yml`) with zero Debian rootfs and zero `LD_PRELOAD` shims. Supports selectable 32-bit x86 emulation via `wowbox64.dll` (Box64 PE DLL) or `libwow64fex.dll` (`FEXCore`), plus `libarm64ecfex.dll` for 64-bit x86_64 binaries, in-Wine `ws2_32` update domain blocking (`VCDS_BLOCK_ROSSTECH=1`), and native `winebus.so` Android HID socket transport (`VCDS_HID_SOCK`).
- **Guided EN + RU Interface:** Full English and Russian (`values-ru/strings.xml`) localization with a 4-step launcher checklist (`1. Runtime` -> `2. Diagnostic App` -> `3. Adapter` -> `4. Launch`), inline guide card, and prerequisite-locked buttons so steps cannot run out of order.
- **USB-OTG FTDI D2XX Bridge (`FtdiD2xxBroker` + `rt-usb.dll` / `rtus64.dll`):** Bridges `0403:FA24`, `0403:FA20`, `0403:FA23`, `0403:FA25`, and `0403:FA30` over Android `UsbManager` -> loopback TCP with 64 KB client-side RX prefetch and bulk USB IN draining. **Live-tested on an Audi Q5 (`8R`) with a `0403:FA24` (`HEX-USB+CAN` v1.96) cable:** `Options -> USB -> Test` (`K1: OK`, `K2: OK`, `CAN: OK`), individual controllers (`01-Engine`, `09-Cent. Elect.`, `17-Instruments`), Live Measuring Values, `VC-Scope`, and `LCode` worked.
- **PE Entry-Page Dynarec Guard & Box64 Defaults:** Parses target PE headers to compute exact 4 KB `BOX64_NODYNAREC` ranges for loader executables and defaults to `BOX64_DYNAREC_CALLRET=0` to avoid Win32 SEH stack corruption.
- **SAF Import & NSIS Extraction:** Imports an existing Windows diagnostic folder or extracts multi-arch (`VCDS-32.exe`) and single-arch 32-bit (`VCDS.exe`) NSIS installer executables directly into the active engine's Wine `drive_c` prefix.
- **Russian / Cyrillic Support (`ru_RU.UTF-8` / CP1251):** Bundles compiled Bookworm `ru_RU.utf8` locale data (Legacy Glibc) and Bionic `VCDS_LOCALE` env support (Bionic ARM64EC), auto-detects localized Russian builds (`Code-RUS.dat`, `Labels/RUS`, `*-RUS.rod`, or Settings override), and syncs Wine NLS codepages (`ACP=1251`, `OEMCP=866`, `Language=0419`) plus Cyrillic `FontSubstitutes` before launch so non-Unicode Russian text does not render as `?????`.
- **6-Stage Diagnostics Probe & Async Log Export:** Verifies both Direct Glibc and Bionic ARM64EC backends (`wine --version` `11.18`, WoW64 `cmd.exe` under `wowbox64.dll` and `libwow64fex.dll`, update-domain filter, PE parser, X11 socket reachability, and attached USB probe / `winebus.so` registration), backed by non-blocking buffered log writing.

### Experimental / `[Untested]`
- **Native Bionic ARM64EC Wine `11.18` Engine (`BionicArm64ecEngine`) `[WIP / Vehicle Untested]`:** CI workflow (`build-wine-bionic-arm64ec.yml`) compiles Wine `11.18` with `wine-bionic-patches/` for Android NDK API 28 and bundles `wowbox64.dll`, `libwow64fex.dll`, and `libarm64ecfex.dll`; pending full vehicle ECU verification before replacing Direct Glibc as the default engine.
- **Auto-Scan over FTDI D2XX (`0403:FA24`) `[Pending vehicle re-test]`:** 64 KB client RX prefetch, bulk USB drain, and async buffered logging were added to eliminate CAN Gateway TP2.0 Installation List stalls; awaiting live vehicle re-test.
- **USB-OTG FTDI Serial Bridge (`FtdiPtyUsbTransport`) `[Untested]`:** Maps `0403:6001` (and VCP serial fallback) via `usb-serial-for-android:3.12.0` + JNI PTY (`libvagwine_pty.so`) to Wine `COM1`. **Untested on live vehicle ECUs**.
- **USB-OTG HID Bridge (`HidBrokerUsbTransport`) `[Untested]`:** Bridges STM32 HID adapters (`0483:A0CB`, `0483:A00F`, USB HID class `0x03`) over `$TMPDIR/vcds-hid.sock` directly to patched `winebus.so` (Bionic engine) or `LD_PRELOAD` `libandroid_hidraw_shim.so` (Direct Glibc engine). **Untested on live vehicle ECUs**.

### Incomplete / Stubbed `[WIP]`
- **Native Diagnostic Protocols:** None. VagWine-Android does **not** implement KWP1281, KWP2000, ISO 9141-2, TP2.0, UDS, or CAN in Kotlin or C. All protocol logic runs inside the user-supplied Windows binary under Wine.
- **Embedded X11 Surface (`PrebuiltLorieX11Host`) `[WIP]`:** `libXlorie.so` is not yet compiled into `jniLibs/arm64-v8a/`. Install the **Termux:X11** companion app alongside VagWine-Android to display windows.
- **Optional `libusb` FTDI D2XX Stub (`FtdiD2xxTransport`) `[WIP]`:** Unused placeholder; FTDI D2XX traffic uses `FtdiD2xxBroker` + PE `rt-usb.dll`/`rtus64.dll` over `UsbManager`.

---

## Hardware & OS Requirements

- **Device:** 64-bit ARM (`arm64-v8a`) Android phone running **Android 8.0+ (API 26)** (`targetSdk = 28`, tested on Pixel 8 Pro / Android 14–16).
- **Root:** Not required. Both Direct Glibc and Bionic ARM64EC run non-root inside the app sandbox (`UsbManager` + Wine 11.18).
- **Companion Display App:** **Termux:X11** (`com.termux.x11`) APK installed for GUI rendering until `libXlorie.so` is bundled `[WIP]`.
- **USB-OTG Adapter + Cable:** USB-C OTG adapter connected to one of the supported USB VID:PID chipsets:
  - **FTDI D2XX cables:** `0403:FA24` (live-tested on Audi Q5 `8R` single ECUs; Auto-Scan pending re-test), plus `0403:FA20`, `0403:FA23`, `0403:FA25`, `0403:FA30` (`[Untested]`).
  - **FTDI VCP serial cables:** `0403:6001` (`COM1` / KKL serial mode, `[Untested]`).
  - **STM32 USB HID cables:** `0483:A0CB`, `0483:A00F` (64-byte HID reports, `[Untested]`).
- **Important Plug Order (`0403:FA24` and FTDI cables):** Plug the USB cable into the phone **first**, grant the Android USB permission prompt inside VagWine-Android, and **then** plug the OBD-II connector into the vehicle.

---

## Installation

### Option A: Pre-Built APK (Recommended)
1. Install **Termux:X11** (`com.termux.x11`) from its GitHub Releases if not already installed.
2. Download the APK from the **[GitHub Releases](https://github.com/TRESPSSR/VagWine-Android/releases)** page.
   - CI debug APKs use an ephemeral debug keystore; upgrading across different CI builds requires uninstalling the old APK first.
3. Allow **"Install from Unknown Sources"** when Android prompts, then install the `.apk`.
4. Open VagWine-Android -> complete Steps 1 to 4 (`Install Runtime Engine` -> `Import App Folder / Installer` -> `Connect Adapter` -> `Launch`).
   - To test the single-layer Bionic runtime, switch **Execution Engine** in **Settings** to `Native Bionic ARM64EC` and tap `Install Runtime Engine` again (downloads `vagwine-11.18-bionic-arm64ec.tar.xz` from the `runtime-bionic-11.18` release).

### Option B: Build from Source

#### Android APK + Native Shims
Requires Android SDK Platform 35, NDK, `locales` (`localedef`), and cross-compilers (`gcc`, `aarch64-linux-gnu-gcc`, `i686-w64-mingw32-gcc`, `x86_64-w64-mingw32-gcc` — see [android-apk.yml](.github/workflows/android-apk.yml)):

```bash
git clone -b feat/bionic-arm64ec-ui https://github.com/TRESPSSR/VagWine-Android.git
cd VagWine-Android
./android-app/native-shims/build-shims.sh   # Cross-compiles C/PE shims for legacy Glibc backend
cd android-app && ./gradlew assembleDebug   # Outputs app/build/outputs/apk/debug/app-debug.apk
```

#### Bionic ARM64EC Wine 11.18 Runtime Tarball
Built automatically in GitHub Actions by [build-wine-bionic-arm64ec.yml](.github/workflows/build-wine-bionic-arm64ec.yml) from pinned upstream Wine `wine-11.18` + [wine-bionic-patches/](wine-bionic-patches/) using Android NDK r27c (API 28), `llvm-mingw`, `WOWBox64`, and `FEXCore`.

---

## Disclaimer & Legal

- **Trademarks:** This project is independent open-source software. It is not affiliated with, endorsed by, or connected to **Ross-Tech, LLC** or **Volkswagen AG**. `"VCDS"`, `"VAG-COM"`, `"HEX-V2"`, and `"HEX-NET"` are registered trademarks of Ross-Tech, LLC.
- **ECU Safety Warning:** Writing coding, adaptations, security access commands, or basic settings to vehicle control modules over an emulated Wine USB bridge can corrupt EEPROM/flash or permanently brick ECUs. Maintain stable battery voltage (`>12.5 V`), avoid unplugging USB cables during writes, and back up original coding before changing anything. **Use entirely at your own risk.**
- **Proprietary Files:** No copyrighted diagnostic executables, label files (`.lbl`/`.clb`), or ODX/ROD data are included in this repository.

---

## Project Status & Contributing

Maintained under the **MIT License** ([LICENSE](LICENSE)). The repository is **open for hardware field testing, bug reports, and pull requests**—especially packet/log captures from real `0403:FA24` / `0483:A0CB` ECU sessions on Bionic ARM64EC Wine 11.18 and help building `libXlorie.so` in CI.
