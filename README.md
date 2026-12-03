# OTG Fastboot Flasher

An Android tablet app that talks to a **separate Android phone over a USB OTG cable** using the documented Fastboot
and FastbootD protocols, read-only ADB queries, a **two-phase Stock ROM Restore planner**, and a distinct
**Recovery / ADB Sideload** workflow (`sideload-host`). It is a clean-room project guided by the *observable behaviour*
of a Windows "Fastboot Firmware Flasher" utility; no code from that program is used (its source was never recovered).

> **Safety first.** Flashing, logical-partition management, erasing, unlocking, and recovery sideloading are gated by
> safety policies that cannot be bypassed from the UI. Flashing or sideloading the wrong package can permanently brick a
> phone. Read `KNOWN_LIMITATIONS.md` before use.

## Verification status (read this first)

This project was written in an environment that could not reach the Android SDK or Maven repositories, so:

| Part | Status |
|---|---|
| `core/` (Fastboot & FastbootD logical-partition protocol, Fastboot CLI parser, ADB & `sideload-host` protocol, transition coordinator, safety policies, firmware & on-demand `payload.bin` staging, `RestorePlanner`, operation & sideload engines) | **Compiled and verified in GitHub Actions CI (unit & safety tests passing under `allWarningsAsErrors = true`; run the test task for the current count).** |
| `app/` (USB OTG host, single-pass SAF `payload.bin` import, Compose UI including Stock Restore, `SideloadScreen`, and `CommandWindowScreen` Fastboot terminal) | **Compiled and signed in GitHub Actions CI (`v0.7.0`, `versionCode=24`).** |
| Real-device behaviour (USB OTG, Fastboot/FastbootD/Recovery transitions, stock restore, wipe, cable test, ADB sideload, bootloader commands & relocking) | **Verified end-to-end on physical OnePlus Nord 4 (`CPH2661`, `pineapple` / `OP5E93L1` / `ossi`) by the project owner (2026-11-24):** custom ROM ADB sideload, 256 MiB USB cable test (32.2 MB/s), full two-phase stock OxygenOS restore across all 15 logical partitions (up to 3.07 GB), FastbootD `userdata`/`metadata` wipe, clean boot into stock OxygenOS, full official OTA install, and **bootloader relock (`fastboot flashing lock`) with clean locked-state boot**. |

Nothing in this repository claims a build, test run or real-device verification that did not happen.

## Build

### Option A: GitHub Actions (no local tools)
1. Push this folder to a GitHub repository.
2. Open **Actions → Build and test**. It runs the core tests, then builds the debug and signed release APKs and publishes the `builds` release.
3. Download the artifact or release APK, install on the tablet, and verify the checksum.

### Option B: Android Studio
Open this folder, let Gradle sync, run the `app` configuration. Requires JDK 17 and the Android SDK (API 35).

### Option C: command line
```
./gradlew :core:test            # safety/protocol tests on a plain JVM
./gradlew :app:assembleDebug    # app/build/outputs/apk/debug/app-debug.apk
```

### Offline core tests (no Gradle, no network)
```
scripts/run-core-tests.sh [/path/to/gradle-home]
```
Compiles `core/` with the Kotlin compiler and JUnit that ship inside a Gradle distribution and runs all tests.

### Package name
The installed id is configurable before first release: `./gradlew assembleDebug -Potg.applicationId=com.yourcompany.otgflasher`.
(The Kotlin package stays `com.example.otgfastbootflasher`.) The debug build adds the suffix `.debug`.

### Signed release
Provide a keystore through `-Potg.keystore`, `-Potg.keystorePassword`, `-Potg.keyAlias`, `-Potg.keyPassword`
(or `OTG_KEYSTORE`, `OTG_KEYSTORE_PASSWORD`, `OTG_KEY_ALIAS`, `OTG_KEY_PASSWORD`). Without them the release APK is
**unsigned and not installable**. No keys are stored in this repository.

