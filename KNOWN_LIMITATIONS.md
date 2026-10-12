# Known limitations

## Verification
- `app/` has never been compiled; the Gradle build and dependency versions have never been resolved or run.
- No real phone or tablet was used. USB behaviour (bulk-transfer error mapping, permission prompts, re-enumeration after
  reboot) is untested.
- The Fastboot and ADB protocol code is a fresh implementation from documentation, not an audited library.

## Functional
- **Sparse images / large images are not supported.** An image larger than the phone's `max-download-size` is refused
  (the app does not split into sparse chunks). Typical `super.img` and many `userdata` images exceed that limit.
- No OTA `payload.bin`, `.ofp`, or vendor package formats. Only `.img` files (single, in a ZIP, or in a folder).
- No logical-partition operations (create/delete/resize) and no `fastboot boot`, `oem` or vendor-specific commands.
- No `flashing lock`, `flashing unlock_critical`, or wipe-all; the unlock request only sends `flashing unlock`, and you
  must confirm on the phone yourself. The app never presses that button for you.
- ADB is limited to authorisation, `ro.*` property reads and reboot requests. No shell, push, pull or install.
- Flash results are checked by the device's `OKAY` and a post-operation identity check; Fastboot cannot read the
  partition back, so written data is not re-verified.
- ZIP entries over 4 GiB are refused (32-bit Fastboot download size).

## Android
- No foreground service: if Android kills the app (or the tablet reboots, loses power or you switch away for long) in the
  middle of a flash, the phone can be left in a bad state. The screen is kept on during operations; stay in the app.
- Firmware files are re-read from the chosen location while flashing; do not move or delete them meanwhile.
- The ADB private key is stored unencrypted in the app's private storage (`allowBackup=false`).
- Imported profiles marked `verified` are trusted as written.

## Devices
- **No device profile is verified.** See `SUPPORTED_DEVICES.md`.
