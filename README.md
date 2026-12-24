# OBDWine

> ⚠️ **PRE-RELEASE `v0.3.0-beta.7`** — Experimental multi-brand OBD test build. FTDI `0403:FA24` is vehicle-tested; multi-brand adapters, `.NET` (Wine Mono), and untested phone kernels remain experimental. No guarantees.

**OBDWine** is an open-source Android ARM64 compatibility utility for running user-owned Windows x86/x64 automotive diagnostic software over USB-OTG. It runs natively on unrooted Android with an embedded X11 display server and requires no Linux container, no PRoot, and no external display app.

---

## Disclaimer & Safety

- **Independent software:** This project is not affiliated with, endorsed by, or connected to **Ross-Tech, LLC**, **Volkswagen AG**, or any vehicle manufacturer or diagnostic tool vendor. All product names, trademarks, and registered trademarks (`"VCDS"`, `"VAG-COM"`, `"HEX-V2"`, `"HEX-NET"`, `"Techstream"`, `"FORScan"`, `"INPA"`, `"OP-COM"`, etc.) belong to their respective owners.
- **No proprietary files included:** OBDWine contains no Windows diagnostic executables, installers, fault-code databases, label files (`.lbl`/`.clb`), or ODX/ROD data. You must supply your own licensed Windows software.
- **ECU write risk:** ⚠️ Writing coding, adaptations, security access commands, or basic settings over a userspace USB bridge can corrupt module memory or leave an ECU inoperable. Keep vehicle battery voltage stable (`> 12.5 V`), never unplug the cable during writes, and back up original coding before changing anything. **Use at your own risk.**

---

## Architecture

```
+-------------------------------------------------------------------+
| OBDWine APK (single UID, Android 9.0+ / API 28, arm64-v8a)        |
|                                                                   |
|  Kotlin UI (Material You)  <-->  VagWineSessionService (USB FGS)  |
|        |                                   |                      |
|        v                                   v                      |
|  Embedded X11 (:x11)              Non-Root USB-OTG Bridges        |
|  - libXlorie.so + XKB             - FTDI D2XX -> 127.0.0.1 TCP    |
|  - Touch / Trackpad               - USB-Serial -> JNI PTY (COM1)  |
|  - Window switcher / drag         - USB-HID -> Unix socket        |
|        ^                                   ^                      |
|        | (UNIX X0 socket)                  | (PE shim / winebus)  |
|        +-----------------+-----------------+                      |
|                          |                                        |
|  Native Android Bionic Wine 11.18 (NDK API 28, no Debian rootfs)  |
|  - ARM64 Bionic Unix .so modules (incl. patched winebus.so)       |
|  - Patched FEXCore PE translators (libwow64fex / libarm64ecfex)   |
|  - Win32/Win64 PE D2XX shims (rt-usb / rtus64 / ftd2xx.dll)       |
|  - Native ARM64 7zz + optional Wine Mono 11.3.0 (.NET)            |
+-------------------------------------------------------------------+
```

