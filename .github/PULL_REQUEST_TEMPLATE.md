## Summary

- What changed and why.

## Hardware / Environment Tested

- Device / Android version:
- USB adapter (`VID:PID` / chipset) or `None`:
- Software version / mode:

## Checklist

- [ ] `./gradlew :app:testLeanDebugUnitTest :app:lintLeanDebug` passes
- [ ] Both `values/strings.xml` and `values-ru/strings.xml` updated if UI strings changed
- [ ] No proprietary Windows binaries, label files (`.lbl`/`.clb`/`.rod`), or copyrighted diagnostic data added
- [ ] Wine runtime stays pinned to `11.18` (no regressions to `hidclass.sys` or `Options -> Config`)
