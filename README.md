# OTG Fastboot Flasher

An Android tablet/phone app that talks to a **separate Android device over a USB OTG cable** using the documented Fastboot
and FastbootD protocols, ADB, a **two-phase Stock ROM Restore planner**, a **Port / MediaTek SPFT v6 Scatter ROM**
flasher (`super.img`, `.bat`/`.sh`, `flash.xml` & `*scatter*.xml`), **native `--disable-verity` / `--disable-verification`
AVB0 `vbmeta*` patching**, a distinct **Recovery / ADB Sideload** workflow (`sideload-host`), an opt-in **ADB & Fastboot
command terminal**, an **ADB debloater**, built-in verified profiles (**OnePlus Nord 4** and **Lenovo Idea Tab Pro /
Xiaoxin Pad Pro 2025 / Moto Pad 60 Pro**) and **in-app updates**. It is a clean-room project guided by the *observable
behaviour* of a Windows "Fastboot Firmware Flasher" utility; no code from that program is used (its source was never
recovered).

Current version: see `version.properties` (also shown in Settings and diagnostics, About). Licence: GPL-3.0 (see the end of this file).

> **Safety first.** The guided workflows (Stock Restore, Port ROM, Delete data, Sideload) send every flash,
> logical-partition, erase, unlock and sideload step through safety policies in the engine that the UI cannot bypass.
> The **command terminal is different by design**: it runs commands outside `SafetyPolicy`, with its own confirmation
> dialogs and checks (see "Command terminal" below). Flashing or sideloading the wrong package can permanently brick a
> phone. Read `KNOWN_LIMITATIONS.md` before use.

## What the app can do

| Screen | What it is for |
|---|---|
| **Dashboard / Connect device / Device information** | USB OTG connection, descriptor-based interface detection, device identity (Bootloader, FastbootD, Recovery), profile matching, update banner. |
| **Firmware selection** | Pick an OTA `.zip` (with `payload.bin`), a firmware folder, a Port ROM package, or an SPFT v6 scatter folder/`.zip` (`image/` + `MT6897_Android_scatter.xml` / `flash.xml`); shows SHA-256 values and optional recovery ZIPs. |
| **Operation plan** | Stock Restore (two phases + optional radio phase), Port / Scatter ROM flash (with Quick `super.img` ROM switch and `vbmeta*` AVB flag patching), Flash (with per-row `--disable-verity` / `--disable-verification`), Delete data, USB cable test, with pause/resume. |
| **Recovery / Sideload** | `sideload-host` flashing of recovery-flashable ROM ZIPs with strict package gating. |
| **Flashing console** | Live progress, per-step results and redacted log. |
| **Command terminal** | Opt-in Fastboot and ADB command line (see below). |
| **ADB debloater** | Lists installed packages with a risk rating and lets you remove, disable or restore them for user 0. |
| **Operation history** | Past runs and their outcome. |
| **Settings and diagnostics** | Appearance (wallpaper colours on Android 12+), App updates, redacted log export, version and licence information. |

**Look and feel (1.7.0).** Built with Material 3 and Material You dynamic wallpaper colours on Android 12+
(toggleable in **Settings and diagnostics → Appearance**; green, amber and red status colours stay fixed for clarity).
The motion is drawn natively in Compose, with no animation files: a slow aurora glow behind the app, gradient-edged
cards, status pictures for connecting / flashing / downloading / success / failure, a link light, and a progress bar with a
moving sheen. The effects are always on, except when Android itself is set to no animations; status is always also
written in words.

## Verification status (read this first)