- **Single-layer Bionic Wine `11.18`:** Wine's Unix libraries are compiled directly against Android's Bionic NDK (API 28) instead of running an x86_64 glibc Wine build inside a Debian chroot or PRoot. That removes rootfs maintenance and avoids Android seccomp `SIGSYS` (`exit 159`) crashes seen on MediaTek, Xiaomi, and Huawei kernels. Wine stays pinned to `11.18` to preserve `hidclass.sys` multi-part Security Access framing without later UI hangs.
- **Patched FEXCore (`fex-patches/`):** Only Windows PE x86/x64 instructions are translated via `libwow64fex.dll` (32-bit) and `libarm64ecfex.dll` (64-bit). Includes `#DE` integer divide-by-zero forwarding (`EXCEPTION_INT_DIVIDE_BY_ZERO`) for Win32 SEH dispatch and nonfatal config fallback.
- **Embedded X11 (`libXlorie.so`):** Runs in a `:x11` process inside the same app UID alongside the foreground service, exposing a Unix `X0` socket to Wine with touch/trackpad switching, right-click, window switcher, hold-drag positioning, virtual keyboard, and pinch-zoom reset.
- **Direct USB-OTG passthrough (`UsbManager`):** Avoids `/dev/hidraw*` and `/dev/ttyUSB*` SELinux denials via three userspace bridges (disconnecting a cable fails closed and prompts to restart the session rather than hot-reattaching mid-session):
  - **FTDI D2XX bridge (`FtdiD2xxBroker` + `rt-usb.dll` / `rtus64.dll` / `ftd2xx.dll`):** Bridges FTDI direct-mode interfaces (`0403:FA20..FA3F` incl. Car2diag `FA3E`/`FA3F`, excluding HID `FA2E`/`FA2F`; OP-COM `0403:4F50`; Tactrix OpenPort `0403:CC4D/CC48`; or any FTDI `0403:*` adapter via wildcard USB detection when **Settings -> Advanced -> FTDI USB Mode** is set to `D2XX Bridge`) over `127.0.0.1` TCP with 64 KB RX prefetch, bulk IN draining, per-session 128-bit auth token (`VAGWINE_FTDI_TOKEN`), auto-detection of vendor-renamed pure FTDI D2XX DLLs (e.g. `vdusb.dll` / `vdusb64.dll`, skipping hybrid DLLs), and automatic backup/restore of original DLLs across `syswow64`, `system32`, and app folders on teardown.
  - **USB-Serial PTY + synchronous control bridge (`FtdiPtyUsbTransport` + `SerialCtrlProtocol` + `libvagwine_pty.so` + `WineSerialPortRegistry`):** Bridges VCP serial adapters via `usb-serial-for-android` (`3.12.0`) and a JNI pseudo-terminal mapped to Wine `COM1` with a `1 ms` FTDI latency timer, `HKLM\Software\Wine\Ports` -> `DEVICEMAP\SERIALCOMM` registration, and a Unix-domain control socket (`VAGWINE_SERIAL_CTRL_SOCK`) forwarding arbitrary baud rates (`10400`/`115200`/`500000`), line control, K-Line `SET_BREAK` Fast/Slow Init, DTR/RTS/modem lines, and HW FIFO purges (defaults to **Direct EXE** launch mode).
  - **USB-HID bridge (`HidBrokerUsbTransport` + `wine-bionic-patches/`):** Bridges HID report descriptors and 64-byte interrupt IN/OUT transfers over `$TMPDIR/vcds-hid.sock` directly into native Bionic `winebus.so` (single-device socket per Wine session; swapping HID adapters while running requires relaunching the session).
- **Wine-level update DNS filter (`VCDS_BLOCK_ROSSTECH=1`):** Default offline filter sinkholes `ross-tech.com`, `*.ross-tech.com`, and `ross-tech.de` inside Wine `ws2_32` / `dnsapi` without modifying `/etc/hosts` (toggleable in Settings for genuine online use).
- **Secondary `.exe` / `.msi` installers & optional `.NET` (`Wine Mono`):** **Settings -> Diagnostic Software -> Run driver / add-on (.exe / .msi)** runs secondary installers (e.g. user-supplied J2534 pass-thru DLLs such as `MVCI32.dll` via `msiexec /i`) inside the existing prefix without replacing the selected launch executable. **Settings -> Wine Environment -> .NET Runtime (Wine Mono)** optionally downloads and SHA-256-verifies `wine-mono-11.3.0-arm64.tar.xz` (`~43 MB`) outside `files/wine/` so it persists across Wine repairs.

---

## Status & Hardware Support

### Working
- **Android 9.0–16 (`arm64-v8a`, unrooted):** Single-APK runtime (`~26 MB` lean APK + `~81 MB` SHA-256-verified runtime archive, or `~104 MB` offline full APK), Material You dynamic theme, EN/RU/FR interface (`CP1251` auto-detection for Russian software builds), built-in head-unit file browser fallback, in-app Files & Reports browser (`Logs`, `Debug`, `Scans`, with **Use as app** for executables), Settings **Launch Executable** selector for multi-app prefixes, `.msi` / secondary driver installer runner (with depth-4 app discovery), 6-stage system check, and GitHub Releases update checker.
- **Fast 32-bit installer unpack (`bin/7zz`):** Extracts 32-bit Windows files directly into `drive_c` without running the Windows GUI setup wizard.
- **FTDI D2XX cable `0403:FA24` (HEX-USB+CAN):** Vehicle-tested on an Audi Q5 (`8R`) — `Options -> USB -> Test` (`K1: OK`, `K2: OK`, `CAN: OK`), full **Auto-Scan**, individual ECU modules (`01-Engine`, `09-Cent. Elect.`, `17-Instruments`), Live Measuring Values, `VC-Scope`, and `LCode`. Saving diagnostic logs/scans inside the prefix works and is viewable in the app.

