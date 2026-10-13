# Supported devices

**None are verified.** Destructive actions (flash, erase, unlock, slot change) are disabled for every device until a profile
for it has been independently verified (see `docs/DEVICE_PROFILES.md`).

| Device | Profile | Status | Allowed |
|---|---|---|---|
| OnePlus Nord 4 (CPH2661) | `oneplus-nord-4-cph2661` | **Unverified.** Matches the Fastboot product `pineapple` (what the unit reports; `avalon` is the community name). Not independently documented, so destructive actions stay off until you import a reviewed profile. | Read-only diagnostics and reboot only |

Read-only queries and reboots work on any phone that exposes a standard Fastboot or ADB interface, but this has not been
tested on real hardware.