| Part | Status |
|---|---|
| `core/` (Fastboot & FastbootD protocol, command parsers, ADB & `sideload-host`, transition coordinator, safety policies, firmware & `payload.bin` staging, `RestorePlanner`, `PortRomPlanner`, engines) | **Built and tested by GitHub Actions on every push (unit and safety tests under `allWarningsAsErrors = true`; 401 core tests at version 1.4.0, run the test task for the current count).** |
| `app/` (USB OTG host, SAF import, Compose UI, view model, updater) | **Compiled and signed by GitHub Actions.** The UI code is not covered by unit tests. |
| Real-device behaviour on the OnePlus Nord 4 **`CPH2661`** (`pineapple` / `OP5E93L1` / `ossi`), reported by the project owner | Custom ROM ADB sideload; 256 MiB USB cable test (32.2 MB/s); full two-phase stock OxygenOS restore across all 15 logical partitions (up to 3.07 GB); FastbootD `userdata`/`metadata` wipe; boot into stock OxygenOS; full official OTA install; **bootloader relock with clean locked-state boot**; ADB debloater (uninstall, disable and restore); in-app update download and install. After a restore, the stock Camera crashed and Play certification failed because zero-filled 4096-byte `my_company`/`my_preload` placeholders could not mount; flashing genuine factory images of both partitions in FastbootD (terminal `fastboot flash`) fixed both. |
| **Not verified on hardware** | Port / MTK Scatter ROM mode; native `--disable-verity` / `--disable-verification` `vbmeta*` patching; the built-in `my_company`/`my_preload` switch (in particular the `my_preload` stub with a **locked** bootloader); flashing images larger than 4 GiB; the terminal flash gate (profile allowlist and override); **`CPH2663`** (Global/EU), **`TB373FU`** (bootloader `getvar all` captured; flashing untested), **`TB375FC`**, **`XT2571-1`**, and every other device. |

Nothing in this repository claims a build, test run or real-device verification that did not happen. Only one phone
model has ever been tested, by one person, so treat every feature as experimental.

## Build

### Option A: GitHub Actions (no local tools)
1. Push this folder to a GitHub repository.
2. Open **Actions → Build and test**. It runs the core tests, then builds the debug and signed release APKs and publishes the `builds` release.
3. Download the artifact or release APK, install on the tablet, and verify the checksum. For updates that install over
   the previous build you need a persistent signing key (`docs/CI_SIGNING.md`); the in-app updater reads the `builds`
   release (`docs/UPDATES.md`).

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
The installed id is `com.xenus.off` (the default in `app/build.gradle.kts`; override it with
`./gradlew assembleDebug -Potg.applicationId=com.yourcompany.otgflasher`). The Kotlin package stays
`com.example.otgfastbootflasher`. The debug build adds the suffix `.debug`.

**Upgrading from 1.5.x or older:** those builds used the id `com.example.otgfastbootflasher`. Android treats a different id
as a different app, so 1.6.0 installs next to the old one instead of updating it, and its settings, history and ADB key
start empty (the phone asks you to allow USB debugging again). Uninstall the old app after installing the new one.
Changing the id again later has the same effect.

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
  firmware/    ZIP inspection, SHA-256, manifests, MtkScatterParser, VbmetaPatcher, FirmwareLoader, PayloadBinExtractor, PayloadPartitionImageSource, RecoveryZipLoader
  safety/      SafetyPolicy, SideloadSafetyPolicy, IdentityVerifier, models   <- the gatekeepers
  operations/  OperationPlan, RestorePlanner, PortRomPlanner, FastbootScriptParser, OplusLockCheck, OperationEngine, SideloadEngine, reports, state machine
  adb/         ADB framing, AUTH + RSA key, AdbClient, AdbCommandParser, AdbDebloaterCatalog, RecoveryIdentityReader, AdbSideloadClient
  usb/         descriptor-based interface selection
  update/      GitHub release update checker (version comparison, trusted-URL check)
  logging/     redaction + in-memory log
app/    Android: USB host, SAF import, Compose UI (Stock Restore, Port ROM, terminal, debloater, Recovery / Sideload), view model, in-app updater (data/)
        assets/oplus/  two proprietary vendor partition images (see THIRD_PARTY_NOTICES.md)
        ui/Fx.kt       native Compose motion: status glyphs, aurora background, link light, progress bar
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
6. **Opt-in ADB & Fastboot terminal (`0.7.0`+, verified with bootloader lock)**: runs direct Fastboot/ADB commands and gated single-image `fastboot flash` behind an explicit enable switch; see **Command terminal (Fastboot and ADB)** below.

## Command terminal, ADB debloater and OPLUS partitions

### Command terminal (Fastboot and ADB)
The **Command terminal** tab sits behind an explicit enable switch and runs commands **outside `SafetyPolicy`**.
- **Fastboot**: `getvar`, `reboot [bootloader|fastboot|recovery]`, `flashing lock/unlock/get_unlock_ability`, `set_active`,
  `erase`, `create/resize/delete-logical-partition`, `snapshot-update`, `oem` and `raw`. Destructive commands ask for
  confirmation first. `fastboot flashing lock` also asks you to confirm the region
  (a cross-region ROM must never be locked).