## Supported platforms
- Android 8.0 (API 26) or newer tablet/phone **with USB host (OTG) support**; all CPU architectures (pure Kotlin/Java, no native code).
- Target phone must expose a standard Fastboot interface (USB class 0xFF / subclass 0x42 / protocol 0x03) or ADB /
  Recovery Sideload interface (USB class 0xFF / subclass 0x42 / protocol 0x01). Interfaces are discovered from USB
  descriptors, not assumed.

## Architecture
```
core/   plain Kotlin/JVM, no Android dependency, unit-tested against fake Fastboot and ADB/Sideload devices
  transport/   BulkTransport interface (+ exceptions): the only thing the app must implement for USB
  fastboot/    response parser, FastbootClient (strict protocol + logical partitions), identity reader
  device/      DeviceSnapshot, DeviceProfile (+ strict parser), PartitionClasses, DeviceTransitionCoordinator, ProfileMatcher
  firmware/    ZIP inspection, SHA-256, manifests, FirmwareLoader, PayloadBinExtractor, PayloadPartitionImageSource, RecoveryZipLoader
  safety/      SafetyPolicy, SideloadSafetyPolicy, IdentityVerifier, models   <- the gatekeepers
  operations/  OperationPlan, RestorePlanner, OperationEngine, SideloadEngine, reports, state machine
  adb/         ADB framing, AUTH + RSA key, AdbClient, RecoveryIdentityReader, AdbSideloadClient
  usb/         descriptor-based interface selection
  update/      in-app GitHub release update checker
  logging/     redaction + in-memory log
app/    Android: USB host, SAF import, Compose UI (including Stock Restore and Recovery / Sideload screens), view model
profiles/ device compatibility profiles bundled as assets
```
See `docs/SAFETY_ARCHITECTURE.md` for how the safety rules are enforced in code, `docs/DEVICE_PROFILES.md` for the profile
format, `docs/TESTING.md` for the test map, `KNOWN_LIMITATIONS.md` and `SUPPORTED_DEVICES.md`.

## Two-phase Stock ROM Restore & On-Demand `payload.bin` Staging (0.5.0)

1. **Single-pass ZIP `payload.bin` streaming & on-demand single-partition staging**:
   - Selecting an OTA `.zip` on the **Firmware selection** screen streams `payload.bin` directly out of the document URI
     without copying the outer `.zip` into app cache, while computing the outer `.zip` SHA-256 in the same pass.
   - Partition images are **not** extracted all at once: `PayloadPartitionImageSource` stages at most **one** partition
     `.img` file at a time right before its flash step and evicts it immediately after the step completes.
2. **Two-phase Stock Restore Planner (`RestorePlanner`, `PlanKind.RESTORE`)**:
   - **Current slot only**: Binds every target partition to the connected phone's reported `current-slot` (`a` or `b`)
     and skips boot-chain and calibration partitions (`abl`, `xbl`, `tz`, `persist`, etc.). Radio firmware (`modem`, `dsp`, `bluetooth`) is only planned as the optional Phase 3 when the profile permits it (0.6.0).
   - **Phase 1 (Boot & AVB -> FastbootD)**: Flashes allowlisted physical boot, AVB, and recovery images (`vbmeta*`,
     `dtbo`, `boot`, `init_boot`, `vendor_boot`, `recovery`) to the active slot and ends with `reboot-fastboot`.
   - **Phase 2 (FastbootD Logical Partitions)**: Requires verified `FastbootD` mode (`is-userspace: yes`). First deletes
     existing target-slot logical partitions (`delete-logical-partition`), then creates each target-slot logical
     partition at its exact byte size (`create-logical-partition`), and then flashes each logical partition one at a time.
     Before the deletes it removes leftover Virtual A/B snapshot partitions of the active slot (`system_a-cow` and
     similar, which can fill `super`), and it checks from the phone's own `getvar all` that the new partitions fit
     in `super`. If they do not, or an Android update is pending (`snapshot-update-status` not `none`), the restore is
     blocked before anything is deleted. The check cannot see the dynamic-partition group size limit (that is only in
     the OTA manifest), so a pass is not a guarantee.

## Pause/resume, radio-firmware phase, cable test, "delete data" & Fastboot terminal (0.6.0 – 0.7.0)

