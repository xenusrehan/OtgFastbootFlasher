# How safety is enforced

The rules live in code paths the UI cannot skip, not in dialogs.

1. **Compile-time isolation.** The destructive `FastbootClient` methods (`flash`, `erase`, `unlock`, `set_active`,
   `download`, `delete-logical-partition`, `create-logical-partition`, `resize-logical-partition`) and
   `AdbSideloadClient.sideloadUnchecked` are `internal` to the `core` module. The app module cannot call them. The only
   callers are `OperationEngine` and `SideloadEngine` (tests check this by scanning the sources).
2. **Gatekeepers.** `SafetyPolicy` (for Fastboot and FastbootD) and `SideloadSafetyPolicy` (for Recovery / ADB Sideload)
   are final classes with no public constructors and no interfaces to implement. The engines call them immediately before
   every destructive step.
3. **Fresh evidence.** Before each destructive step the engine re-reads the identity/state from the device. The policy
   compares it with the earlier verification, with the connection session, and with the profile.
4. **Verification is not connection.** `IdentityVerifier` needs a consistent reading, a known Fastboot sub-mode (or
   `sideload` state for recovery sideload), a reported product/device, a `verified` profile and an exact match.
   `DeviceTransitionCoordinator` tracks disconnect/reconnect transitions between Fastboot, Fastbootd, and Recovery,
   invalidates old session verification upon disconnect, and detects device swaps or unexpected modes on reconnect.
5. **Confirmations only add requirements.** User confirmations (plan, manual target and partitions, erase, backup,
   unlock-for-this-device, sideload target) are captured at the moment they are given and bound to the exact plan hash /
   product. They can never override a failed check.
6. **Plans, logical partitions, and package types are constrained.** One kind of destructive category per plan, no
   duplicates, a reboot only as the last step, no generic erase-all, and strict ordering when logical partitions are
   deleted, created/resized, and flashed. Logical partition operations (`delete-logical-partition`,
   `create-logical-partition`, `resize-logical-partition`) and logical partition flashes inside `super` are permitted
   ONLY when the device is in userspace `FastbootD` mode (`is-userspace: yes`). For Recovery / ADB Sideload,
   `SideloadSafetyPolicy` blocks execution if the selected ZIP is a Fastboot `.img` archive or unrecognized ZIP, if the
   package lacks sufficient compatibility evidence (`META-INF/com/android/metadata` `pre-device` or `updater-script`
   device assertion), or if incremental `pre-build` requirements cannot be verified.
7. **Image and ROM ZIP integrity.** ZIP entries are CRC- and size-checked (the JDK does not do this itself), hashed with
   SHA-256, re-read and re-hashed immediately before sending, and compared with the confirmed plan. For `payload.bin`
   packages, partitions are staged one at a time on demand, hashed before sending, and evicted immediately afterwards.
8. **Truthful results.** A step is `SUCCEEDED` only after the device answered `OKAY` (with a passing post-check) or
   `DONEDONE` (in recovery sideload). A drop after the command was sent is `UNCONFIRMED`.
9. **Cancellation.** Possible only before the destructive command is sent (or before all sideload blocks are committed);
   the UI disables Cancel afterwards.
10. **No exfiltration.** The only network use is the update check (one HTTPS GET to api.github.com) and, when you press Download, the APK download from github.com release URLs (https only, 100 MB limit); neither sends device, firmware, log, account or token data (see docs/UPDATES.md). The app declares `REQUEST_INSTALL_PACKAGES` to pass the downloaded APK to Android's installer, which asks for its own confirmation and accepts only an update signed with the installed app's key. Logs are redacted and in memory.

## Threat model
These controls prevent *accidental* misuse and UI bugs. They are not a sandbox against hostile code running inside the app
process (such code could use reflection). The app does not defend the phone against a malicious *profile* you chose to
mark `verified`, or against a firmware package that is genuine-looking but wrong for your device and matches a
checksum you supplied.
