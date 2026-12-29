# OBDWine

**OBDWine** is an open-source, multi-brand Android ARM64 compatibility utility for running user-owned Windows x86/x64 automotive diagnostic software over USB-OTG. It runs natively on unrooted Android with an embedded X11 display server and requires no Linux container, no PRoot, and no external display app.

---

## Disclaimer & Safety

- **Independent software:** This project is not affiliated with, endorsed by, or connected to any vehicle manufacturer or diagnostic software/hardware vendor. All product names, trademarks, and registered trademarks belong to their respective owners.
- **No proprietary files included:** OBDWine contains no Windows diagnostic executables, installers, fault-code databases, label files, or ODX/ROD data. You must supply your own licensed Windows software.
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
|  Native Android Bionic Wine 11.18 (r4, NDK API 28, no Debian)     |
|  - ARM64 Bionic Unix .so modules (incl. patched winebus.so)       |
|  - Patched FEXCore PE translators (libwow64fex / libarm64ecfex)   |
|  - Win32/Win64 PE D2XX shims (rt-usb / rtus64 / ftd2xx.dll)       |
|  - Native ARM64 7zz + optional Wine Mono 11.3.0 (.NET)            |
+-------------------------------------------------------------------+
```

- **Single-layer Bionic Wine `11.18` (`runtime-bionic-11.18-r4`):** Wine's Unix libraries are compiled directly against Android's Bionic NDK (API 28) instead of running an x86_64 glibc Wine build inside a Debian chroot or PRoot. That removes rootfs maintenance and avoids Android seccomp `SIGSYS` (`exit 159`) crashes seen on MediaTek, Xiaomi, and Huawei kernels. Wine stays pinned to `11.18` to preserve `hidclass.sys` multi-part Security Access framing (broken on `<=11.12`) without the `Options -> Config` SysLink hang introduced on `>=11.21`.
- **Patched FEXCore (`fex-patches/`):** Only Windows PE x86/x64 instructions are translated via `libwow64fex.dll` (32-bit) and `libarm64ecfex.dll` (64-bit). Includes `#DE` integer divide-by-zero forwarding (`EXCEPTION_INT_DIVIDE_BY_ZERO`) for Win32 SEH dispatch, nonfatal config fallback, and adaptive per-page hot-SMC promotion ([`fex-patches/03-adaptive-smc-full.patch`](fex-patches/03-adaptive-smc-full.patch)) to prevent repeated `NtProtectVirtualMemory` RX↔RWX thrashing on self-modifying or decrypting diagnostic binaries.
- **Embedded X11 (`libXlorie.so`):** Runs in a `:x11` process inside the same app UID alongside the foreground service, exposing a Unix `X0` socket to Wine with touch/trackpad switching, direct-touch double-tap snapping, right-click, window switcher, hold-drag positioning, virtual keyboard, pinch-zoom reset, and a `>128` X11 window guard (`MAX_TREE_CHILDREN 1024`, `MAX_VIEWABLE_WINDOWS 128`) for apps that pre-create hundreds of windows.
- **Direct USB-OTG passthrough (`UsbManager`):** Avoids `/dev/hidraw*` and `/dev/ttyUSB*` SELinux denials via three userspace bridges (disconnecting a cable fails closed and prompts to restart the session rather than hot-reattaching mid-session):
  - **FTDI D2XX bridge (`FtdiD2xxBroker` + `rt-usb.dll` / `rtus64.dll` / `ftd2xx.dll`):** Bridges FTDI direct-mode interfaces (OP-COM `0403:4F50`, Tactrix OpenPort `0403:CC4D`/`CC48`, Car2diag `0403:FA3E`/`FA3F`, `0403:FA20..FA3F` excluding HID `FA2E`/`FA2F`, or any FTDI `0403:*` adapter when **Settings -> USB & Cable -> FTDI USB Mode** is set to `D2XX Bridge`) over `127.0.0.1` TCP with 64 KB RX prefetch, per-session 128-bit auth token (`VAGWINE_FTDI_TOKEN`), full `FT_W32_*` serial API and blocking `FT_WaitOnMask`, dynamic USB manufacturer descriptors in `FT_EE_ReadEx`, auto-detection of vendor-renamed pure FTDI D2XX DLLs (e.g. `vdusb.dll` / `vdusb64.dll`, skipping hybrid DLLs), and automatic backup/restore of original DLLs across `syswow64`, `system32`, and app folders on teardown.
  - **USB-Serial PTY + synchronous control bridge (`FtdiPtyUsbTransport` + `SerialCtrlProtocol` + `libvagwine_pty.so` + `WineSerialPortRegistry`):** Bridges VCP serial adapters via `usb-serial-for-android` (`3.12.0`) and a JNI pseudo-terminal mapped to Wine `COM1` with a `1 ms` FTDI latency timer, `HKLM\Software\Wine\Ports` -> `DEVICEMAP\SERIALCOMM` registration, and a Unix-domain control socket (`VAGWINE_SERIAL_CTRL_SOCK`) forwarding arbitrary baud rates (`10400`/`115200`/`500000`), line control, DTR/RTS/modem lines, and HW FIFO purges (defaults to **Direct EXE** launch mode).
  - **Unified K-Line Fast/Slow Init coalescer (`KlineFastInitCoalescer`):** Shared by both the VCP (`COM1`) and D2XX bridges for `4800..10600` baud FTDI adapters, using a `CLOCK_MONOTONIC` deadline timer to coalesce ISO 14230-2 Fast Init (`25 ms` low / `50 ms` wake-up) and preserve 5-baud Slow Init stop-bit timing despite Wine/USB scheduling jitter.
  - **USB-HID bridge (`HidBrokerUsbTransport` + `wine-bionic-patches/`):** Bridges HID report descriptors and 64-byte interrupt IN/OUT transfers over `$TMPDIR/vcds-hid.sock` directly into native Bionic `winebus.so` (single-device socket per Wine session; swapping HID adapters while running requires relaunching the session).
