# Tests

Run: `./gradlew :core:test`, or offline `scripts/run-core-tests.sh`. At the time of writing: **223 tests, all passing**
(compiled with warnings as errors).

| Area | Test classes |
|---|---|
| Fastboot response parsing, timeouts, disconnects, malformed replies | `FastbootResponseParserTest`, `FastbootClientTest`, `FastbootIdentityReaderTest` |
| Device identity matching, profile format | `DeviceProfileParserTest`, `SafetyPolicyTest` |
| Firmware ZIP validation, corruption, traversal, duplicates, SHA-256, manifests | `ZipInspectorTest`, `FirmwareLoaderTest`, `FirmwareManifestTest`, `HashingTest` |
| Partition allowlists, critical partitions, erase/unlock/slot rules | `SafetyPolicyTest`, `OperationEngineSafetyTest` |
| Operation state transitions, success/failure reporting | `OperationEngineSafetyTest` |
| ADB framing, auth, key format, read-only queries | `AdbTest` |
| USB interface selection from descriptors | `UsbInterfaceSelectorTest` |
| Logging and redaction | `RedactorTest` |

## Mandatory safety tests (all in `OperationEngineSafetyTest` / `SafetyPolicyTest`)
unknown device · mismatched product · unverified Nord 4 profile blocks flash/erase/unlock even with a forged identity (device receives zero
destructive commands) · no product name hard-coded in core sources · unknown partition erase · unlock without confirmation · corrupted/truncated archive · checksum
mismatch · disconnect stops the sequence · failed operation never recorded as success · UI cannot bypass the safety
module (reflection + source-scan checks) · reboot/mode change/reconnect forces re-verification · invalid plans never run.

## Not covered (needs hardware, not run)
USB permission flow, real device discovery, real read-only Fastboot queries, real reboots, real cable-pull recovery, and
everything in `app/` (Compose UI, view model). The fake device exercises the same protocol logic, but **no real phone was
used**. Test destructive operations only on a spare phone.
