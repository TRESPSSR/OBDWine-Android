# Contributing

Reports from real phones, Android head units, and USB adapters keep OBDWine accurate. Keep issues factual and include logs.

## Reporting Bugs & Cable Tests

1. Use the [Bug / Cable Report](https://github.com/TRESPSSR/OBDWine-Android/issues/new?template=bug_report.yml) form.
2. Capture a log that matches the problem (using **Log Detail Level** on the **Logs** tab or under `Settings -> Advanced`):
   - **Cable / communication issues:** `USB Traffic`.
   - **Startup crashes / unexpected exits:** `Crash Details`.
   - **Everyday bugs:** `Normal` is usually enough.
3. Reproduce the issue once (or run `Logs -> Run Check` for the `6-Stage System Check` output).
4. Export `obdwine-session-latest.log` via `Logs -> Share` or `Logs -> Save`.
5. Remove any VINs or serial numbers from the log before posting if you prefer.

**Untested hardware reports are useful even when everything works.** If you test any of these on a vehicle, open a report with your `VID:PID`, Windows software version, phone/head-unit model, and log:
- STM32 & other USB-HID adapters (`0483:A0CB`, `0483:A00F`, `0483:5750`, `0403:FA2E`, `0403:FA2F`)
- Other FTDI D2XX PIDs (`0403:FA20`, `0403:FA23`, `0403:FA25`, `0403:FA30`)
- Multi-brand VCP serial & J2534 adapters (`0403:6001`+, `CH340`/`CH341`/`CH9102`, `CP210x`, `PL2303`, OpenPort `0403:CC4D`/`CC48`)
- BMW INPA, Toyota Techstream / J2534, and `.NET` (`Wine Mono`) tools (note: `EasyHook` injection repacks are unsupported)
- Genuine Authenticode-signed D2XX software/adapter combinations
- Android head units (FYT / Teyes / TS10 / etc.)

For new adapters, tools, or UI ideas, use [Feature / Hardware Request](https://github.com/TRESPSSR/OBDWine-Android/issues/new?template=feature_request.yml).

## Pull Requests

- Keep changes minimal and scoped to one fix or feature.
- Run unit tests and lint before submitting:
  ```bash
  cd android-app
  ./gradlew :app:testLeanDebugUnitTest :app:lintLeanDebug
  ```
- If you change UI text, update **all three** locale files (`android-app/app/src/main/res/values/strings.xml`, `values-ru/strings.xml`, and `values-fr/strings.xml`; `StringResourcesParityTest` enforces parity).
- Keep the Wine runtime pinned to **`11.18`** (`runtime-bionic-11.18-r4`; `hidclass.sys` Security Access framing breaks on `<=11.12`, and `Options -> Config` SysLink hangs on `>=11.21`).
- Never commit proprietary Windows executables, installers, fault-code databases, label files, ODX/ROD data, or signing keystores.

## Licensing

- By submitting a pull request or contribution, you agree that your contribution is licensed under the **GNU General Public License v3.0 or later (`GPL-3.0-or-later`)** (see [`LICENSE`](LICENSE)).
- Compiled APKs also bundle GPLv3 Termux:X11 (`libXlorie` / `LorieView`) and other open-source components documented in [`THIRD_PARTY_NOTICES.md`](THIRD_PARTY_NOTICES.md).