- **Built-in offline update DNS filter (`VCDS_BLOCK_ROSSTECH=1`):** Default offline filter sinkholes legacy vendor update domains inside Wine `ws2_32` / `dnsapi` without modifying `/etc/hosts` (toggleable in Settings for online use).
- **Archive import, extra installers & `.NET` (`Wine Mono`):** **Install App (.exe / .zip / .7z)** and **Settings -> Diagnostic Software -> Run driver / add-on (.exe / .msi / .zip / .7z)** accept portable `.zip`/`.7z` archives (extracted via `7zz` with traversal checks) alongside `.exe`/`.msi` installers (e.g. user-supplied J2534 pass-thru DLLs via `msiexec /i`) without overwriting the selected launch executable. **Settings -> Wine Environment -> .NET Runtime (Wine Mono)** downloads and SHA-256-verifies `wine-mono-11.3.0-arm64.tar.xz` (`~43 MB`) outside `files/wine/` so it persists across Wine repairs; PE CLR (`.NET`) detection automatically surfaces a 1-tap **Install .NET Runtime** button on Home when the selected `.exe` requires `.NET`.

---

## Status & Hardware Support

### Verified & Community-Tested
- **Android 9.0–16 (`arm64-v8a`, unrooted):** Single-APK runtime (`~26 MB` lean APK + `~79 MB` SHA-256-verified `runtime-bionic-11.18-r4` archive, or `~105 MB` offline full APK), Material You dynamic theme, EN/RU/FR interface, Home **Windows App Encoding** selector (`Auto` / `CP1252` / `CP1251`, also in **Settings -> Diagnostic Software**), dedicated **USB & Cable** card (`FTDI USB Mode`: `Auto` / `COM1 Serial` / `D2XX Bridge`), **Log Detail Level** on both the **Logs** tab and **Settings -> Advanced**, direct `.exe`/`.msi`/`.zip`/`.7z` import, PE CLR (`.NET`) detection with 1-tap Home **Install .NET Runtime**, built-in head-unit file browser fallback, in-app Files & Reports browser, Settings **Launch executable** selector for multi-app prefixes, 6-stage system check, and GitHub Releases update checker.
- **Fast 32-bit installer unpack (`bin/7zz`):** Extracts 32-bit Windows installers and portable `.zip`/`.7z` archives directly into `drive_c` without running a Windows GUI setup wizard.
- **FTDI D2XX `0403:FA24` (VCDS):** Vehicle-tested on an Audi Q5 (`8R`) — `Options -> USB -> Test`, full **Auto-Scan**, individual ECU modules, live measuring values, `VC-Scope`, `LCode`, and prefix log/scan export.
- **Car2diag `vdusb.dll` / Vasya Diagnost:** Vehicle-tested on a VW Golf Mk6 via automatic vendor-renamed pure FTDI D2XX DLL detection.
- **FTDI `0403:6001` COM1 K-Line Fast/Slow Init (Chevrolet Explorer `1.7`):** Vehicle-tested on a Chevrolet Lacetti, with `1 MHz` logic-analyzer verification of ISO 14230-2 Fast Init (`25 ms` / `50 ms`) and 5-baud Slow Init timing.
- **OP-COM `0403:4F50` (`08/2010`):** Vehicle-tested on an Opel Tigra and benchmarked on a Pixel 8 Pro with `runtime-bionic-11.18-r4` AutoScan.
- **Ford FORScan (`COM1` serial):** Community-reported working.