1. **Pause and resume (`0.6.0`)**: when a plan stops at a step that can safely be repeated (a flash, erase or logical-partition step that failed, was stopped with *Stop*, or lost the connection), the app keeps the plan and a *Resume* button continues **at that step**; finished steps are not sent again. If the phone answered with a proper failure the same connection can be used; if the connection broke mid-transfer, the cable must be re-plugged first. Resuming verifies the same plan, phone serial, and mode and re-checks `SafetyPolicy` for every remaining step.
2. **Phase 3 — radio firmware from the bootloader (`0.6.0`)**: flashes profile-permitted radio firmware (`modem`, `dsp`, `bluetooth`, active slot only) strictly from bootloader Fastboot (never FastbootD). The guided restore still blocks the boot chain (`abl`, `xbl`, `tz`, `hyp`, ...) and calibration partitions (`persist`, `modemst1/2`, `fsg`, `efs`).
3. **Delete data (`PlanKind.WIPE`, verified on Nord 4)**: erases `userdata` then `metadata` (with erase + backup confirmations) and offers reboot to system or recovery on the post-flash Finish card.
4. **USB Cable test (`0.6.0`, verified on Nord 4 at 32.2 MB/s)**: sends 256 MiB of incompressible test data via `download:` only (zero storage writes) and reports average and slowest-round MB/s.
5. **Buffered 64 MiB FastbootD sparse chunking (`0.6.2` – `0.6.3`, verified on Nord 4)**: buffers `downloadUnchecked` into full 16 KiB USB Bulk-OUT writes (preventing standalone 28 B / 12 B sparse header short packets from stalling `fastbootd`) with a 64 MiB piece cap and 20 s write timeout. Verified end-to-end across all 15 logical partitions up to 3.07 GB (`my_stock_a`).
6. **Opt-in Fastboot terminal (`0.7.0`, verified with bootloader lock)**: a dedicated **Fastboot terminal** tab behind an explicit enable switch supporting full Fastboot CLI syntax (`getvar`, `reboot [bootloader|fastboot|recovery]`, `flashing lock/unlock/get_unlock_ability`, `set_active`, `erase`, `create/resize/delete-logical-partition`, `snapshot-update`, `oem`, and `raw`). Read-only commands run immediately; destructive commands show a confirmation dialog displaying the exact wire command and warning before sending. Single-image `fastboot flash` is available in the terminal since 1.1.0 and is gated by a name blocklist, profile identity check and allowlist/override (see `KNOWN_LIMITATIONS.md`); multi-step restores stay in the **Operation plan** tab under `SafetyPolicy`.

## Recovery / ADB Sideload feature

The **Recovery / Sideload** workflow (`SideloadScreen`, `RecoveryIdentityReader`, `RecoveryZipLoader`,
`AdbSideloadClient`, `DeviceTransitionCoordinator`, `SideloadSafetyPolicy`, `SideloadEngine`) provides:
1. **Connected device & recovery state detection and verification**.
2. **Recovery-flashable ROM ZIP selection & SHA-256**.
3. **ADB Sideload transport & protocol (`sideload-host:<size>:<block_size>`)**.
4. **Disconnect/reconnect transition tracking across Fastboot, Fastbootd, and Recovery**.
5. **Strict compatibility & package-type gating**.

## Privacy
The manifest declares the INTERNET permission for one purpose only: asking GitHub whether a newer build exists (`docs/UPDATES.md`). That single request sends no device identifier, firmware content or log, and `UpdateRepository.kt` is the only network code in the app.
Logs are redacted (serials masked) and exported only when you press "Save redacted log as file".

## Licence
Copyright (C) 2026 Md Rehan Fazal (xenusrehan).

Licensed under the **GNU General Public License v3.0 (GPL-3.0)** — see `LICENSE`. Forks and modified builds must preserve copyright/attribution notices and release their full source code under GPL-3.0. Proprietary vendor partition images in `app/src/main/assets/oplus/` are excluded and documented separately in `THIRD_PARTY_NOTICES.md`.
