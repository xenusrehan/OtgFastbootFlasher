# OTG Fastboot Flasher

An Android tablet app that talks to a **separate Android phone over a USB OTG cable** using the documented Fastboot
(and a small read-only ADB) protocol. It is a clean-room project guided by the *observable behaviour* of a Windows
"Fastboot Firmware Flasher" utility; no code from that program is used (its source was never recovered).

> **Safety first.** Flashing, erasing and unlocking are gated by a safety policy that cannot be bypassed from the UI.
> **No device profile is verified out of the box, so every destructive action is disabled until you verify a profile yourself.**
> Flashing the wrong image can permanently brick a phone. Read `KNOWN_LIMITATIONS.md` before use.

## Verification status (read this first)

This project was written in an environment that could not reach the Android SDK or Maven repositories, so:

| Part | Status |
|---|---|
| `core/` (protocol, safety policy, firmware inspection, operation engine, ADB framing) | **Compiled and tested**: 223 JUnit tests pass (`scripts/run-core-tests.sh`) |
| `app/` (USB host, Compose UI, view model) | **Written but never compiled.** Expect to fix compile errors on the first build. |
| Gradle build (`./gradlew`) / dependency versions | **Never run.** Versions (AGP 8.7.3, Kotlin 2.0.21, Compose BOM 2024.12.01) were chosen from memory and not resolved. |
| APK | **Not built here.** Build it with the CI workflow or Android Studio (below). |
| Real-device behaviour (USB, permissions, flashing) | **Not tested on any phone or tablet.** |
| Independent code review of `app/` | One read-only review pass by a separate agent was completed; it found 3 defects (a JVM signature clash, unguarded exceptions in `connect()`, a JDK 21 `List.reversed()` hazard), which were fixed. A review is not a compiler: `app/` has still **never been compiled**. |

Nothing in this repository claims a build, test run or device that did not happen.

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
- Target phone must expose a standard Fastboot interface (USB class 0xFF / subclass 0x42 / protocol 0x03). Interfaces are
  discovered from USB descriptors, not assumed.

## Architecture
```
core/   plain Kotlin/JVM, no Android dependency, fully unit-tested against a fake device
  transport/   BulkTransport interface (+ exceptions): the only thing the app must implement for USB
  fastboot/    response parser, FastbootClient (strict protocol), identity reader
  device/      DeviceSnapshot, DeviceProfile (+ strict parser), partition classes
  firmware/    ZIP inspection, SHA-256, manifests, FirmwareLoader (never executes anything)
  safety/      SafetyPolicy, IdentityVerifier, models   <- the gatekeeper
  operations/  OperationPlan, OperationEngine, reports, state machine
  adb/         ADB framing, AUTH + RSA key, read-only client
  usb/         descriptor-based interface selection
  logging/     redaction + in-memory log
app/    Android: USB host, SAF import, Compose UI, view model
profiles/ device compatibility profiles bundled as assets
```
See `docs/SAFETY_ARCHITECTURE.md` for how the safety rules are enforced in code, `docs/DEVICE_PROFILES.md` for the profile
format, `docs/TESTING.md` for the test map, `KNOWN_LIMITATIONS.md` and `SUPPORTED_DEVICES.md`.

## Privacy
The manifest declares **no INTERNET permission**. Device identifiers, firmware contents and logs cannot be transmitted.
Logs are redacted (serials masked) and exported only when you press "Save redacted log as file".

## Licence
No licence has been chosen for this project's own code. Third-party components are listed in `THIRD_PARTY_NOTICES.md`.

## OTA `payload.bin` import (development feature)

When importing a ZIP that contains exactly one `payload.bin`, the importer now attempts to reconstruct partition image files into app-private cache. It supports full-image payload operations `REPLACE`, `REPLACE_BZ`, `REPLACE_XZ`, `ZERO`, and `DISCARD`, with manifest/extent bounds checks and operation-data SHA-256 validation when supplied. It rejects source-dependent delta operations and unsupported operation types before writing image outputs.

This is **payload extraction, not a universal ROM flasher**. Extracted images still go through the normal firmware/package checks and operation planner. A payload may include partitions that must not be flashed directly, may require Fastbootd, may be too large for the current Fastboot transfer implementation, or may not match the connected device. Do not relock the bootloader based only on successful extraction. This feature has not yet been validated against real OnePlus OTA packages or a physical device.