### Experimental / `[Untested]`
- **Other FTDI D2XX PIDs (`0403:FA20`, `0403:FA23`, `0403:FA25`, `0403:FA30`) `[Untested]`**
- **USB-HID adapters (`0483:A0CB`, `0483:A00F`, `0483:5750`, `0403:FA2E`, `0403:FA2F`, USB HID class `0x03`) `[Untested on vehicles]`:** Verified with loopback HID probing and USB keepalive handling; not yet field-tested on a live car or physical STM32 adapter.
- **Multi-brand COM1 serial tools (`1 ms` FTDI latency + `DEVICEMAP\SERIALCOMM`) `[Untested]`:** FTDI `0403:6001` / `6010` / `6011` / `6014` / `6015` (plus any custom FTDI `0403:*`), WCH `CH340/CH340K/CH341/CH343/CH9102` (`1A86:7523`, `7522`, `5523`, `55D3`, `55D4`), Silicon Labs `CP210x/CP2105/CP2108` (`10C4:EA60`, `EA70`, `EA71`), Prolific `PL2303` (`067B:2303`, `23A3`–`23F3`), and `STM32 VCP` (`0483:5740`). Targets serial-based Windows tools such as **FORScan** (Ford/Mazda/Lincoln via OBDLink EX / vLinker FS `0403:6015` or ELM327), **BMW Standard Tools** (`INPA` / `NCS Expert` / `Tool32` over K+DCAN `0403:6001`), **VCDS-Lite / VAG KKL**, and **FreeSSM** (Subaru).
- **Multi-brand FTDI D2XX (`ftd2xx.dll`) & FTDI J2534 tools `[Untested]`:** **OP-COM** (Opel/Vauxhall, `0403:4F50` / `0403:6001`), **Tactrix OpenPort 2.0 / 1.3** (`0403:CC4D` / `0403:CC48`), **Toyota/Lexus Techstream** and **Honda HDS** (via FTDI-based XHorse Mini-VCI `0403:6001` + user-supplied `MVCI32.dll` J2534 driver, or OpenPort 2.0), and **BMW Scanner 1.4**. Use **Settings -> Advanced -> FTDI USB Mode** (`COM1 Serial` or `D2XX Bridge`) if an `0403:6001` cable needs a specific transport.
- **Optional `.NET` diagnostic tools (`Wine Mono 11.3.0`) `[Untested]`:** Tools requiring `.NET Framework`, such as **MultiECUScan** (Fiat/Alfa Romeo/Jeep) and **Nissan DataScan II/III** over `COM1`, once **Install .NET Runtime** is enabled in Settings.
- **Genuine signed binaries with unsigned D2XX shim `[Untested]`:** Unmodified signed Windows executables that check Authenticode (`WinVerifyTrust`) on `RT-USB.dll` / `ftd2xx.dll` may reject the unsigned bridge DLL over D2XX.

### Not Included / Out of Scope
- **Native diagnostic protocols:** OBDWine does not implement KWP1281, KWP2000, ISO 9141-2, TP2.0, UDS, or CAN in Kotlin or C. All vehicle protocol logic runs inside the user-supplied Windows software under Wine.
- **Heavy OEM suites & proprietary kernel-driver adapters:** Multi-dozen-GB dealer suites (`ODIS`, `ISTA+`, `XENTRY`/`DAS`, `VIDA`, `DiagBox`/`Lexia`) and non-FTDI/non-HID J2534 cables requiring custom Windows kernel `.sys` USB-bulk drivers (e.g. proprietary Mongoose, VXDIAG, ACTIA) are out of scope for unrooted userspace USB passthrough.

---

## Requirements & Setup Notes

- **Phone / Head Unit:** 64-bit ARM (`arm64-v8a`), Android 9.0+ (`minSdk = 28`, `targetSdk = 28`). Tested live on Google Pixel 8 Pro (Android 14–16). Root is not required.
- **Cable plug order (FTDI adapters):** Plug the USB-OTG adapter into the phone first and accept Android's USB permission dialog, then connect to the vehicle OBD-II socket (ignition ON).
- **OEM background & OTG notes:**
  - **Android head units (FYT/Teyes/TS10) / Xiaomi / Huawei:** Set OBDWine battery usage to **Unrestricted** (and allow Autostart / pop-up windows where applicable) so the system does not freeze background USB or X11 sessions.
  - **OnePlus / OPPO:** Enable **OTG Connection** in system settings and disable battery optimization to prevent the OS from turning off USB OTG after 10 minutes.