### Experimental / `[Untested]`
- **Other FTDI D2XX PIDs (`0403:FA20`, `0403:FA23`, `0403:FA25`, `0403:FA30`) `[Untested]`**
- **STM32 & other USB-HID adapters (`0483:A0CB`, `0483:A00F`, `0483:5750`, `0403:FA2E`, `0403:FA2F`, USB HID class `0x03`) `[Untested on vehicles]`:** Verified with loopback HID probing and USB keepalive handling; not yet field-tested on a live vehicle.
- **BMW INPA & other multi-brand COM1 serial tools `[Untested]`:** FTDI `0403:6001` / `6010` / `6011` / `6014` / `6015` (plus any custom FTDI `0403:*`), WCH `CH340/CH340K/CH341/CH343/CH9102` (`1A86:7523`, `7522`, `5523`, `55D3`, `55D4`), Silicon Labs `CP210x/CP2105/CP2108` (`10C4:EA60`, `EA70`, `EA71`), Prolific `PL2303` (`067B:2303`, `23A3`–`23F3`), and `STM32 VCP` (`0483:5740`). Targets tools such as **BMW Standard Tools** (`INPA` / `NCS Expert` / `Tool32` over K+DCAN `0403:6001`), **VCDS-Lite / KKL**, and **FreeSSM** (Subaru).
- **Toyota Techstream / J2534 & other FTDI D2XX tools `[Untested]`:** **Toyota/Lexus Techstream** and **Honda HDS** (via FTDI-based XHorse Mini-VCI `0403:6001` + user-supplied `MVCI32.dll` J2534 driver, or Tactrix OpenPort `0403:CC4D`/`CC48`), and **BMW Scanner 1.4**. Use **Settings -> USB & Cable -> FTDI USB Mode** (`COM1 Serial` or `D2XX Bridge`) if an `0403:6001` adapter needs a specific transport.
- **Optional `.NET` diagnostic tools (`Wine Mono 11.3.0`) `[Untested]`:** Tools requiring `.NET Framework`, such as **MultiECUScan** (Fiat/Alfa Romeo/Jeep) and **Nissan DataScan II/III** over `COM1`, once **Install .NET Runtime** is completed on Home or in **Settings -> Wine Environment**. *(Note: `EasyHook` process-injection repacks such as `"FTDI ID Faker"` VAUX-COM are unsupported.)*
- **Genuine Authenticode-signed D2XX binaries `[Untested]`:** Unmodified signed Windows executables that enforce `WinVerifyTrust` on `rt-usb.dll` / `ftd2xx.dll` may reject the unsigned bridge DLL over D2XX.

