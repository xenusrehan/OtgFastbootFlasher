# OTG Fastboot Flasher

An Android tablet app that talks to a **separate Android phone over a USB OTG cable** using the documented Fastboot
protocol, read-only ADB queries, and a distinct **Recovery / ADB Sideload** workflow (`sideload-host`). It is a
clean-room project guided by the *observable behaviour* of a Windows "Fastboot Firmware Flasher" utility; no code from
that program is used (its source was never recovered).

> **Safety first.** Flashing, erasing, unlocking, and recovery sideloading are gated by safety policies that cannot be
> bypassed from the UI. **No device profile is verified out of the box, so every destructive action is disabled until
> you verify a profile yourself.** Flashing or sideloading the wrong package can permanently brick a phone. Read
> `KNOWN_LIMITATIONS.md` before use.

## Verification status (read this first)

This project was written in an environment that could not reach the Android SDK or Maven repositories, so:

| Part | Status |
|---|---|
| `core/` (Fastboot protocol, ADB & `sideload-host` protocol, transition coordinator, safety policies, firmware & recovery ROM ZIP inspection, operation & sideload engines) | **Unit and protocol tests written** (`AdbSideloadProtocolTest`, `RecoveryZipInspectorTest`, `DeviceTransitionCoordinatorTest`, `SideloadSafetyAndWorkflowTest`, plus existing Fastboot/Payload tests) |
| `app/` (USB host, SAF import, Compose UI including `SideloadScreen`, view model) | **Written in offline environment.** Run `./gradlew :core:test :app:assembleDebug` in CI or Android Studio. |
| Real-device behaviour (USB, permissions, Fastboot/Fastbootd/Recovery transitions, flashing, ADB sideload) | **Not verified on physical hardware here.** Verify the whole workflow against a test device before claiming real-device support. |

Nothing in this repository claims a build, test run or real-device verification that did not happen.

## Build

### Option A: GitHub Actions (no local tools)
1. Push this folder to a GitHub repository.
2. Open **Actions → Build and test**. It runs the core tests, then builds the debug APK and uploads it with a `SHA256SUMS.txt`.
3. Download the artifact, install on the tablet (allow installs from your file manager), and verify the checksum.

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
**unsigned and not installable**. No keys are stored in this repository. The workflow's release job runs only on manual
dispatch and only if signing secrets exist.

## Supported platforms
- Android 8.0 (API 26) or newer tablet/phone **with USB host (OTG) support**; all CPU architectures (pure Kotlin/Java, no native code).
- Target phone must expose a standard Fastboot interface (USB class 0xFF / subclass 0x42 / protocol 0x03) or ADB /
  Recovery Sideload interface (USB class 0xFF / subclass 0x42 / protocol 0x01). Interfaces are discovered from USB
  descriptors, not assumed.

## Architecture
```
core/   plain Kotlin/JVM, no Android dependency, unit-tested against fake Fastboot and ADB/Sideload devices
  transport/   BulkTransport interface (+ exceptions): the only thing the app must implement for USB
  fastboot/    response parser, FastbootClient (strict protocol), identity reader
  device/      DeviceSnapshot, DeviceProfile (+ strict parser), PartitionClasses, DeviceTransitionCoordinator
  firmware/    ZIP inspection, SHA-256, manifests, FirmwareLoader, PayloadBinExtractor, RecoveryZipLoader
  safety/      SafetyPolicy, SideloadSafetyPolicy, IdentityVerifier, models   <- the gatekeepers
  operations/  OperationPlan, OperationEngine, SideloadEngine, reports, state machine
  adb/         ADB framing, AUTH + RSA key, AdbClient, RecoveryIdentityReader, AdbSideloadClient
  usb/         descriptor-based interface selection
  logging/     redaction + in-memory log
app/    Android: USB host, SAF import, Compose UI (including Recovery / Sideload screen), view model
profiles/ device compatibility profiles bundled as assets
```
See `docs/SAFETY_ARCHITECTURE.md` for how the safety rules are enforced in code, `docs/DEVICE_PROFILES.md` for the profile
format, `docs/TESTING.md` for the test map, `KNOWN_LIMITATIONS.md` and `SUPPORTED_DEVICES.md`.

## Recovery / ADB Sideload feature

The **Recovery / Sideload** workflow (`SideloadScreen`, `RecoveryIdentityReader`, `RecoveryZipLoader`,
`AdbSideloadClient`, `DeviceTransitionCoordinator`, `SideloadSafetyPolicy`, `SideloadEngine`) provides:
1. **Connected device & recovery state detection and verification**: Detects `sideload::`, `recovery::`, `rescue::`, and
   `device::` states from the ADB `CNXN` handshake and read-only `ro.*` properties, cross-checking consistency and
   matching against a verified `DeviceProfile` (`allow-sideload: true`).
2. **Recovery-flashable ROM ZIP selection & SHA-256**: Inspects recovery ROM ZIPs (`AB_PAYLOAD_OTA` with `payload.bin`
   and `META-INF/com/android/metadata`, or `UPDATER_SCRIPT_ROM` with `META-INF/com/google/android/updater-script` and
   `update-binary`), verifies metadata CRC-32s, and streams the full archive to compute its **SHA-256**.
3. **ADB Sideload transport & protocol (`sideload-host:<size>:<block_size>`)**: Serves random-access 64 KiB blocks as
   requested by recovery's `fuse_sideload` driver, chunks `WRTE` payloads to the negotiated `maxPayload`, reports live
   block/byte transfer progress, handles mid-transfer cancellation (`CLSE`), and parses recovery responses (`DONEDONE`,
   `FAILFAIL`, `FAIL:...`, `INFO:...`, `UI_PRINT:...`).
4. **Disconnect/reconnect transition tracking across Fastboot, Fastbootd, and Recovery**: `DeviceTransitionCoordinator`
   tracks expected mode changes (`reboot-fastboot`, `reboot-recovery`, `reboot:sideload`), invalidates prior session
   verifications on disconnect, requires a strictly advancing session ID on reconnect, and detects physical device swaps
   or unexpected modes.
5. **Strict compatibility & package-type gating**: `SideloadSafetyPolicy` blocks sideloading when the selected ZIP is a
   Fastboot `.img` archive or unrecognized archive, when the package lacks target device declarations (`pre-device` or
   `updater-script` asserts), when an incremental OTA's `pre-build` cannot be verified, or when the device is not in
   verified `sideload` state.
6. **Automated protocol tests & hardware verification notice**: Covered by automated protocol and workflow tests against
   `FakeAdbDevice` and `FakeFastbootDevice`. **Verify the whole workflow against a physical test device before claiming
   real-device support.**

## OTA `payload.bin` import (development feature)

When importing a ZIP on the Fastboot **Firmware selection** screen that contains exactly one `payload.bin`, the importer
can reconstruct partition image files into app-private cache for Fastboot flashing. For streaming a whole recovery-flashable
OTA/ROM ZIP to recovery over `adb sideload`, use the **Recovery / Sideload** screen instead.

## Privacy
The manifest declares the INTERNET permission for one purpose only: asking GitHub whether a newer build exists (`docs/UPDATES.md`). That single request sends no device identifier, firmware content or log, and `UpdateRepository.kt` is the only network code in the app.
Logs are redacted (serials masked) and exported only when you press "Save redacted log as file".

## Licence
No licence has been chosen for this project's own code. Third-party components are listed in `THIRD_PARTY_NOTICES.md`.
