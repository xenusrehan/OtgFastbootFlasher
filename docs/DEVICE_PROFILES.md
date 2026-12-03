# Device compatibility profiles

The app **automatically selects** the profile that matches the connected phone (exact Fastboot `product`, or the exact
Recovery `ro.product.device` for sideload), so a supported phone needs no import. The **OnePlus Nord 4 (CPH2661)**
(`fastboot-product: pineapple`) ships as a bundled, verified profile in `profiles/`. A phone that matches no profile gets
**no** profile: it is never verified and nothing destructive is allowed. Custom profiles (`*.profile`) can be bundled in
`profiles/` or imported in Settings.

## Format (strict: unknown keys, duplicate keys, bad values → the whole file is rejected)
```
profile-format: 1                       # required, must be 1
id: my-phone-model                      # required, [a-z0-9._-], max 64
marketing-name: My Phone                # required
model: ABC-123                          # optional, informational only (never used for matching)
fastboot-product: codename1, codename2  # required; compared EXACTLY with `fastboot getvar product`
fastboot-variant: A, B                  # optional; empty = no constraint
verification: unverified | verified     # required
evidence: <where the identity was established>   # REQUIRED when verified
flash-allowlist: boot, vendor_boot      # partitions that may be flashed (empty = none)
erase-allowlist: cache                  # partitions that may be erased (empty = none)
critical-partitions-permitted:          # boot-chain/calibration/user-data partitions this reviewed procedure allows
allow-unlock: false                     # default false
allow-slot-change: false                # default false
allow-chunked-download: false           # default false; true lets an image bigger than max-download-size be sent in sparse pieces
allow-sideload: false                   # default false; true allows Recovery / ADB Sideload of a verified ROM ZIP
sideload-devices: codename1             # optional; recovery device identifiers accepted for sideload (defaults to fastboot-product)
fastbootd-product: name2               # optional; extra product names accepted ONLY in userspace FastbootD (some phones report their Android device name there)
notes: free text
```
`#` starts a comment line.

## Included profiles & automatic selection
- `oneplus-nord-4-cph2661.profile`: **verified** on the owner's statement (not independently documented). Matches the
  Fastboot product `pineapple` (the owner states `avalon` and `audi` are community names for regional variants).
  In FastbootD it also accepts `OP5E93L1` (what the owner's phone reports there under the custom ROM) and `ossi` (what it reports under the stock OxygenOS recovery; one observation, not independently documented); bootloader Fastboot still needs `pineapple`.
  Allows flashing the boot-image-class and dynamic partitions in its allowlist (chunked sparse downloads), erasing `cache`,
  and Recovery ADB Sideload for a recovery reporting `pineapple`, `avalon`, `audi` or this unit's OTA code `OP5E93L1`.
  Unlock and slot change are enabled by the owner but stay confirmation-gated (unlock: backup confirmation plus a device-named confirmation, bootloader mode only, refused if already unlocked; slot change: valid slot only). Since 0.6.0 it permits exactly four critical names: `modem_a`, `modem_b` (radio firmware, bootloader fastboot only) and `userdata`, `metadata` (erase only, with a backup confirmation); it never allows the boot chain (`abl`, `xbl`, `tz`, ...) or calibration data (`persist`, `modemst1/2`, `fsg`). An imported profile with the same id as a bundled one is ignored (the bundled one wins); an imported profile with a different id is loaded after the bundled ones, and is chosen only when the connected phone matches it and no earlier profile does (or it is already selected). `OP5D5BL1` (another variant's OTA code) is deliberately not
  accepted.
- **Selection, not invention:** `ProfileMatcher` only chooses among loaded profiles by exact match. It keeps your
  current selection if it still matches. If nothing matches, no profile is selected and the identity check reports it.
