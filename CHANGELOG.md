# Changelog

All notable changes to **OBDWine** are documented in this file.

The format follows [Keep a Changelog](https://keepachangelog.com/en/1.1.0/), and this project uses [Semantic Versioning](https://semver.org/spec/v2.0.0.html).

## [0.3.1-beta.2] - 2026-12-31

### Fixed
- **Bundled MSXML 3.0 SP7 (`msxml3.msi`) in `JetMdacManager`:** Fixes the `c0000005` crash when launching Toyota Techstream (and other COM XML apps) caused by dangling Wine 11.18 `syswow64/msxml3.dll` symlinks (no `libxml2`/`libxslt`). Extracts, verifies (SHA-256), installs `msxml3.dll`/`msxml3a.dll`/`msxml3r.dll`, registers `msxml3.dll` via `regsvr32`, and adds `"msxml3"="native,builtin"` to `DllOverrides`.
- **Upgraded marker & symlink checks:** Bumped marker to `.vagwine-jet-mdac-v2` (cleaning `.vagwine-jet-mdac-v1` on reinstall/removal) and tightened `isInstalledInPrefix` to reject symlinks so `beta.1` users can re-run the Settings installer to add MSXML 3.0.

### Changed
- **Version:** Bumped `versionCode = 30` (`0.3.1-beta.2`). Updated Jet/MDAC strings (EN/RU/FR) to ~13 MB and include MSXML 3.0.

## [0.3.1-beta.1] - 2026-12-30

### Added
- **Custom launch arguments & `.reg` import:** Added optional command-line launch arguments in Settings (e.g. `/395070/VM:1`), silent `.reg` registry import via Extra Installer, and automatic FTDI D2XX bridging inside J2534 `PassThruSupport` directories.
- **On-demand Jet 4.0 SP8 / MDAC 2.8 SP1 runtime:** Added `JetMdacManager` installer/uninstaller in Settings (~12 MB, SHA-256 verified, symlink-safe copying, optional VC6 `mfc42.dll`/`mfc42u.dll` when missing), enabled `err+oledb` in the Normal diagnostic preset, and added the `JET_OLEDB_MISSING` banner for apps using Microsoft Access/Jet databases (e.g. Toyota Techstream).
- **Built-in open-source Mini-VCI (`XHorse - MVCI`) J2534 driver:** Vendored and hardened MIT-licensed `falcon35180/MVCI-J2534` (`mvci32.dll`, no WinLicense, all 14 J2534 v04.04 exports, smart COM1/D2XX selection), added a 1-tap Settings installer/uninstaller (`MvciDriverInstaller`), and added automatic launch-time replacement of WinLicense-packed `MVCI32.dll` files inside J2534 directories.

### Changed
- **Version:** Bumped `versionCode = 29` (`0.3.1-beta.1`).

## [0.3.0] - 2026-12-29

Summary of changes from `v0.2.1` to `v0.3.0` (see `0.3.0-beta.1`–`beta.9` below for detailed per-beta history).

### Added
- **Multi-brand USB & FTDI expansion:** Added generic FTDI (`0403:*`), Car2diag (`FA3E`/`FA3F`), and PL2303/CH343/CP2108/STM32-VCP support alongside `COM1` registry mapping, 1 ms FTDI latency, `.msi` installer support, optional **Wine Mono** (`.NET`), and a dedicated **USB & Cable** card (`Auto` / `COM1 Serial` / `D2XX Bridge`).
- **Custom FTDI D2XX auto-shimming:** Auto-shims custom vendor FTDI D2XX DLLs (including Car2diag `vdusb.dll` and stdcall `_FT_*` exports for FTDI `03.02.16`).
- **Direct `.zip` / `.7z` import:** Install App and Extra Installer accept `.zip` and `.7z` archives directly with magic-byte detection, safe `7zz l -slt` pre-extraction validation, post-extract traversal checks, and `*Install*.exe` installer classification.
- **PE CLR `.NET` auto-detection & 1-tap Home install:** Detects `.NET` executables via PE DataDirectory[14] and surfaces an inline **Install .NET Runtime** prompt on Home when Wine Mono is missing, plus actionable exit-53 / missing-DLL / Wine Mono diagnostics.

### Fixed
- **Runtime `11.18-r4` (FEX + Wine serial/HID):** Includes adaptive per-page hot-SMC promotion (`fex-patches/03-adaptive-smc-full.patch` + `CONFIG_SMC_MTRACK` fix) and Wine `11.18-r2`/`r3` Android serial control bridge (`TCGETS2`/`TCSETS2` fallback, `PR_SET_TIMERSLACK=1`, and `winebus` locking fixes).
- **Unified VCP + D2XX `KlineFastInitCoalescer`:** Verified 1 MHz on `FT232RQ` across Fast Init, 5-baud Slow Init, and `4800..500000` baud with atomic `CLOCK_MONOTONIC` deadline timing and break-echo RX purge replay.
- **Full `FT_W32_*`, `FT_WaitOnMask`, `FT_EE_ReadEx`, and async TX reliability:** Replaced Win32 serial stubs with real implementations, added blocking `FT_WaitOnMask` and real USB manufacturer descriptor reporting, resolved OP-COM D2XX AutoScan/stall issues, and ensured async `tx_pump_thread` handles partial writes/`FT_IO_ERROR`.
- **UI/X11 & `.NET` banner accuracy:** Added direct-touch double-tap snapping, raised X11 window limits past 128 viewable windows, and guarded `err+mscoree` detection with `!hasWineMono` so installed Wine Mono does not trigger false missing-runtime banners.

### Changed
- **Multi-brand generalization & license:** Relicensed to `GNU GPLv3+` (`GPL-3.0-or-later`); generalized docs, PR/issue templates, and 3-locale strings (EN/RU/FR); fixed stale `Settings` navigation path hints (`guide_step5`, `banner_mono_missing_detail`); removed deleted `COPYING.GPLv3` from `android-apk.yml`; and added an immutable publish guard for `runtime-bionic-11.18-r4`.
- **Upgrade & version:** Bumped `versionCode = 28` (`0.3.0`). Updating from `v0.2.x` or `v0.3.0-beta.1`–`beta.8` prompts a 1-tap `runtime-bionic-11.18-r4` upgrade on Home while preserving `drive_c/`.

## [0.3.0-beta.9] - 2026-12-26

### Added
- **`.NET` (`Wine Mono`) auto-detection & Home 1-tap install (`PeHeaderParser`, `BionicRuntimeBootstrapper`, `SessionState`, `LauncherScreen`, `ExitCodeClassifier`, `AppSettings`, 3-locale strings):**
  - Parses PE DataDirectory[14] (CLR Runtime Header) for PE32 and PE32+ executables to detect `.NET` apps (e.g., `VAUX-COM` launcher binaries).
  - Surfaces a warning status, short explanation, live progress text, and 1-tap **Install .NET Runtime** button directly on Home when the active `.exe` requires `.NET` and Wine Mono is not installed.
  - Enables `err+mscoree` in `DiagnosticPreset.NORMAL` logs and classifies missing Wine Mono on silent non-zero exits (e.g., `code 255`).

### Fixed
- **FEX adaptive per-page hot-SMC promotion (`runtime-bionic-11.18-r4`, `fex-patches/03-adaptive-smc-full.patch`):** Fixes upstream `SMCDetectionDisabled != CONFIG_SMC_MTRACK` check and promotes hot RWX self-modifying/decrypting code pages after 4 faults to avoid repeated `NtProtectVirtualMemory` RX↔RWX thrashing (eliminates multi-minute OP-COM `08/2010` UI and AutoScan stalls while keeping `drive_c/` intact after the 1-tap runtime update on Home).

### Changed
- **Runtime upgrade & version:** Upgrades required Wine runtime to `runtime-bionic-11.18-r4` (prompts a 1-tap runtime update on Home while preserving `drive_c/`); bumped `versionCode = 27` (`0.3.0-beta.9`).

## [0.3.0-beta.8] - 2026-12-26

### Added
- **Direct `.zip` and `.7z` archive import (`AppFileImporter`, `LocalFilePickerDialog`, `VagWineViewModel`, `ExitCodeClassifier`):** Install App and Extra Installer now accept `.zip` and `.7z` packages directly alongside `.exe`/`.msi`, using magic-byte detection (`MZ`/`OLE`/`7z`/`ZIP`), safe listing + post-extract `canonicalPath` traversal checks, and `C.UTF-8` extraction via `7zz`.
- **Actionable exit-53 / missing-DLL / Wine Mono diagnostics (`ExitCodeClassifier`, 3-locale strings):** Distinguishes corrupted Wine prefix (`kernel32.dll`/core DLLs), missing `.NET` (`Wine Mono`), missing app DLLs (deduplicated, capped at 3 + `(+N)`), and generic `DLL_NOT_FOUND_53`.
- **Dedicated USB & Cable card & inline controls (`LauncherScreen`, `SettingsScreen`, `DiagnosticsScreen`, `CableDetector`):**
  - Hides the optional VCDS cable-loader prompt on Home for non-VCDS apps (e.g., OP-COM) and when only direct (`DIRECT_EXE`) cables are attached.
  - Surfaces **Windows App Encoding** (`Auto` / `CP1252` / `CP1251`) on Home and inside **Settings → Diagnostic software**.
  - Moves **FTDI USB Mode** (`Auto` / `COM1 Serial` / `D2XX Bridge`) into a dedicated **USB & Cable** card in Settings with clear guidance on when to pick `D2XX` vs `COM1` vs `Auto`.
  - Duplicates **Log Detail Level** on the **Logs** tab alongside **Settings → Advanced**.

### Fixed
- **OP-COM D2XX AutoScan freeze & 53 ms mid-packet stalls (`8ddd0af`):** Resolved D2XX AutoScan stall/freeze behavior on OP-COM interfaces.
- **Direct-touch double-tap snapping & `>128` X11 window guard (`DirectTouchDoubleTapSnapper`, `EmbeddedX11Activity`, `vagwine_x11_zorder.c`):** Added direct-touch double-tap snapping (`maxOf(doubleTapTimeout, 480ms)`, `±16×±10` fb px), suppressed trackpad drift during second-tap drag, and raised X11 tree limits (`MAX_TREE_CHILDREN 1024`, `MAX_VIEWABLE_WINDOWS 128`, batched two-pass `X11_QUERY_BATCH 64`) for apps like OP-COM that pre-create hundreds of windows.

### Changed
- **GPLv3 license (`bf52738`):** Relicensed the project under GNU GPLv3 or later (`GPL-3.0-or-later`).
- **Runtime reuse & version:** Reuses `runtime-bionic-11.18-r3` (no Wine runtime re-download needed when updating from `v0.3.0-beta.5`/`beta.6`/`beta.7`). Added unit tests in `CableDetectorTest`, `ExitCodeClassifierTest`, `DirectTouchDoubleTapSnapperTest`, and `AppFileImporterTest`; bumped `versionCode = 26` (`0.3.0-beta.8`).

## [0.3.0-beta.7] - 2026-12-24

### Fixed
- **Unified VCP + D2XX K-Line Fast Init & 5-Baud Slow Init timing (`KlineFastInitCoalescer`, `FtdiPtyUsbTransport`, `FtdiD2xxBroker`, `FtdiD2xxProtocol`, `vagwine_pty.c`):** Wired `KlineFastInitCoalescer` into `FtdiD2xxBroker` (preserving lock DAG `txSequenceLock -> usbIoLock -> coalescerLock`, `rxPurgeGateDepth`, and `THREAD_PRIORITY_URGENT_AUDIO` + `PR_SET_TIMERSLACK=1`), widened coalescing to `4800..10600` baud, anchored `t0` at `tBeforeOn` (`24.95 ms` break-off, `49.68 ms` TX, `3.5 ms` spin lead), raised `DEFER_MAX_NS` to `75 ms` (`MAX_SHIFT_NS = 85 ms`) so `40–55 ms` Wine jitter never falsely promotes Fast Init to Slow Init, added pre-TX `drainPendingTx` merging split Fast Init writes to `0.000 ms` P4 gap, added one-shot `postSlowInitShiftNs` (cleared by `onRxObserved()` past `40 ms` grace so ECU `W4` has zero delay) fixing 5-baud `10400`/`9600` stop-bit truncation (`158.76 ms -> 196.81–201.73 ms`), raised `MIN_FAST_INIT_BREAK_NS` to `15 ms`, prevented mid-break `DTR`/`RTS` changes from promoting/flushing breaks, synced cold-plug D2XX latency to `1 ms` (`2 ms` on FT232BM) on `start()`/`CMD_OPEN`, and added `resetForSessionBoundary()` cleanup. Verified 18/18 VCP + D2XX test groups at `1 MHz` on `FT232RQ` (`D2XX` Fast Init `25.004–25.082 ms` / `50.018–50.128 ms`, `VCP` Fast Init `24.510–25.565 ms` / `49.551–50.271 ms` with `0.000 ms` P4 gap, all 8 bauds `4800..500000` verified).
- **Full `FT_W32_*` Win32 serial API, blocking `FT_WaitOnMask`, and dynamic `FT_EE_ReadEx` (`vagwine_ftd2xx.c`, `FtdiD2xxProtocol`, `FtdiD2xxBroker`):** Replaced stubbed `FT_W32_*` calls with real `FT_W32_SetCommState`/`GetCommState`, `FT_W32_SetCommTimeouts`/`GetCommTimeouts` (fixing `5 s` read stall to `50 ms`), `FT_W32_ClearCommError` (`cbInQue`/`cbOutQue`), `FT_W32_EscapeCommFunction`, `FT_W32_SetCommMask`/`GetCommMask`/`WaitCommEvent`/`CancelIo`, and `w32_last_error` tracking; implemented real blocking `FT_SetWaitMask`/`FT_WaitOnMask` on a dedicated `wait_sock`; passed real USB `iManufacturer` descriptor (132 B `RpcDeviceInfoPayload`) to `FT_EE_ReadEx` instead of hardcoded strings; and fixed `1.5` stop-bit encoding in `FtdiD2xxProtocol.encodeDataWord`.
- **Stale shim & XKB extraction cache (`WineRuntimeUtils`, `BionicRuntimeBootstrapper`, `EmbeddedX11Runtime`):** Included installed APK `lastUpdateTime` and file size in `.vagwine-shims-ver` and `.obdwine-xkb-version` stamps so updated or same-version APKs always refresh `rt-usb.dll`/`rtus64.dll` and XKB assets.
- **Runtime reuse & version:** Reuses `runtime-bionic-11.18-r3` (no Wine runtime re-download needed when updating from `v0.3.0-beta.5`/`beta.6`). Expanded `KlineFastInitCoalescerTest`, `SerialCtrlProtocolTest`, `FtdiD2xxBrokerTest`, and `BionicRuntimeBootstrapperTest`; bumped `versionCode = 25` (`0.3.0-beta.7`).

## [0.3.0-beta.6] - 2026-12-24

### Fixed
- **ISO 14230-2 K-Line Fast Init coalescer (`KlineFastInitCoalescer`, `SerialCtrlProtocol`, `FtdiPtyUsbTransport`, `NativePty`, `vagwine_pty.c`):** Added an atomic bridge-side Fast Init coalescer with a JNI `CLOCK_MONOTONIC` `TIMER_ABSTIME` deadline timer (`aarch64`/`arm` `yield`, bounded `EINTR` handling). On `10400 baud` FTDI adapters, `T_iniL` and `T_Wup` improved from `26.45–27.08 ms` / `55.11–60.73 ms` (`5.63 ms` spread) to `24.68–25.02 ms` / `49.44–49.80 ms` (`0.36 ms` spread, `34 µs` software jitter) verified at `1 MHz` on `FT232RQ`, then centered with `+0.15 ms` / `+0.40 ms` trims (`24.65 ms` break-off, `49.40 ms` TX anchored to `t0`). Preserves mid-`T_iniH` `0x00` break-echo RX purge replay (immediate `PURGE_TX`, deferred `PURGE_RX`), 5-baud Slow Init (`203.06 ms/bit` verified), short-break clamping, `>64 B` flush-then-write, fail-closed `try/finally` break/RX-purge-gate cleanup, typed `WriteOutcome` (no blind retries; timeout never locks out session), FTDI-only coalescer gating, keepalive activity refresh, and `SerialCtrlDispatcher` redundant `setParameters` dedup (never lets `FtdiSerialDriver.setParameters()` clear `BREAK=ON`).
- **Runtime reuse & version:** Reuses `runtime-bionic-11.18-r3` (no Wine runtime re-download needed when updating from `v0.3.0-beta.5`). Added `KlineFastInitCoalescerTest` and expanded `SerialCtrlProtocolTest`; bumped `versionCode = 24` (`0.3.0-beta.6`).

## [0.3.0-beta.5] - 2026-12-23

### Fixed
- **Isolated Wine `11.18-r3` runtime timing & locking (`runtime-bionic-11.18-r3`):** Added `prctl(PR_SET_TIMERSLACK, 1)` in `wineserver` (`server/main.c`) and Wine client serial threads (`dlls/ntdll/unix/serial.c`), dynamic `dlsym(RTLD_DEFAULT, "epoll_pwait2")` lookup in `server/fd.c` (zero raw syscall risk on Android < 14), cached `TCGETS2`/`TCSETS2` denial and `VAGWINE_SERIAL_CTRL_SOCK` env lookup, `set_line_control` early intercept (fixes `STOPBITS_1_5`/`MARK`/`SPACE`), combined `set_handflow` DTR+RTS RPC, `get_hand_flow` error-branch `stat = 0`, coalesced `winebus` `broker_rpc_call` stack buffers, unlocked `android_bus_lock` <-> `dev->lock` transitions in `bus_android_usb.c`, and `shutdown()` before pipe wake in `android_usb_bus_stop`. Preserves immutable `runtime-bionic-11.18` and `runtime-bionic-11.18-r2`.
- **FTDI D2XX latency stall, purge races & native shim (`FtdiD2xxBroker`, `FtdiD2xxProtocol`, `vagwine_ftd2xx.c`):** Eliminated mid-frame RX stalls by setting `THREAD_PRIORITY_URGENT_DISPLAY`, removing per-packet `bulkInLoop` allocations (`n == 2` fast path, `stripBulkInPacketsInto`, slice `appendIfPurgeGenMatches`), moving all `onLog` calls strictly after `writeResponse()` and outside `usbIoLock`, and fixing `shouldDropAfterPurge` (`purgeInFlight` checked first) plus `FtdiRingBuffer.read` concurrent-purge abort. Added partial/first-idle timeout diagnostics after recent RX, `CMD_CLOSE` handle CAS, `SIO_RESET(0)` break-bit clear, and bounded RPC thread joins in `stop()`. In `vagwine_ftd2xx.c`, snapshotted `rx_buf_cs` before `rpc_ctrl`, re-checked `ev_cs` before `SetEvent` without blind `Sleep(10)`, moved `shutdown()` inside `sock_cs`, aligned `write_timeout_ms = 2000` (skipping redundant `CMD_SET_TIMEOUTS`), and routed `FT_GetDeviceInfo`/`FT_EE_ReadEx` over `rpc_ctrl`.
- **COM1 KWP2000 Fast Init timing & break-echo guard (`FtdiPtyUsbTransport`, `SerialCtrlProtocol`, `NativePty`, `vagwine_pty.c`):** Added `THREAD_PRIORITY_AUDIO` + `NativePty.setTimerSlackNs(1L)` on `ctrl-c`/`ftdi-tx`/`ftdi-rx`, skipped redundant `SIO_RESET_PURGE_TX` when `txDirtySincePurge` is false (always running PTY TX flush and HW+PTY RX purge), added `ptyRxLock` + `shouldDropRxAfterPurge` to drop pre-purge `0x00` K-Line break echoes, deferred `SerialCtrlDispatcher` logging outside `stateLock` with `ERR_ENODEV` on detach, reused 20B response buffers + zero-copy `NativePty.write(fd, buf, offset, rem)`, added overflow-safe 4 KiB stack buffers + non-blocking `recv(..., MSG_DONTWAIT)` fast path + 5-arg `writeAll(..., timeoutMs)` in `vagwine_pty.c`, and cleaned up `com1`/unexpected TX disconnects safely.
- **Logging, Compose churn & service lifecycle (`LogRepository`, `VagWineApp`, `DiagnosticsScreen`, `VagWineSessionService`):** Replaced `synchronized(timeFormat)` with `ThreadLocal`, added monotonic `LogEntry` IDs + `entries` flow + `syncUiSnapshot()`, gated 4000-line snapshots on `subscriptionCount > 0` (coalescing `writer.flush()`), assigned StateFlows strictly outside `lock`, moved log collection out of root `VagWineApp` into `SessionLogView` (`key = { it.id }`), fixed `isJobFinishing` relaunch teardown leaks via `teardownMutex`/`sessionGen`, moved `onDestroy()` teardown onto a daemon thread, skipped redundant detach Binder IPC when `deviceId != null`, and avoided double-timestamped `[`-prefixed USB hex dumps.
- **HID, FEX, installers, X11 & ViewModel:** Fixed `FEX_HALFBARRIERTSOENABLED="0"` and added `FEX_SILENTLOG="1"` outside `LOADER_CRASH`, propagated 1 ns timer slack across Wine/wineserver spawns, switched `NORMAL` `WINEDEBUG` to `"-all,err+winediag,err+module,err+process"`, updated bootstrapper to `11.18-r3` with ABI/space checks in `importArchive`, bumped HID `UsbRequest` queue depth `4 -> 8` with copy-and-requeue before forward/log and 200 ms `ROLE_DATA` write timeout, honored `deviceNode` in `AndroidUsbManagerTransport`, fixed `AppFileImporter` CP1251/IBM866 ZIP scoring and `7zz l` error/2 GiB/cancel guards, added `NsisPackageExtractor` `-bb0 -bso0` + same-FS rename fast path, switched `PeHeaderParser` to `RandomAccessFile`, added probe cancellation and `executeProcess` interrupt cleanup + 64 KiB tar buffer + `sync = false` ephemeral shim staging, cached `system.reg` COM1 and BMP wallpaper stamps, cleared `vagwine_x11_zorder.c` active fds under `g_guard_mu` + pipelined X11 queries + 20 ms debounce, paused pointer holds and idle `LorieView` `cursorPlacer` callbacks, guarded `<= 0` surfaces and lowered X11 poll backoff to 25–50 ms, and gated `VagWineViewModel` storage scans with a 60s TTL.
- **Tests & version:** Added `LogRepositoryTest`, expanded 13 unit test suites covering all fixed paths; bumped `versionCode = 23` (`0.3.0-beta.5`).

## [0.3.0-beta.4] - 2026-12-23

### Fixed
- **Android `COM1` arbitrary baud rate & K-Line `SET_BREAK` control bridge (`runtime-bionic-11.18-r2`):** Patched Wine `11.18` `dlls/ntdll/unix/serial.c` (`03-android-serial-ctrl.patch`) with a `TCGETS2`/`TCSETS2` -> `TCGETS`/`TCSETS` fallback (fixing Android SELinux `Permission denied` errors on `/dev/pts/*`) and a synchronous Unix-domain serial control socket (`VAGWINE_SERIAL_CTRL_SOCK` -> `FtdiPtyUsbTransport` + `SerialCtrlProtocol`). Forwards arbitrary baud rates (`10400`, `115200`, `500000`, etc.), line control, K-Line `SET_BREAK_ON`/`SET_BREAK_OFF` (Fast/Slow Init), DTR/RTS/modem lines, and hardware FIFO purges directly to `usb-serial-for-android`, while disabling stale PTY `termios` overwrites whenever the control socket is active.
- **FTDI D2XX disconnect & recovery hardening (`FtdiD2xxBroker`, `FtdiD2xxProtocol`, `vagwine_ftd2xx.c`, `HidBrokerProtocol`):** Fixed inverted chip-centric FTDI `SIO_RESET_PURGE` values (`FT_PURGE_RX -> 2`, `FT_PURGE_TX -> 1`), caught `handleClient` `IOException` crashes, and added preemption-safe post-purge reply preservation (`shouldDropAfterPurge` + `FtdiRingBuffer` purge-generation guard). Cut 1-byte `FT_Write` latency via coalesced 1-`send`/1-`recv` RPCs, cached socket timeouts, `BufferedInputStream`, unlocked hex-dump logging, and fast LUT formatting; split `rx_io_cs`/`rx_buf_cs` (with `WSAEINTR` retry and `DllMain` CS cleanup); fixed `FT_SetEventNotification` CPU spin / event loss, `FT_SetTimeouts(h, 0, ...)` infinite reads, multi-channel `wIndex` / BM latency clamping, and dynamic bulk-IN timeouts with capped `ENDPOINT_HALT` recovery.
- **Sibling `COM1` PTY & USB-HID transport hardening (`FtdiPtyUsbTransport`, `HidBrokerUsbTransport`, `vagwine_pty.c`, `NativePty`, `VagWineSessionService`):** Added non-retrying `SerialTimeoutException` recovery (`2500 ms` write timeout, no blind TX resends or false lockouts), shared `ctrlServerFd`/`shutdownFd` teardown joining workers before USB close, directional post-purge PTY flushing (`NativePty.flushPty`), `nativeReadExact` in-flight partial-frame framing guard (`-ECONNRESET`) with `accept4` `EINTR` handling, race-free HID `shutdownFd`-join-close teardown with unlocked `forwardInputReport`, and a `CancellationException`-preserving `detachChannel` guard.
- **Unix socket peer-credential check (`vagwine_pty.c`):** Added `SO_PEERCRED` UID verification in `nativeAcceptUnixClient` for both the HID and serial control sockets.
- **Isolated runtime revision & auto-upgrade (`BionicRuntimeBootstrapper`):** Published the updated Wine runtime separately to `runtime-bionic-11.18-r2` (leaving `v0.2.1`'s `runtime-bionic-11.18` untouched) with a `.vagwine-runtime-rev` marker (`11.18-r2`) so updaters from `beta.3` are prompted to run the 1-tap Wine setup on Home while preserving installed Windows apps in `drive_c/`.
- **Tests & version:** Added `SerialCtrlProtocolTest` and `BionicRuntimeBootstrapperTest`, expanded `FtdiD2xxBrokerTest`, `HidBrokerProtocolTest`, `BionicArm64ecEngineTest`, and `AppUpdateCheckerTest`; bumped `versionCode = 22` (`0.3.0-beta.4`).

## [0.3.0-beta.3] - 2026-12-22

### Fixed
- **FTDI `03.02.16` / Car2diag `vdusb.dll` auto-shimming:** Updated `PeHeaderParser.inspectFtdiD2xxDll` to recognize x86 `__stdcall`-decorated FTDI static-init exports (`_FT_Initialise@0`, `_FT_Finalise@0`, and `_FT_*` prefix) so official FTDI `03.02.16` renamed DLLs like Car2diag `vdusb.dll` are shimmed automatically instead of being skipped as hybrid, while continuing to skip genuinely non-FTDI exports.
- **Tests & version:** Added regression tests in `PeHeaderParserTest`; bumped `versionCode = 21` (`0.3.0-beta.3`).

## [0.3.0-beta.2] - 2026-12-22

### Added
- **Wildcard FTDI `0403:*` USB detection & Car2diag PIDs:** Replaced per-PID FTDI entries in `device_filter.xml` with `<usb-device vendor-id="1027" />` (without widening to generic HID/CDC classes) and added generic FTDI bulk-interface fallback in `AndroidUsbManagerTransport` and `VagWineSessionService` so custom FTDI EEPROM adapters prompt for USB permission and connect automatically. Added explicit catalog entries for Car2diag HEX-USB (`0403:FA3E`, `0403:FA3F`) and Ross-Tech (`0403:FA21`, `0403:FA22`, `0403:FA26`), and widened automatic D2XX routing to `0x0403:0xFA20..0xFA3F` (excluding HID `FA2E`/`FA2F`).
- **Auto-shimming of vendor-renamed FTDI D2XX DLLs:** Added PE32/PE32+ export-table inspection (`PeHeaderParser.inspectFtdiD2xxDll`) so pure FTDI D2XX libraries renamed by vendors (such as Car2diag `vdusb.dll` / `vdusb64.dll` and `ftd2xx64.dll`) are detected and backed up/shimmed automatically in the app folder (and when already present in `syswow64`/`system32`), while hybrid or non-FTDI DLLs with non-`FT_*` exports are skipped.
- **Extended non-FTDI USB-serial adapters:** Added WCH `CH340K` / `CH343` (`1A86:7522`, `55D3`), Silicon Labs `CP2108` (`10C4:EA71`), Prolific `PL2303` family (`067B:2303`, `23A3`–`23F3`), and `STM32 Virtual COM Port` (`0483:5740`) to `device_filter.xml` and `CableCatalog` (all kept off the D2XX broker and filtered against non-diagnostic USB classes).

### Fixed
- **Stage 6 USB probe mode consistency:** Updated `SixStageProbeRunner` to respect **Settings -> Advanced -> FTDI USB Mode** (`CableCatalog.shouldUseFtdiD2xx`) instead of hardcoding `isDirectFtdiD2xx`.
- **64-bit `ftd2xx.dll` bitness detection & `ProbeTable` registration:** Added `PeHeaderParser.isPe64Bit` (handling `IMAGE_FILE_DLL` images, which `parseEntryPage` rejects), fixed `FtdiPtyUsbTransport.buildCustomProbeTable()` to call `addProduct` directly instead of invalid `findDriver(Int, Int)`, and made `FtdiProbeTableTest` JVM-safe without Android `Pair` stubs.
- **Tests & version:** Expanded `CableDetectorTest`, `FtdiProbeTableTest`, and `PeHeaderParserTest`; bumped `versionCode = 20` (`0.3.0-beta.2`).

## [0.3.0-beta.1] - 2026-12-21

### Added
- **COM1 serial registry & 1 ms FTDI latency (`WineSerialPortRegistry`, `FtdiPtyUsbTransport`):** Writes `[Software\Wine\Ports]` `"COM1"` into `system.reg` before `wineserver` starts so Wine `11.18` `mountmgr.sys` populates `HKLM\HARDWARE\DEVICEMAP\SERIALCOMM`, and sets FTDI latency timer to `1 ms` on the active interface channel (targets FORScan, BMW INPA/NCS Expert/Tool32, VCDS-Lite, FreeSSM).
- **Standard `ftd2xx.dll` staging, new FTDI VID:PIDs & `FTDI USB Mode`:** Stages standard `ftd2xx.dll` (32-bit/64-bit) alongside `RT-USB.dll`/`RTUS64.dll` with automatic multi-dir backup/restore; adds OP-COM (`0403:4F50`) and Tactrix OpenPort 2.0/1.3 (`0403:CC4D`, `0403:CC48`) to `CableDetector` and `device_filter.xml`; adds persisted **Settings -> Advanced -> FTDI USB Mode** (`Auto` / `COM1 Serial` / `D2XX Bridge`).
- **Secondary `.exe` / `.msi` installer runner & depth-4 app discovery:** Launches `.msi` files via `msiexec /i`, adds **Settings -> Diagnostic Software -> Run driver / add-on (.exe / .msi)** (preserves existing primary app without hijacking), raises `discoverInstalledApps` walk depth from `3` to `4` (catches nested apps such as `Toyota Diagnostics\Techstream\bin\MainMenu.exe`), and adds multi-brand primary executable hints.
- **Optional on-demand `.NET` runtime (`WineMonoManager`):** Adds **Settings -> Wine Environment -> .NET Runtime (Wine Mono)** to download, SHA-256-verify, and install `wine-mono-11.3.0-arm64.tar.xz` (`~43 MB`) outside `files/wine/` so it persists across Wine repairs (targets `.NET` tools such as MultiECUScan and Nissan DataScan II/III).
- **Localization & tests:** Added 14 EN/RU/FR string keys (`230` total, 3-locale parity verified) plus `WineSerialPortRegistryTest`, `WineMonoManagerTest`, and expanded cable/engine/discovery tests.

### Notes
- Pre-release test build published from `feat/multi-brand-obd` (`versionCode = 19`). Signed with the same private release key as `v0.2.0`/`v0.2.1` for in-place updates; stable `v0.2.1` remains the `Latest` release.

## [0.2.1] - 2026-12-20

### Changed
- **Renamed to OBDWine (`TRESPSSR/OBDWine-Android`):** Renamed the app display name (EN/RU/FR), GitHub repository, documentation, log export filenames, and API/runtime URLs from `VagWine` (`VagWine-Android`) to `OBDWine` (`OBDWine-Android`). Preserved `applicationId = io.github.trespssr.vagwine`, signing key, and runtime asset filename (`vagwine-11.18-bionic-arm64ec.tar.xz`) so future releases install in-place over `v0.2.0`.
- **Settings Quick Guide placement & styling:** Bumped `versionCode = 18` (`0.2.1`), moved **Step-by-Step Guide** in Settings directly above **Diagnostic Software** and **Wine Environment** with Material You accent highlighting (`primaryContainer` + border + info icon + safety note).

### Added
- **French localization & Android 13+ language picker (PR #2):** Added `values-fr/strings.xml` (`216` keys, enforced by `StringResourcesParityTest`), native per-app language selection (`InterfaceLanguageCard` / `locale_config.xml`), split Settings sections (`Diagnostic Software` / `Wine Environment`), button wrapping fixes, and brand-neutral wallpaper labels (`Sport Wagon & Robot`, `Sport Coupe & Robot`).

### Fixed
- **Fail-closed USB disconnect & native C-shim stability:** Removed race-prone mid-session USB auto-reconnect (`reattachDevice`) across FTDI D2XX, FTDI PTY, and USB-HID bridges in favor of fail-closed disconnect with a localized restart banner/toast (`display_usb_lost_restart` / `display_usb_lost_notice`). Fixed `vagwine_ftd2xx.c` locking, `FT_Close` socket shutdown/quarantine, event-thread refcounting, HID `accept()` `-EBADF` spin, PTY partial writes without blind TX retries, composite unknown USB exclusion (`X1`), and `UsbPermissionHelper` receiver registration cleanup.
- **Unrestricted multi-app, Cyrillic & archive handling:** Preserved Unicode filenames (Cyrillic/French accents) in `AppFileImporter`, added `UTF-8 -> IBM866 -> windows-1251 -> IBM437` ZIP fallback extraction with `destDir` wipe and 20k-entry / 2 GiB caps on `7z`, prioritized primary apps over helpers in mixed archives, bypassed helper substitution in `AUTO` mode for custom non-VCDS `.exe`s, fixed `NsisPackageExtractor` `VCDS-Config.exe` filtering, added `VD.exe` CP1251 detection, and validated COFF `Machine`/non-DLL flags in `PeHeaderParser`.
- **Runtime staging swap, X11, UI & CI hardening:** Switched runtime installs/imports to atomic `wine.staging` swap with rollback, fixed `extraOverrides` `;` separator, fixed `wine_locale`/`wallpaper` pre-kill stale registry reads, fixed `vagwine_x11_zorder.c` multi-sibling stacking and instant wake shutdown, switched `vagwine_x11_bg.c` previous-pixmap cleanup to `KillClient`, made XKB extraction atomic with `fr` symbols, fixed `LorieView` clipboard/pinch/cutout handling, moved `probeStages`/banners inside the scrollable log list, added `Snackbar` notices and reactive busy states, fixed Settings Launch Executable selector disambiguation and button wrapping, and scoped release signing secrets with `-PrequireReleaseKeystore=true` in `android-apk.yml`.
- **Wine 11.18 Bionic runtime hardening:** Hardened `bus_android_usb.c` with strict lock ordering, exclusive `android_data_fd` ownership in `android_usb_bus_wait()`, non-blocking control-pipe wake/shutdown, and transient `ctrl_fd` reconnection (without blind TX retries); replaced the static 39-bit VA cap in `virtual.c` with dynamic clamping for 16 KB Android 15–17 kernels; fixed `wow64/syscall.c` `HODLL` buffer sizing and colon-separated `XDG_DATA_DIRS` parsing in `server/unicode.c`; expanded offline `ws2_32` host blocking to localized distributor update domains; enforced strict 16 KB ELF LOAD alignment on all bundled ELFs (including `wine-preloader` and NDK-built `libXcursor.so`); and pinned SHA-256 checksums for CI runtime build downloads.
- **Home status row & filename wrapping:** Fixed Home status card (`StatusIndicatorRow`) layout and right-edge alignment where a competing `Spacer` weight and single-line clipping truncated executable/helper names and USB cable names/VID:PID, and allowed long executable filenames in Settings chips, Files & Reports, and the built-in file picker to wrap cleanly (`maxLines = 2`).

### Upgrade Notes
- Installs in-place over privately signed `VagWine v0.2.0` (`io.github.trespssr.vagwine`) while preserving your Wine prefix, installed software, and logs. After updating in-place from `v0.2.0`, tap **Settings -> Wine Environment -> Repair Wine** once to pull the updated `runtime-bionic-11.18` archive.

## [0.2.0] - 2026-12-19

### Added
- **Single-APK Embedded X11 (`libXlorie.so` + `:x11` service):** Bundles `arm64-v8a` `libXlorie.so` and XKB keymap data so Windows GUIs display inside `EmbeddedX11Activity` tied to the foreground session notification. Includes a collapsible toolbar (`Touch` / `Trackpad` toggle with calibrated pointer sensitivity, hold-drag window positioning, right-click, virtual keyboard, window switcher for modal dialogs behind main windows, pinch-zoom reset, and studio/custom backdrop wallpapers). No external X11 app is needed.
- **Native Android Bionic ARM64EC Wine `11.18` + Patched FEXCore:** Replaces Debian Bookworm glibc/PRoot/Box64 with Wine `11.18` Unix `.so` libraries compiled for Android NDK API 28, eliminating glibc seccomp `SIGSYS` (`exit 159`) crashes on MediaTek/Xiaomi/Huawei kernels.
  - Bundles `libwow64fex.dll` (32-bit x86) and `libarm64ecfex.dll` (64-bit x86_64) with `fex-patches/` (`01-div-by-zero-exception.patch` for `#DE` exception forwarding and `02-appconfig-nonfatal.patch`).
  - Integrates a native ARM64 Bionic USB-HID backend in `winebus.so` (`02-winebus-android-hid.patch`) reading from `$TMPDIR/vcds-hid.sock` without root or `LD_PRELOAD`, with disconnect reset (`bus_android_usb.c`), `input_thread` join synchronization, and clean HID feature report framing.
- **Hardened FTDI D2XX loopback bridge:** Adds per-session random 128-bit auth tokens (`VAGWINE_FTDI_TOKEN`) for the `127.0.0.1` loopback broker (`CMD_AUTH`), bounded 64 KiB RX ring-buffer backpressure with overrun tracking, configurable per-channel USB timeouts, `CMD_GET_QUEUE_STATUS`, `CMD_SET_TIMEOUTS`, `FT_SetEventNotification` Win32 event wakeup bridge, and atomic backup/restore of original FTDI DLLs.
- **Live USB hot-replug monitoring:** Tracks USB attach/detach during active sessions with status bar notifications and teardown-safe guarding.
- **Bundled Native ARM64 `bin/7zz` (`24.09`):** Extracts split (`VCDS-32.exe`) and single-arch (`VCDS.exe`) 32-bit NSIS installers directly inside the app directory without opening the GUI installer.
- **In-App Files & Reports Browser:** Added **Files & Reports** under Logs to open, share, save, or delete files inside `Logs`, `Debug`, `Scans`, `App Folder`, `Drive C`, and `App Logs`.
- **Settings storage cleanup controls:** Added **Clean Caches** (clears installer/helper staging caches, download cache, `wine-tmp`, `fex-cache`, and re-runs prefix DLL deduplication) and **Reset App Files** (removes installed executables/helpers with confirmation while preserving `Logs/`, `Scans/`, `Debug/`, `Labels/User/`, `VCDS.CFG`, and the Wine runtime).
- **Responsive landscape layout:** Uses a left `NavigationRail` and tighter card spacing in landscape orientation to free vertical space on phones and Android head units.
- **In-App Update Checker & Private Persistent Signing:** Checks GitHub Releases (ignoring runtime-asset tags) automatically every 24h and manually in Settings (`App & Updates`), with persisted `check_updates_on_startup` toggle, explicit `manual` vs. startup checks, prerelease/flavor filtering, and failure/cache backoff. Configures persistent keystore signing plus `lean` and `full` offline build flavors.
- **Material You UI & Cable-Aware Setup UX:** Adopts Android 12+ dynamic colors with neutral tonal fallback and edge-to-edge layout, splits one-time setup from the daily launch dashboard, prompts on Home when an attached USB cable or selected mode expects an unadded helper `.exe`, includes on-screen ECU coding/adaptation safety notices in Guide and Settings, and simplifies EN/RU copy.
- **Licensing compliance:** Added GPLv3 (`COPYING.GPLv3`) and third-party notices (`THIRD_PARTY_NOTICES.md`) alongside MIT app source licensing.
- Unit tests covering `WineRuntimeUtils.cleanInstalledAppFiles` in both reinstall (`keepHelpers = true`) and full reset (`keepHelpers = false`) modes.

### Changed
- Raised `minSdk` from 26 to **28** (`Android 9.0+`) for `Bionic`/`libXlorie` API 28 compatibility, bumped `versionCode = 17` (`0.2.0`), and stripped unused `material-icons-extended` bloat via local vector drawables.
- Updated `CableDetector` so generic VCP serial adapters (FTDI `0403:6001`/`6010`/`6011`/`6014`/`6015`, CH340/CH341/CH9102, CP210x) default to `Direct EXE` launch mode and added `0403:FA2F` (USB-HID) / `0403:6011` (VCP) VID:PID detection.
- Hardened `LorieView` rendering and lifecycle: `volatile` native context pointer, Choreographer pause/resume sync, Back/volume/media hardware key passthrough, zoom-aware trackpad sensitivity, multi-window inset handling, 2560 px fullscreen framebuffer cap, 24bpp X11 wallpaper row-stride copy, and multi-node window Z-order cycle guards.
- Moved local file browser listing, wallpaper checks, and X11 server setup/cleanup onto IO/worker executors (`Dispatchers.IO` / `workerExecutor`) and fixed idle `LogRepository` polling.
- `NsisPackageExtractor` now prunes stale non-user app files before merging a validated 32-bit extraction (preserving helpers, `VIIPlusLoader/`, `Logs/`, `Scans/`, `Debug/`, `Labels/User/`, `VCDS.CFG`, and `MyAutoScan.txt`).
- `VagWineSessionService` now removes staged installers under `cache/vcds-installer/` when extraction/launch finishes, and `computeAppStorageBytes` counts both `filesDir` and `cacheDir`.

### Fixed
- **First-launch `:x11` ANR deadlock:** `EmbeddedX11Service` now waits for `CmdEntryPoint.Listener` (`onBroadcast` / `onBroadcastDelayed`) or a ready Unix `X0` socket before publishing `cmdEntryPoint` and `ACTION_X11_READY`, preventing `EmbeddedX11Activity` from calling `Renderer::setCursorWindow()` concurrently with `Renderer::init()`.
- **Owned/module child windows staying behind the main window:** Restored `WM_TRANSIENT_FOR` stacking for Wine's `override_redirect` dialog/module windows in `vagwine_x11_zorder.c` while keeping the `InputOnly` (`hdr + 12`) check, multi-node cycle guard, and non-transient `newly_mapped_win` focus filter; newly mapped transients (`saw_map == 1`) are no longer blocked by the manual window-cycle cooldown.
- **Grey status bar / cutout background strip:** Removed `Modifier.displayCutoutPadding()` from the outer `Scaffold` in `VagWineApp.kt` and synced the native Android window background drawable to Material You `colorScheme.surface` in `Theme.kt`.
- **Tar extraction path-traversal sanitization:** Fixed `WineRuntimeUtils.extractTarStream` so `../` prefixes are never stripped as leading `.` characters.
- **USB & OEM Compatibility Hardening:** Added active USB OTG keepalive and OEM battery/autostart hints for OnePlus/OPPO (10-minute OTG shutoff), Xiaomi/Huawei, and Android head units; hardened FTDI D2XX loopback reconnection, `NativePty` file descriptor lifecycle, and HID broker socket cleanup.
- **X11 Surface & Lifecycle Races:** Cloned in-process `Surface` parcels before cross-process binder submission, deduplicated cursor binds so the cursor remains visible on launch, guarded `EmbeddedX11Service` against rapid double-start, and fixed `IntentReceiverLeaked` races in `VagWineSessionService`.
- **False Clean-Exit Display Error Banner:** Scoped `ExitCodeClassifier` to current-session logs, tagged headless bootstrap/prefix initialization output (`[prefix-init]`), and suppressed error banners when sessions exit cleanly (`code 0`).
- **Android 9 Head-Unit Compatibility:** Disabled Play dependency metadata blocks, added a built-in storage file picker fallback when Android `DocumentsUI` is missing, enforced a `640px` minimum Full Screen X11 height for short ultrawide displays (`1280x480` -> `1708x640`) alongside an Android 9 `stableInsetBottom` fix, and hardened the X11 window stacking guard (`2000ms` timeout, auto-reconnect, and automatic raise/focus for newly mapped dialogs).
- **Wine Prefix Storage & Locale Ordering:** Added Wine prefix DLL symlink deduplication (reclaiming ~600+ MB on device), synced `CP1251` / `0419` registry values before `wineserver` startup for Russian builds, fell back cleanly from `Os.link` `EACCES` on Android `app_data_file`, and triggered `wineboot -u` on runtime tarball updates.

### Removed
- **Import Existing Folder install flow:** Removed `OpenDocumentTree` and built-in folder picker importing to prevent copying stray installers or incomplete directories over `drive_c/Ross-Tech/VCDS`.
- **Legacy Debian / PRoot / External X11 / Shizuku Dependencies:** Removed Debian Bookworm rootfs bootstrapping, `GlibcSeccompPatcher`, glibc `ru_RU.utf8` asset bloat, `x86_64`/`aarch64` `LD_PRELOAD` shims (`libvagwine_arm64_compat.so`, `libvagwine_net_filter.so`, `libandroid_hidraw_shim.so`, `hidraw_probe`), `Termux:X11` external dependency, and Shizuku helper code.
- **Dead code & unused assets:** Removed unused `OfflineHostFilter.kt`, unused WOWBox64 packaging, unused `NODYNAREC` launch wiring, write-only `SessionState` fields, and `.rar` picker / `7zz` UnRAR support.

### Upgrade Notes
- Users upgrading from `0.1.0-alpha.*` or earlier fallback-signed `0.2.0-alpha.*` CI builds must uninstall once before installing the privately signed `0.2.0` release. Subsequent updates install in-place without losing your Wine prefix.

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
