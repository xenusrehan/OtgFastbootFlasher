# Device compatibility profiles

A profile tells the app which phone it is allowed to treat as "this device" and which partitions it may touch.
Profiles are plain text files named `*.profile`, bundled from `profiles/` or imported in Settings.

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
notes: free text
```
`#` starts a comment line.

## Rules the app enforces
- **Exact matching.** Products are compared as written: no case folding, no aliases, no mapping from marketing names,
  USB IDs, serial numbers or chipsets. A product seen on one unit is never added as an alias of another codename.
- **`unverified` profiles never enable destructive actions**, whatever else they say.
- Critical partitions (bootloader chain, modem/calibration, `persist`, `userdata`, `metadata`, …; slot suffix ignored)
  additionally need `critical-partitions-permitted`.
- Unknown partitions are refused. `all` and `*` are never accepted.

## How a profile becomes `verified` (procedure)
1. Obtain the phone's identity from **manufacturer documentation or a trustworthy independent source** for that exact
   model/region variant, not from a forum post or from this app's own output alone.
2. On a **spare, non-daily** unit in Fastboot mode, read `getvar product`, `variant`, and `version-bootloader` with the
   app's read-only Device screen and compare them with the documentation.
3. If they disagree, **stop**: the profile stays `unverified`. Do not "fix" it by adding the observed value as an alias.
4. Only when documentation and observation agree, set `verification: verified`, write what you used in `evidence:`, and
   keep allowlists as small as the procedure needs.
5. Review it with someone else. The app cannot check that the evidence is true.

## Included profiles
- `oneplus-nord-4-cph2661.profile`: **unverified.** Matches the Fastboot product `pineapple`, which is what a unit reports
  (`avalon` is the community name). It allows nothing destructive; import your own reviewed profile to flash.
