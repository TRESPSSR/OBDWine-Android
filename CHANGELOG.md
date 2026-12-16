# Changelog

All notable changes to **VagWine-Android** are documented in this file.

The format follows [Keep a Changelog](https://keepachangelog.com/en/1.1.0/), and this project uses [Semantic Versioning](https://semver.org/spec/v2.0.0.html).

## [0.1.0-alpha.2] - 2026-12-16

### Added
- **Russian / Cyrillic (`ru_RU.UTF-8` / CP1251) support:**
  - Compiles and bundles Bookworm glibc `ru_RU.utf8` locale data into APK assets (`assets/shims/locales/ru_RU.utf8`), extracts them to `rootfs/usr/lib/locale`, and remaps `/usr/lib/locale` and `gconv` lookups in `libvagwine_arm64_compat.so` / `libandroid_hidraw_shim.so`.
  - Adds `WineLocaleManager` and **App Language / Encoding** (`Auto`, `Western (CP1252)`, `Russian (CP1251)`) in Settings to sync Wine `ACP=1251`, `OEMCP=866`, `MACCP=10007`, `Language=0419`, and Cyrillic `FontSubstitutes` automatically for localized Russian builds (`Code-RUS.dat`, `Labels/RUS`, `*-RUS.rod`).
- **Single-arch 32-bit NSIS extraction:** Supports single-binary 32-bit NSIS installers (`VCDS.exe` in addition to `VCDS-32.exe`), excludes `UnInstall.exe.nsis`, and clears stale primary binaries before extracting.
- **On-device multi-version check:** Verified launching and cable recognition across multiple diagnostic software versions including Russian Cyrillic builds on Pixel 8 Pro.

### Removed
- Removed the unused root chroot runtime (`RootShell`, `ChrootScriptBuilder`, `RootSysfsUsbTransport`, `ExecutionBackend.ROOT_CHROOT`, and rootfs path/repair settings) to keep maintenance focused on the non-root Direct Glibc backend.

## [0.1.0-alpha.1] - 2026-12-16

### Added
- Initial Android application release (**VagWine-Android**, `io.github.trespssr.vagwine`, `versionCode = 1`, `versionName = "0.1.0-alpha.1"`).
- Non-root Direct Glibc runtime bootstrapper (`arm64-v8a`) running Debian Bookworm slim libraries, `box64-android` (ARM64 Dynarec + Box32), and pinned Kron4ek Wine `11.18-staging-amd64-wow64` (`15f312effe798838d4877a37126509618b3f98759744b37aeda0c6f55875d99a`).
- Native `LD_PRELOAD` C shims compiled via Debian ARM64 cross-toolchain:
  - `libvagwine_net_filter.so` to block upstream update domain lookups inside the container unless disabled.
  - `libvagwine_arm64_compat.so` for Android 16 KB page-size / seccomp compatibility.
  - `libandroid_hidraw_shim.so` and `hidraw_probe` to bridge Android `UsbDeviceConnection` HID transfers to Wine.
- Cross-compiled MinGW Win32/Win64 PE D2XX shims (`rt-usb.dll`, `rtus64.dll`, 87 ordinals) paired with `FtdiD2xxBroker` over Android `UsbManager` -> loopback TCP for `0403:FA24`, `0403:FA20`, `0403:FA23`, `0403:FA25`, and `0403:FA30`, including 64 KB client RX prefetch and bulk USB IN draining. Live-tested on an Audi Q5 (`8R`) with `0403:FA24` (`Options -> USB -> Test`, `01-Engine`, `09-Cent. Elect.`, `17-Instruments`, Live Measuring Values, `VC-Scope`, and `LCode`).
- JNI PTY serial bridge (`libvagwine_pty.so` + `FtdiPtyUsbTransport` using `usb-serial-for-android:3.12.0`) mapping `0403:6001` (and VCP serial fallback) to Wine `COM1` with termios baud, line-coding, DTR, and RTS forwarding `[Untested on vehicle ECUs]`.
- Non-root HID broker (`HidBrokerUsbTransport`) over a local Unix socket for `0483:A0CB`, `0483:A00F`, and generic USB HID class `0x03` interfaces `[Untested on vehicle ECUs]`.
- Optional root sysfs backend (`RootSysfsUsbTransport`) supporting Debian ARM64 chroot mounts, `ftdi_sio` `new_id` binding, and `/dev/hidraw*` passthrough `[Untested on vehicle ECUs]`, with root-mode `EACCES`, XKB, and process stream fixes.
- PE32/PE32+ entry-point page parser computing `BOX64_NODYNAREC` ranges for protected loader executables, `BOX64_DYNAREC_CALLRET=0` default for Win32 SEH stability, plus SAF folder import and NSIS archive extraction.
- Foreground session service (`VagWineSessionService`), 6-stage headless self-test probe, async buffered diagnostic log writer/exporter (`LogRepository`), and optional Shizuku phantom-process helper.
- GitHub Actions workflow (`android-apk.yml`) running `shellcheck`, cross-compiled C/MinGW shim builds, unit tests, lint, 16 KB ELF alignment checks, and debug APK builds.

### Known Issues
- **No native diagnostic protocols:** KWP1281, KWP2000, ISO 9141-2, TP2.0, UDS, and CAN are not implemented natively in Kotlin/C; Windows diagnostic binaries execute under Box64 + Wine 11.18 WoW64.
- **Auto-Scan over `0403:FA24` awaiting live vehicle re-test:** 64 KB RX prefetch + bulk drain + async logging fixes were added for CAN Gateway TP2.0 timeouts and have not yet been re-tested on the car.
- **Other USB bridges unverified on live vehicles `[Untested]`:** FTDI VCP serial (`0403:6001` -> `COM1`), STM32 HID (`0483:A0CB` / `A00F`), non-`FA24` FTDI PIDs, and Root Sysfs mode remain untested against physical car ECUs.
- **Embedded X11 view incomplete `[WIP]`:** `EmbeddedX11Service`, `EmbeddedX11Activity`, and `PrebuiltLorieX11Host` are stubs without a bundled `libXlorie.so`; launching the GUI requires the external `com.termux.x11` (Termux:X11) APK installed alongside VagWine-Android.
- **Optional PRoot backend incomplete `[WIP]`:** `proot` binary is not bundled in the APK; only Direct Glibc (non-root) and KernelSU chroot (root) runtimes are functional.
- **Non-Play target SDK constraint & debug signing:** `targetSdk` is pinned to `28` with `extractNativeLibs="true"` so non-root `execve()` inside the app data directory works on Android 12–16 without W^X blocking; CI builds use an ephemeral debug keystore.
