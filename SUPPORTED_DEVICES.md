# Supported devices

The app selects the matching profile by itself from the connected phone's exact Fastboot `product` (or, for sideload,
the recovery's `ro.product.device`). Phones with no matching profile are **not** supported: they are never verified and
nothing destructive is allowed.

| Device | Profile | Status | Allowed |
|---|---|---|---|
| OnePlus Nord 4 (CPH2661) | `oneplus-nord-4-cph2661` (bundled) | **Verified on the owner's statement (`pineapple`); not independently documented. Not tested on a real device by the project.** | Fastboot & Fastbootd flashing of the profile's allowlist (including chunked sparse transfers), erase `cache`, Recovery / ADB Sideload (recovery reporting `pineapple`, `avalon`, `audi` or `OP5E93L1`), diagnostics, reboot. Unlock and slot change are enabled but confirmation-gated (unlock is refused while the bootloader is already unlocked). No critical partitions. |