- **ADB**: `adb shell ...` or a bare shell command, `adb reboot [bootloader|fastboot|recovery|sideload]`, and
  `adb logcat` (dumps and exits unless you pass your own flags). Shell commands that match the app's list of state-changing patterns (for example `settings put`, `setprop`) are flagged
  as outside `SafetyPolicy` and ask for confirmation. One pair of matching outer quotes around the whole
  shell command is removed (`1.1.2`).
- **Single-image `fastboot flash <partition>`** (gate added in `1.1.1`/`1.1.2`): pick an image with Android's
  file picker; images are split automatically (64 MiB pieces in FastbootD) and can be cancelled until the first piece is
  written. Raw UFS LUNs (`sda`-`sdf`), the boot chain and calibration/IMEI partitions are always refused. With a profile
  loaded, the connected phone must match the profile and the partition must be on its flash allowlist, otherwise you
  must tick an override box; with no profile, every flash needs the override box. The allowlist guards partition
  *names*, not whether the *image* is right for the partition.
- **Lock check** (`1.3.2`): before `flashing lock` the dialog uses the last FastbootD scan of the same phone to warn when
  `my_company`/`my_preload` are missing or placeholder-sized, when there was no scan, or when the built-in `my_preload`
  stub is installed; each requires an extra confirmation.

### ADB debloater
Lists installed packages with a risk rating (Recommended, Advanced, Expert, Unlisted, and DANGEROUS core system packages, which are hidden unless you switch
them on) and can, for user 0
only, uninstall (`pm uninstall -k --user 0`), disable (`pm disable-user`) or restore a package. The ratings come from a built-in
catalogue; they are guidance, not a guarantee. Removing system packages can break your phone.

### OPLUS `my_company` / `my_preload`
OnePlus stock OTAs do not contain these two partitions. If a custom ROM removed them, `/product` overlays fail to mount
and the stock Camera and Play certification break. **Zero-filled placeholders are wrong**: they are exactly what broke the
owner's phone, and the app no longer creates them.
- The restore plan now warns when `my_company`/`my_preload` are missing or 4096 bytes or smaller (it never creates them).
- The proper fix is to flash your own model's **genuine factory images** in FastbootD before updating or relocking.
- `1.2.0` adds an opt-in, off-by-default switch that adds the built-in `my_company.img` (empty) and `my_preload.img`
  (stub, from another OnePlus India model, **untested with a locked bootloader**) only for partitions detected as
  missing. It resets on disconnect and when new firmware is chosen.

## Port ROM mode (1.3.0 – 1.3.1)
A package that contains `super.img`, or a parseable `.bat`/`.sh` Fastboot script, is opened in **Port ROM** mode instead
of Stock Restore.
- Scripts are **parsed as text and never executed**. Understood lines become flash steps; anything not understood is
  listed in the skipped notes. Critical partitions, `--slot=all` and anything off the profile allowlist are skipped, and a
  referenced image that is missing blocks the plan.
- Without a script the standard order is `vbmeta*` -> `super` -> `init_boot`/`boot`. If the package has both
  `init_boot.img` and `init_boot_stock.img` you choose **Rooted** or **Stock**.
- A script variable such as `%IMG%` or `$IMG` is only resolved for `init_boot*`.
- Slot switching and data wipe are shown as separate steps, because a plan may contain only one kind of destructive step.
- Every step still runs through `SafetyPolicy`. **Never lock the bootloader on a Port ROM.** Flashing `super.img`
  replaces the whole `super` partition, including `my_company`/`my_preload`.
- Image size limit is 32 GiB (`1.3.0`) so a large `super.img` can be selected; flashing over 4 GiB has not been tested on hardware.

