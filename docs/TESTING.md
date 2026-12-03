# Tests

Run: `./gradlew :core:test`, or offline `scripts/run-core-tests.sh`.

| Area | Test classes |
|---|---|
| Fastboot response parsing, timeouts, disconnects, malformed replies | `FastbootResponseParserTest`, `FastbootClientTest`, `FastbootIdentityReaderTest` |
| Device identity matching, profile format | `DeviceProfileParserTest`, `ProfileMatcherTest`, `SafetyPolicyTest` |
| Disconnect/reconnect transitions across Fastboot, Fastbootd, and Recovery | `DeviceTransitionCoordinatorTest`, `SideloadSafetyAndWorkflowTest` |
| Firmware ZIP validation, corruption, traversal, duplicates, SHA-256, manifests, on-demand payload staging | `ZipInspectorTest`, `FirmwareLoaderTest`, `FirmwareManifestTest`, `HashingTest`, `PayloadBinExtractorTest` |
| Two-phase Stock Restore planner & FastbootD logical partition create/delete/resize/flash | `RestorePlannerAndLogicalPartitionTest` |
| Recovery-flashable ROM ZIP inspection, metadata/updater-script parsing, SHA-256 | `RecoveryZipInspectorTest`, `SideloadSafetyAndWorkflowTest` |
| Partition allowlists, critical partitions, erase/unlock/slot rules | `SafetyPolicyTest`, `OperationEngineSafetyTest`, `SparseFlashTest` |
| Operation state transitions, success/failure reporting | `OperationEngineSafetyTest`, `SideloadSafetyAndWorkflowTest` |
| ADB framing, auth, key format, read-only queries | `AdbTest` |
| ADB sideload transport & `sideload-host` protocol, progress, cancel, errors | `AdbSideloadProtocolTest`, `SideloadSafetyAndWorkflowTest` |
| USB interface selection from descriptors | `UsbInterfaceSelectorTest` |
| Cable test (download-only, speeds, failures, cancel) | `FastbootLinkTest` |
| Pause/resume of stopped plans | `ResumeTest` |
| Radio-firmware phase, firmware-only-in-bootloader policy, data wipe | `FirmwarePhaseAndDataWipeTest` |
| FastbootD sparse-piece cap | `FastbootdPieceCapTest` |
| Logging and redaction | `RedactorTest` |
| In-app update release parsing and comparison | `UpdateTest` |

## Mandatory safety tests (in `OperationEngineSafetyTest` / `SafetyPolicyTest` / `RestorePlannerAndLogicalPartitionTest` / `SideloadSafetyAndWorkflowTest`)
unknown device · mismatched product · unverified Nord 4 profile blocks flash/erase/unlock/sideload even with a forged identity (device receives zero
destructive commands) · no product name hard-coded in core sources · unknown partition erase · unlock without confirmation · corrupted/truncated archive · checksum
mismatch · disconnect stops the sequence · failed operation never recorded as success · UI cannot bypass the safety
module (reflection + source-scan checks for both `FastbootClient` and `AdbSideloadClient`, including logical partition commands) · reboot/mode change/reconnect forces re-verification · logical partition create/delete/resize/flash blocked in bootloader mode · invalid plans never run · wrong package type, insufficient compatibility evidence, or non-sideload recovery state blocks ADB sideload.

## Not covered (needs hardware, not run)
USB permission flow, real device discovery, real read-only Fastboot/Recovery queries, real reboots, real cable-pull recovery, real recovery `fuse_sideload` timing, and
everything in `app/` (Compose UI, view model). The fake Fastboot and Recovery/ADB Sideload devices exercise the wire protocol logic, but **verify the whole workflow against a physical test device before claiming real-device support**.
