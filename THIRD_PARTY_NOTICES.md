# Third-party notices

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
| Jetpack Compose (UI, Foundation, Material3) | Apache License 2.0 |
| Gradle Wrapper | Apache License 2.0 |
| JUnit 4 (tests only, not shipped in the APK) | Eclipse Public License 1.0 |
| Hamcrest core (tests only) | BSD 3-Clause |

Licence texts are distributed with the respective artifacts. If you redistribute the APK, include the Apache 2.0 notice
and the AndroidX/Compose attributions as those licences require. This file is a good-faith summary, not legal advice.