---

## Installation

### Pre-Built APK
1. Download an APK from **[GitHub Releases](https://github.com/TRESPSSR/OBDWine-Android/releases)**:
   - **Lean APK (`~26 MB`):** Smaller download; fetches and SHA-256-verifies the `~81 MB` Wine `11.18` runtime archive from GitHub Releases on first setup.
   - **Full APK (`~104 MB`):** Bundles the Wine `11.18` + FEXCore + `7zz` archive inside the APK for completely offline installs.
2. **Upgrading from `0.1.0-alpha.*`, pre-release `0.2.0-alpha.*` CI builds, or `VagWine v0.2.0`:** Uninstall `0.1.0-alpha.*` or CI debug builds once before installing signed releases. Formerly published as `VagWine` (`v0.2.0`), **OBDWine** keeps the same private signing key and internal package ID (`io.github.trespssr.vagwine`), so future `OBDWine` releases install in-place over `v0.2.0` and preserve your Wine prefix. The built-in update checker notifies you when a newer version is published.
3. Allow **"Install from Unknown Sources"** if Android prompts.
4. Open OBDWine and run the two one-time setup steps on Home:
   - **Step 1:** Tap **Install Runtime Engine**.
   - **Step 2:** Tap **Install App (.exe)** to pick your Windows installer (`.exe` or `.msi`), add a helper `.exe` if your adapter requires one, install any extra J2534 driver or optional `.NET` runtime from **Settings** if your software needs them, connect your USB-OTG cable, and tap **Launch**.

### Build from Source

Requires **JDK 17**, Android SDK Platform 35, Android NDK, `mingw-w64` (`i686-w64-mingw32-gcc`, `x86_64-w64-mingw32-gcc`), `bison`, `ninja`, and `xkb-data` (see [android-apk.yml](.github/workflows/android-apk.yml)):

```bash
git clone https://github.com/TRESPSSR/OBDWine-Android.git
cd OBDWine-Android
./scripts/build-xlorie.sh                  # Builds embedded arm64-v8a libXlorie.so + XKB data
./android-app/native-shims/build-shims.sh  # Cross-compiles rt-usb.dll and rtus64.dll
cd android-app
./gradlew :app:testLeanDebugUnitTest :app:lintLeanDebug :app:assembleLeanDebug
```

The Wine `11.18` Bionic ARM64EC + FEXCore + `7zz` bundle is built by [build-wine-bionic-arm64ec.yml](.github/workflows/build-wine-bionic-arm64ec.yml) from upstream `wine-11.18`, [wine-bionic-patches/](wine-bionic-patches/), and [fex-patches/](fex-patches/).

---

## Contributing

Bug reports, untested adapter results (working or failing), feature/hardware requests, and pull requests are welcome:

- **Bugs & USB adapter reports:** Open a [Bug / Cable Report](https://github.com/TRESPSSR/OBDWine-Android/issues/new?template=bug_report.yml) with your phone/head-unit model, Android version, adapter `VID:PID`, and session log (`Settings -> Advanced -> Log Detail Level` -> `USB Traffic` or `Crash Details`, then `Logs -> Share`).
- **New adapters or features:** Open a [Feature / Hardware Request](https://github.com/TRESPSSR/OBDWine-Android/issues/new?template=feature_request.yml) with the hardware `VID:PID`/chipset or use case.
- **Pull requests & log guide:** See [`CONTRIBUTING.md`](CONTRIBUTING.md).

---

## License

OBDWine (repository Kotlin, Java, Compose UI, C shim sources, and compiled APKs) is free software: you can redistribute it and/or modify it under the terms of the **GNU General Public License as published by the Free Software Foundation, either version 3 of the License, or (at your option) any later version** (`GPL-3.0-or-later`; see [`LICENSE`](LICENSE)).

See [`THIRD_PARTY_NOTICES.md`](THIRD_PARTY_NOTICES.md) for bundled component licenses and prior MIT-licensed contributor notices.
