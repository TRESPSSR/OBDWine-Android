# Changelog

All notable changes to **VagWine** are documented in this file.

The format follows [Keep a Changelog](https://keepachangelog.com/en/1.1.0/), and this project uses [Semantic Versioning](https://semver.org/spec/v2.0.0.html).

## [0.2.0-alpha.11] - 2026-12-19

### Added
- **Settings storage cleanup controls:** Added **Clean Caches** (clears installer/helper staging caches, download cache, `wine-tmp`, `fex-cache`, and re-runs prefix DLL deduplication) and **Reset App Files** (removes installed executables/helpers with confirmation while preserving `Logs/`, `Scans/`, `Debug/`, `Labels/User/`, `VCDS.CFG`, and the Wine runtime).
- **Responsive landscape layout:** Uses a left `NavigationRail` and tighter card spacing in landscape orientation to free vertical space on phones and Android head units.
- Unit tests covering `WineRuntimeUtils.cleanInstalledAppFiles` in both reinstall (`keepHelpers = true`) and full reset (`keepHelpers = false`) modes.

### Changed
- Removed the **Import Existing Folder** install flow (`OpenDocumentTree` and built-in folder picker) to prevent copying stray installers or incomplete directories over `drive_c/Ross-Tech/VCDS`.
- `NsisPackageExtractor` now prunes stale non-user app files before merging a validated 32-bit extraction (preserving helpers, `VIIPlusLoader/`, `Logs/`, `Scans/`, `Debug/`, `Labels/User/`, `VCDS.CFG`, and `MyAutoScan.txt`).
- `VagWineSessionService` now removes staged installers under `cache/vcds-installer/` when extraction/launch finishes, and `computeAppStorageBytes` counts both `filesDir` and `cacheDir`.
- Bumped `versionCode = 16` (`0.2.0-alpha.11`).

### Fixed
- **First-launch `:x11` ANR deadlock:** `EmbeddedX11Service` now waits for `CmdEntryPoint.Listener` (`onBroadcast` / `onBroadcastDelayed`) or a ready Unix `X0` socket before publishing `cmdEntryPoint` and `ACTION_X11_READY`, preventing `EmbeddedX11Activity` from calling `Renderer::setCursorWindow()` concurrently with `Renderer::init()`.
- **Owned/module child windows staying behind the main window:** Restored `WM_TRANSIENT_FOR` stacking for Wine's `override_redirect` dialog/module windows in `vagwine_x11_zorder.c` while keeping the `InputOnly` (`hdr + 12`) check, multi-node cycle guard, and non-transient `newly_mapped_win` focus filter; newly mapped transients (`saw_map == 1`) are no longer blocked by the manual window-cycle cooldown.
- **Grey status bar / cutout background strip:** Removed `Modifier.displayCutoutPadding()` from the outer `Scaffold` in `VagWineApp.kt` and synced the native Android window background drawable to Material You `colorScheme.surface` in `Theme.kt`.

## [0.2.0-alpha.10] - 2026-12-18

### Added
- Pre-release GPLv3 (`COPYING.GPLv3`) and third-party licensing (`THIRD_PARTY_NOTICES.md`) compliance alongside MIT app source licensing.
- Live USB hot-replug monitoring during active sessions with status bar notifications and teardown-safe guarding.
- Per-session random 128-bit auth tokens (`VAGWINE_FTDI_TOKEN`) for the `127.0.0.1` FTDI D2XX loopback broker (`CMD_AUTH`), bounded 64 KiB RX ring-buffer backpressure with overrun tracking, and configurable per-channel USB timeouts.
- Native `rt-usb.dll` / `rtus64.dll` Winsock loopback auth (`CMD_AUTH`), RX queue status query (`CMD_GET_QUEUE_STATUS`), timeout forwarding (`CMD_SET_TIMEOUTS`), `FT_SetEventNotification` Win32 event wakeup bridge, and atomic backup/restore of original FTDI DLLs.
- Native Bionic `winebus.sys` HID disconnect reset (`bus_android_usb.c`), `input_thread` join synchronization, and clean HID feature report framing.
- Persisted `check_updates_on_startup` toggle and explicit `manual` vs. startup update checks with prerelease/flavor filtering and failure/cache backoff.
- On-screen ECU coding/adaptation safety notice in Guide and Settings.

### Changed
- Raised `minSdk` from 26 to **28** (`Android 9.0+`) for `Bionic`/`libXlorie` API 28 compatibility, bumped `versionCode = 15` (`0.2.0-alpha.10`), and stripped unused `material-icons-extended` bloat via local vector drawables.
- Updated `CableDetector` so generic VCP serial adapters (FTDI `0403:6001`/`6010`/`6011`/`6014`/`6015`, CH340/CH341/CH9102, CP210x) default to `Direct EXE` launch mode and added `0403:FA2F` (USB-HID) / `0403:6011` (VCP) VID:PID detection.
- Hardened `LorieView` rendering and lifecycle: `volatile` native context pointer, Choreographer pause/resume sync, Back/volume/media hardware key passthrough, zoom-aware trackpad sensitivity, multi-window inset handling, 2560 px fullscreen framebuffer cap, 24bpp X11 wallpaper row-stride copy, and multi-node window Z-order cycle guards.
- Moved local file browser listing, wallpaper checks, and X11 server setup/cleanup onto IO/worker executors (`Dispatchers.IO` / `workerExecutor`) and fixed idle `LogRepository` polling.
- Removed unused `OfflineHostFilter.kt`, unused WOWBox64 packaging, unused `NODYNAREC` launch wiring, write-only `SessionState` fields, and `.rar` picker / `7zz` UnRAR support.

### Fixed
- Fixed tar extraction path-traversal sanitization in `WineRuntimeUtils.extractTarStream` so `../` prefixes are never stripped as leading `.` characters.

## [0.2.0-alpha.9] - 2026-12-18

### Added
- **Single-APK Embedded X11 (`libXlorie.so` + `:x11` service):** Bundles `arm64-v8a` `libXlorie.so` and XKB keymap data so Windows GUIs display inside `EmbeddedX11Activity` tied to the foreground session notification. Includes a collapsible toolbar (`Touch` / `Trackpad` toggle with calibrated pointer sensitivity, hold-drag window positioning, right-click, virtual keyboard, window switcher for modal dialogs behind main windows, pinch-zoom reset, and studio/custom backdrop wallpapers). No external X11 app is needed.
- **Native Android Bionic ARM64EC Wine `11.18` + Patched FEXCore:** Replaces Debian Bookworm glibc/PRoot/Box64 with Wine `11.18` Unix `.so` libraries compiled for Android NDK API 28, eliminating glibc seccomp `SIGSYS` (`exit 159`) crashes on MediaTek/Xiaomi/Huawei kernels.
  - Bundles `libwow64fex.dll` (32-bit x86) and `libarm64ecfex.dll` (64-bit x86_64) with `fex-patches/` (`01-div-by-zero-exception.patch` for `#DE` exception forwarding and `02-appconfig-nonfatal.patch`).
  - Integrates a native ARM64 Bionic USB-HID backend in `winebus.so` (`02-winebus-android-hid.patch`) reading from `$TMPDIR/vcds-hid.sock` without root or `LD_PRELOAD`.
- **Bundled Native ARM64 `bin/7zz` (`24.09`):** Extracts split (`VCDS-32.exe`) and single-arch (`VCDS.exe`) 32-bit NSIS installers directly inside the app directory without opening the GUI installer.
- **In-App Files & Reports Browser:** Added **Files & Reports** under Logs to open, share, save, or delete files inside `Logs`, `Debug`, `Scans`, `App Folder`, `Drive C`, and `App Logs`.
- **In-App Update Checker & Persistent Signing:** Checks GitHub Releases (ignoring runtime-asset tags) automatically every 24h and manually in Settings (`App & Updates`), showing an inline download/release-notes banner when a newer version is published. Configures persistent keystore signing plus `lean` and `full` offline build flavors.
- **Material You UI & Cable-Aware Setup UX:** Adopts Android 12+ dynamic colors with neutral tonal fallback and edge-to-edge layout, splits one-time setup from the daily launch dashboard, prompts on Home when an attached USB cable or selected mode expects an unadded helper `.exe`, and simplifies EN/RU copy.

### Fixed
- **USB & OEM Compatibility Hardening:** Added active USB OTG keepalive and OEM battery/autostart hints for OnePlus/OPPO (10-minute OTG shutoff), Xiaomi/Huawei, and Android head units; hardened FTDI D2XX loopback reconnection, `NativePty` file descriptor lifecycle, and HID broker socket cleanup.
- **X11 Surface & Lifecycle Races:** Cloned in-process `Surface` parcels before cross-process binder submission, deduplicated cursor binds so the cursor remains visible on launch, guarded `EmbeddedX11Service` against rapid double-start, and fixed `IntentReceiverLeaked` races in `VagWineSessionService`.
- **False Clean-Exit Display Error Banner:** Scoped `ExitCodeClassifier` to current-session logs, tagged headless bootstrap/prefix initialization output (`[prefix-init]`), and suppressed error banners when sessions exit cleanly (`code 0`).
- **Android 9 Head-Unit Compatibility:** Disabled Play dependency metadata blocks, added a built-in storage file/folder picker fallback when Android `DocumentsUI` is missing, enforced a `640px` minimum Full Screen X11 height for short ultrawide displays (`1280x480` -> `1708x640`) alongside an Android 9 `stableInsetBottom` fix, and hardened the X11 window stacking guard (`2000ms` timeout, auto-reconnect, and automatic raise/focus for newly mapped dialogs).
- **Wine Prefix Storage & Locale Ordering:** Added Wine prefix DLL symlink deduplication (reclaiming ~600+ MB on device), synced `CP1251` / `0419` registry values before `wineserver` startup for Russian builds, fell back cleanly from `Os.link` `EACCES` on Android `app_data_file`, and triggered `wineboot -u` on runtime tarball updates.

### Removed
- **Legacy Debian / PRoot / External X11 / Shizuku Dependencies:** Removed Debian Bookworm rootfs bootstrapping, `GlibcSeccompPatcher`, glibc `ru_RU.utf8` asset bloat, `x86_64`/`aarch64` `LD_PRELOAD` shims (`libvagwine_arm64_compat.so`, `libvagwine_net_filter.so`, `libandroid_hidraw_shim.so`, `hidraw_probe`), `Termux:X11` external dependency, and Shizuku helper code.

### Upgrade Notes
- Users upgrading from `0.1.0-alpha.1` or `0.1.0-alpha.2` must uninstall the older APK once because `0.2.0` introduces a persistent signing key. Subsequent updates install in-place without losing your Wine prefix.

## [0.1.0-alpha.2] - 2026-12-16

### Added
- Russian / Cyrillic (`ru_RU.UTF-8` / `CP1251`) support (`WineLocaleManager` and **App Language / Encoding** in Settings) with automatic detection for localized Russian builds (`Code-RUS.dat`, `Labels/RUS`, `*-RUS.rod`).
- Single-arch 32-bit NSIS extraction (`VCDS.exe` in addition to `VCDS-32.exe`) with stale binary cleanup.

### Removed
- Removed the unused KernelSU root chroot backend to focus maintenance on non-root execution.

## [0.1.0-alpha.1] - 2026-12-16

### Added
- Initial Android release (`io.github.trespssr.vagwine`, `versionCode = 1`).
- Non-root FTDI D2XX bridge (`rt-usb.dll`, `rtus64.dll` -> `FtdiD2xxBroker`, vehicle-tested on an Audi Q5 `8R` with `0403:FA24`), JNI PTY serial bridge (`COM1`), USB-HID broker, PE entry-point parser, foreground session service, 6-stage system check, and GitHub Actions CI (`android-apk.yml`).

### Known Issues
- **No native diagnostic protocols:** All diagnostic protocols run inside user-supplied Windows binaries under Wine.
- **`0.1.0` Linux/glibc seccomp limit:** Older `0.1.0` releases used a Debian glibc container that exited with code `159` (`SIGSYS`) on Xiaomi/Huawei/MediaTek kernels (superseded by Native Bionic Wine in `0.2.0`).
