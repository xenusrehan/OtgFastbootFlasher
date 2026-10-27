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
| `core/` (Fastboot & FastbootD logical-partition protocol, ADB & `sideload-host` protocol, transition coordinator, safety policies, firmware & on-demand `payload.bin` staging, `RestorePlanner`, operation & sideload engines) | **Unit and protocol tests written** (`RestorePlannerAndLogicalPartitionTest`, `PayloadBinExtractorTest`, `AdbSideloadProtocolTest`, `RecoveryZipInspectorTest`, `DeviceTransitionCoordinatorTest`, `SideloadSafetyAndWorkflowTest`, `OperationEngineSafetyTest`, `SafetyPolicyTest`, `SparseFlashTest`) |
| `app/` (USB host, single-pass SAF `payload.bin` import, Compose UI including Stock Restore & `SideloadScreen`, view model) | **Written in offline environment.** Run `./gradlew :core:test :app:assembleDebug` in CI or Android Studio. |
| Real-device behaviour (USB, permissions, Fastboot/Fastbootd/Recovery transitions, flashing, ADB sideload) | **Partially tested on physical hardware by the project owner (recovery image flash succeeded in 0.3.3); full two-phase stock restore not yet run on a real phone.** |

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
     and skips critical bootloader/modem partitions (`abl`, `xbl`, `tz`, `modem`, etc.) by default.
   - **Phase 1 (Boot & AVB -> FastbootD)**: Flashes allowlisted physical boot, AVB, and recovery images (`vbmeta*`,
     `dtbo`, `boot`, `init_boot`, `vendor_boot`, `recovery`) to the active slot and ends with `reboot-fastboot`.
   - **Phase 2 (FastbootD Logical Partitions)**: Requires verified `FastbootD` mode (`is-userspace: yes`). First deletes
     existing target-slot logical partitions (`delete-logical-partition`), then creates each target-slot logical
     partition at its exact byte size (`create-logical-partition`), and then flashes each logical partition one at a time.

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
No licence has been chosen for this project's own code. Third-party components are listed in `THIRD_PARTY_NOTICES.md`.
