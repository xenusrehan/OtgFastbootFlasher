# How safety is enforced

The rules live in code paths the UI cannot skip, not in dialogs.

1. **Compile-time isolation.** The destructive `FastbootClient` methods (`flash`, `erase`, `unlock`, `set_active`,
   `download`) are `internal` to the `core` module. The app module cannot call them. The only caller is `OperationEngine`
   (a test checks this by scanning the sources).
2. **One gatekeeper.** `SafetyPolicy` is a final class with no public constructor and no interface to implement.
   `OperationEngine` calls it before **every** destructive step.
3. **Fresh evidence.** Before each destructive step the engine re-reads the identity from the device. The policy compares
   it with the earlier verification, with the connection session, and with the profile.
4. **Verification is not connection.** `IdentityVerifier` needs a consistent reading, a known Fastboot sub-mode, a
   reported product, a `verified` profile and an exact match. A reconnect, reboot or mode change starts a new session and
   invalidates the old verification.
5. **Confirmations only add requirements.** User confirmations (plan, manual target and partitions, erase, backup,
   unlock-for-this-device) are captured at the moment they are given and bound to the exact plan hash / product. They can
   never override a failed check.
6. **Plans are constrained.** One kind of destructive action per plan, no duplicates, a reboot only as the last step, no
   generic erase-all. An invalid plan is never executed.
7. **Image integrity.** ZIP entries are CRC- and size-checked (the JDK does not do this itself), hashed with SHA-256,
   re-read and re-hashed immediately before sending, and compared with the plan.
8. **Truthful results.** A step is `SUCCEEDED` only after the device answered `OKAY` **and** a post-check passed. A drop
   after the command was sent is `UNCONFIRMED`. Overall success requires every step to succeed. The sequence stops at the
   first non-success.
9. **Cancellation.** Possible only before the destructive command is sent; the UI disables Cancel afterwards.
10. **No exfiltration.** No INTERNET permission; redacted, in-memory logs.

## Threat model
These controls prevent *accidental* misuse and UI bugs. They are not a sandbox against hostile code running inside the app
process (such code could use reflection). The app does not defend the phone against a malicious *profile* you chose to
mark `verified`, or against a firmware package that is genuine-looking but wrong for your device and matches a
checksum you supplied.