### Not Included / Out of Scope
- **Native diagnostic protocols:** OBDWine does not implement KWP1281, KWP2000, ISO 9141-2, TP2.0, UDS, or CAN in Kotlin or C. All vehicle protocol logic runs inside the user-supplied Windows software under Wine.
- **Heavy OEM suites, `EasyHook` repacks & kernel-driver adapters:** Multi-dozen-GB dealer suites (`ODIS`, `ISTA+`, `XENTRY`/`DAS`, `VIDA`, `DiagBox`/`Lexia`), `EasyHook` injection repacks (e.g. `"FTDI ID Faker"` VAUX-COM), and non-FTDI/non-HID J2534 cables requiring custom Windows kernel `.sys` USB-bulk drivers (e.g. proprietary Mongoose, VXDIAG, ACTIA) are out of scope for unrooted userspace USB passthrough.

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
   - **Lean APK (`~26 MB`):** Smaller download; fetches and SHA-256-verifies the `~79 MB` `runtime-bionic-11.18-r4` Wine runtime archive from GitHub Releases on first setup.
   - **Full APK (`~105 MB`):** Bundles the `runtime-bionic-11.18-r4` (Wine `11.18` + FEXCore + `7zz`) archive inside the APK for completely offline installs.
2. **Upgrading from `v0.2.x` or `v0.3.0-beta.1–8`:** OBDWine preserves the signing key and internal package ID (`io.github.trespssr.vagwine`) so `v0.3.0` installs in-place over `v0.2.0` (formerly `VagWine`) and all `v0.3.0` betas. On Home, tap the 1-tap runtime update button to upgrade to `runtime-bionic-11.18-r4` while preserving your `drive_c/` software prefix. (If upgrading from old `0.1.0-alpha.*` or CI debug builds, uninstall once first.)
3. Allow **"Install from Unknown Sources"** if Android prompts.
4. Open OBDWine and run the two one-time setup steps on Home:
   - **Step 1:** Tap **Install Runtime Engine**.
   - **Step 2:** Tap **Install App (.exe / .zip / .7z)** to pick your Windows installer or portable archive, install any extra J2534 driver or optional `.NET` runtime if needed (Home surfaces a 1-tap **Install .NET Runtime** button automatically for `.NET` executables), connect your USB-OTG cable, and tap **Launch**.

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

- **Bugs & USB adapter reports:** Open a [Bug / Cable Report](https://github.com/TRESPSSR/OBDWine-Android/issues/new?template=bug_report.yml) with your phone/head-unit model, Android version, adapter `VID:PID`, and session log (set **Log Detail Level** on the **Logs** tab or in **Settings -> Advanced** to `USB Traffic` or `Crash Details`, then **Logs -> Share**).
- **New adapters or features:** Open a [Feature / Hardware Request](https://github.com/TRESPSSR/OBDWine-Android/issues/new?template=feature_request.yml) with the hardware `VID:PID`/chipset or use case.
- **Pull requests & log guide:** See [`CONTRIBUTING.md`](CONTRIBUTING.md).

---

## License

OBDWine (repository Kotlin, Java, Compose UI, C shim sources, and compiled APKs) is free software: you can redistribute it and/or modify it under the terms of the **GNU General Public License as published by the Free Software Foundation, either version 3 of the License, or (at your option) any later version** (`GPL-3.0-or-later`; see [`LICENSE`](LICENSE)).

See [`THIRD_PARTY_NOTICES.md`](THIRD_PARTY_NOTICES.md) for bundled component licenses and prior MIT-licensed contributor notices.
