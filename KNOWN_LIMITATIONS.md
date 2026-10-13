# Known limitations

## Verification
- `app/` has never been compiled; the Gradle build and dependency versions have never been resolved or run.
- No real phone or tablet was used. USB behaviour (bulk-transfer error mapping, permission prompts, re-enumeration after
  reboot) is untested.
- The Fastboot and ADB protocol code is a fresh implementation from documentation, not an audited library.

## Functional
- **Large images are sent in pieces only when the profile says so** (`allow-chunked-download: true`). The app re-splits
  an Android sparse image, or converts a block-aligned raw image, into sparse pieces no bigger than the phone's
  `max-download-size`, as the standard `fastboot` tool does. This is tested only against the fake device. It has never
  been run on a real phone. Without that profile key an oversized image is refused.
- **A multi-piece flash cannot be cancelled once the first piece has been written**, and a failure part-way leaves the
  partition partly written (the report says so). Flash the whole image again before rebooting into it.
- Raw images that are not a multiple of 4096 bytes cannot be split and are refused. No check that the expanded image
  fits the target partition is made by the app; the bootloader enforces that.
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


## Payload OTA support (0.2.0 development change)

The firmware importer now detects `payload.bin` in a ZIP and can reconstruct full partition images for payload operations `REPLACE`, `REPLACE_BZ`, `REPLACE_XZ`, `ZERO`, and `DISCARD`. It validates the payload header/manifest, partition names, extents, output bounds, operation-data SHA-256 values when present, output size, and resulting image SHA-256. It checks free storage before extraction and refuses duplicate partition names.

Incremental/delta operations that require source-device blocks (including `SOURCE_COPY`, `SOURCE_BSDIFF`, `PUFFDIFF`, and unknown operation types) are rejected before image files are created. Brotli and other compression/patch operation variants are not yet supported. Payload extraction is **not** proof of device compatibility and does not automatically choose a flashing order. The package's device target and firmware baseline still require independent verification, and the existing operation planner must review each image. Large images may remain unflashable if they exceed the Fastboot implementation's supported transfer size.

The app/core module build and tests have not been run in this environment because the Gradle wrapper distribution could not be downloaded (network DNS unavailable). This change is unverified until built and tested on a development machine and then exercised against test payloads. Do not use it as a guarantee of a safe stock restoration.
