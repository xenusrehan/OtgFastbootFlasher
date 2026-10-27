# Known limitations

## Verification
- `app/` has never been compiled locally in the offline sandbox; run the GitHub Actions workflow or Android Studio to
  run `./gradlew :core:test :app:assembleDebug`.
- USB behaviour (bulk-transfer error mapping, permission prompts, re-enumeration after reboot across Fastboot, Fastbootd,
  and Recovery), two-phase FastbootD logical-partition restore, and real-device ADB sideload timing must be verified on
  a physical test phone and host tablet before claiming full real-device support.
- The Fastboot, FastbootD, ADB, and `sideload-host` protocol code is a clean-room implementation from AOSP documentation,
  not an audited library.

## Functional
- **Large images are sent in pieces only when the profile says so** (`allow-chunked-download: true`). The app re-splits
  an Android sparse image, or converts a block-aligned raw image, into sparse pieces no bigger than the phone's
  `max-download-size`, as the standard `fastboot` tool does. Without that profile key an oversized image is refused.
- **A multi-piece flash cannot be cancelled once the first piece has been written**, and a failure part-way leaves the
  partition partly written (the report says so). Flash the whole image again before rebooting into it.
- Raw images that are not a multiple of 4096 bytes cannot be split and are refused.
- **Logical-partition operations (`delete-logical-partition`, `create-logical-partition`, `resize-logical-partition`) and
  logical-partition flashes require userspace `FastbootD` mode (`is-userspace: yes`)**. Attempting them in bootloader
  Fastboot is refused by `SafetyPolicy`.
- **Two-phase Stock Restore skips critical bootloader/modem partitions (`abl`, `xbl`, `tz`, `modem`, etc.) by default**
  and does not format `userdata`. When returning from a custom ROM (such as Axion OS) to stock OxygenOS, the phone's
  active slot must already have compatible low-level firmware, and you must format data in Recovery after Phase 2 so
  stock Android can mount `/data`.
- No `.ofp` or proprietary vendor EDL package formats, and no `fastboot boot`, `oem` or vendor-specific commands.
- No `flashing lock`, `flashing unlock_critical`, or wipe-all; the unlock request only sends `flashing unlock`, and you
  must confirm on the phone yourself. The app never presses that button for you.
- ADB in OS mode is limited to authorisation, `ro.*` property reads and reboot requests. No shell, push, pull or APK install.
  In Recovery Sideload mode (`sideload::`), `AdbSideloadClient` speaks only `sideload-host:<size>:<block_size>`, gated by
  `SideloadSafetyPolicy` and `SideloadEngine`.
- Minimal `minadbd` in `sideload::` mode on some recoveries does not include `ro.product.device` in the `CNXN` banner
  and does not support `shell:getprop`. When the banner omits the device name, `RecoveryIdentityReader` requires
  `TransitionContinuityEvidence` from a verified Fastboot/Fastbootd session on the same device before rebooting into
  recovery sideload.
- Incremental OTAs (`pre-build` in `META-INF/com/android/metadata`) are blocked in `sideload::` mode when the device's
  current build fingerprint cannot be verified against `pre-build`.
- Flash results are checked by the device's `OKAY` and a post-operation identity check; Fastboot cannot read the
  partition back, so written data is not re-verified.

## Android
- No foreground service: if Android kills the app (or the tablet reboots, loses power or you switch away for long) in the
  middle of a flash or sideload, the phone can be left in a bad state. The screen is kept on during operations; stay in
  the app.
- Firmware and ROM ZIP files are staged/read while flashing or sideloading; do not clear app cache meanwhile.
- The ADB private key is stored unencrypted in the app's private storage (`allowBackup=false`).
- Imported profiles marked `verified` are trusted as written.

## Payload OTA support & On-Demand Staging (0.5.0)

The Fastboot firmware importer streams `payload.bin` out of an OTA ZIP in one pass (without copying the outer `.zip` into
app cache) and indexes its manifest for `REPLACE`, `REPLACE_BZ`, `REPLACE_XZ`, `ZERO`, and `DISCARD` operations. At most
one partition image is staged on disk at a time during flashing, and evicted immediately afterwards. Incremental/delta
operations that require source-device blocks are rejected during manifest inspection before any partition image is staged.

## Recovery / ADB Sideload support (0.3.0)

The Recovery / ADB Sideload workflow (`SideloadScreen`) inspects recovery-flashable ROM ZIPs, computes their SHA-256,
verifies the connected recovery/sideload state and transition continuity across Fastboot, Fastbootd, and Recovery,
enforces `SideloadSafetyPolicy` gating (blocking invalid package types, mismatched targets, and insufficient compatibility
evidence), and streams blocks over `sideload-host:<size>:<block_size>`.