## Native AVB `vbmeta*` flag patching & MediaTek Scatter ROM mode (1.8.0 – 1.9.0)
- **Native `--disable-verity` and `--disable-verification` (`1.8.0`)**: Patches the 256-byte `AVB0` header flags at offset `120..123` (`0x01` / `0x02`) **in memory** right after SHA-256 verification and before `download:` — original `.img` files on storage are never modified. Available as inline chips on `vbmeta*` rows in **Operation plan → Flash**, as a toggle in **Port / Scatter ROM**, and in the **Command terminal** (`fastboot --disable-verity --disable-verification flash vbmeta ...`).
- **Embedded Lenovo / Moto tablet profile (`1.9.0`)**: Bundles `profiles/lenovo-idea-tab-pro-tb373fu.profile` (`P98300DA1`, `P98300DA2`, `TB373FU`, `TB375FC`, `XT2571-1`) directly into the APK alongside OnePlus Nord 4 (`CPH2661` / `CPH2663`), so users only need to select or auto-match their device with no separate profile file.
- **MediaTek SPFT v6 Scatter ROM flashing over Fastboot (`1.9.0`)**: `MtkScatterParser` reads `flash.xml` and `*scatter*.xml` manifests (read-only, XXE-hardened) from an extracted ROM folder (depth-2 scan of `image/`, `download_agent/`, `optional/`) or `.zip`, automatically blocks dangerous factory and boot-chain dump partitions (`preloader`, `pgpt`, `nvram`, `nvcfg`, `proinfo`, `efuse`, `tee`, `seccfg`, `lk`, etc.), and offers a **Quick ROM switch (`super.img` only)** toggle plus one-tap **Reboot to Recovery** / **Open Recovery / Sideload** handoff for optional DFE ZIPs.

## In-app updates (1.4.0)
Settings and diagnostics, and a banner on the Dashboard, tell you when a newer build exists in the repository's `builds`
release (`docs/UPDATES.md`). A newer build is only suggested when one is found.
- The app downloads the APK itself into private app cache (`cache/updates/`, HTTPS from
  `github.com/<repo>/releases/download/...`, HTTPS-only redirects up to 5 hops, 100 MiB limit), verifies its SHA-256
  against the value published in the release notes when one is there, and then hands it to Android's package installer.
  Android asks you to allow "Install unknown apps" for this app the first time.
- Once Android finishes installing the update, the cached APK is deleted automatically (`MY_PACKAGE_REPLACED` receiver,
  with a startup cleanup fallback).
- **Play Protect note**: Because this is a sideloaded app distributed via GitHub Releases that requests
  `REQUEST_INSTALL_PACKAGES` for its in-app updater, Google Play Protect may display a false-positive warning on
  install (tap **More details -> Install anyway**). The full source is public under GPL-3.0, and every release includes
  a `SHA256SUMS.txt` file you can verify.
- The repository must be public: the app sends no login or token.
- Android only accepts an update signed with the same key as the installed app (`docs/CI_SIGNING.md`).

## Recovery / ADB Sideload feature

The **Recovery / Sideload** workflow (`SideloadScreen`, `RecoveryIdentityReader`, `RecoveryZipLoader`,
`AdbSideloadClient`, `DeviceTransitionCoordinator`, `SideloadSafetyPolicy`, `SideloadEngine`) provides:
1. **Connected device & recovery state detection and verification**.
2. **Recovery-flashable ROM ZIP selection & SHA-256**.
3. **ADB Sideload transport & protocol (`sideload-host:<size>:<block_size>`)**.
4. **Disconnect/reconnect transition tracking across Fastboot, Fastbootd, and Recovery**.
5. **Strict compatibility & package-type gating**.

## Community
Questions, bug reports and testing feedback: [OTG Fastboot Flasher on Telegram](https://t.me/otgfastbootflasher) or
GitHub Issues.

## Privacy
The manifest declares two special permissions. **INTERNET** is used for the update check and the in-app APK download
(`docs/UPDATES.md`); no device identifier, firmware content, log, account or token is ever sent, and `UpdateRepository.kt`
is the only network code in the app. **REQUEST_INSTALL_PACKAGES** lets the app hand a downloaded update to Android's
installer, which still shows its own confirmation screen.
Logs are redacted (serials masked) and exported only when you press "Save redacted log as file".

## Licence
Copyright (C) 2026 Md Rehan Fazal (xenusrehan).

Licensed under the **GNU General Public License v3.0 (GPL-3.0)** — see `LICENSE`. Forks and modified builds must preserve copyright/attribution notices and release their full source code under GPL-3.0. Proprietary vendor partition images in `app/src/main/assets/oplus/` are excluded and documented separately in `THIRD_PARTY_NOTICES.md`.
