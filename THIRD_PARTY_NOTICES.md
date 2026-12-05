# Third-party notices

## This project's own licence
This project's source code is licensed under **GPL-3.0** (see `LICENSE`). Everything below is third-party material that is
**not** covered by that licence and keeps its own terms. In particular the two bundled OPLUS partition images are
proprietary: excluding them from the GPL grant does not change their legal status, and this project still redistributes
them. The Apache 2.0 dependencies listed here are compatible with distributing the combined app under GPL-3.0.

## Code and binaries from the original Windows utility
**None.** The Windows "Fastboot Firmware Flasher" executable was used only as a description of *what the tool does*. Its
source code was not recovered, nothing was decompiled, and no code, binaries, strings or assets from it were copied.
Its licence (if any) is unknown; this project makes no claim about it.

## Protocol references (documentation only, no code copied)
- Fastboot protocol: AOSP `system/core/fastboot/README.md` (Apache License 2.0).
- ADB protocol: AOSP `system/core/adb/protocol.txt`, `SERVICES.TXT`, `adb_auth` key format (Apache License 2.0).

The Fastboot and ADB clients in this project were written from those documents. **No existing library was adapted or
audited**, because no network access was available to review one. The implementation is therefore new and independently
unaudited; see `KNOWN_LIMITATIONS.md`.

## Dependencies (resolved by Gradle at build time; versions in the `*.gradle.kts` files)
| Component | Licence |
|---|---|
| Kotlin standard library and compiler plugin | Apache License 2.0 |
| kotlinx.coroutines | Apache License 2.0 |
| AndroidX (core-ktx, activity-compose, lifecycle, documentfile) | Apache License 2.0 |
| Jetpack Compose (UI, Foundation, Material3, Animation) | Apache License 2.0 |
| Lottie for Jetpack Compose (`com.airbnb.android:lottie-compose`) | Apache License 2.0 |
| Gradle Wrapper | Apache License 2.0 |
| JUnit 4 (tests only, not shipped in the APK) | Eclipse Public License 1.0 |
| Hamcrest core (tests only) | BSD 3-Clause |

## Bundled OPLUS partition images (`app/src/main/assets/oplus/`)
- `my_company.img` (335,872 bytes, SHA-256 `84f4ca8f46ddb044fbada968232ae3e4b723648432780630e18e0a875c4035e0`): empty EROFS `my_company` partition (`ro.oplus.image.my_company.type=empty`).
- `my_preload.img` (2,150,400 bytes, SHA-256 `a720c55e6a3708f0d47296948c0d6086c87972ee29c19edd4bc436ea5d399b08`): minimal OnePlus IN EROFS `my_preload` partition (`export_22877_OnePlus_IN_NA`, dated 2024-03-18).
- Provenance: sourced from the community `fastboot_rollback` repository (`anky894/fastboot_rollback`). Both images are proprietary OnePlus/OPLUS vendor partition images signed with AVB RSA-2048 key SHA-256 `313de220889896ec424dae370821549631af28ec37ae1f2836825a50f58e6b3e` (matching the signing key of factory `CPH2661` images) and are not covered by the Apache 2.0 licence.

Licence texts are distributed with the respective artifacts. If you redistribute the APK, include the Apache 2.0 notice
and the AndroidX/Compose attributions as those licences require. This file is a good-faith summary, not legal advice.
