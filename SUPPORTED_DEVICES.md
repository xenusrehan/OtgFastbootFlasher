# Supported devices

The app selects the matching profile automatically from the connected device's exact Fastboot `product` (or, for sideload,
the recovery's `ro.product.device`). Devices with no matching profile are **not** supported on the guided flashing tabs:
they are never verified and nothing destructive is allowed.

| Device | Models & Regions | Community Codenames / Fastboot / FastbootD | Profile | Status |
|---|---|---|---|---|
| **OnePlus Nord 4** | **CPH2661** (India), **CPH2663** (Global & EU/EEA) | `avalon` (listed by LineageOS for both models) / `audi` (owner-stated regional name, not independently sourced) · Fastboot: `pineapple` · FastbootD: `OP5E93L1`, `ossi` | `oneplus-nord-4-cph2661` (bundled) | **Hardware-verified on physical `CPH2661` only (v0.6.3–v1.1.1). `CPH2663` is listed alongside `CPH2661` under `avalon` on the LineageOS Wiki install page, but is untested on physical hardware.** |
| **Lenovo Idea Tab Pro / Xiaoxin Pad Pro 2025 / Moto Pad 60 Pro** | **TB373FU** (ROW), **TB375FC** (CN), **XT2571-1** (Moto Pad 60 Pro) | MediaTek Dimensity 8300 (`MT8792` / `MT6897`) · Fastboot: `P98300DA1`, `P98300DA2` · FastbootD & Sideload: `TB373FU`, `TB375FC`, `XT2571-1` | `lenovo-idea-tab-pro-tb373fu` (bundled) | **Bootloader identity captured directly via `fastboot getvar all` on physical `TB373FU` (`P98300DA1`). `P98300DA2` observed in `TB375FC` SPFT v6 manifests. Full ROM flashing and `TB375FC` / `XT2571-1` are untested on physical hardware.** |

> **OnePlus Nord 4 region safety note:** `CPH2661` is the India model and `CPH2663` is described by the project owner as the Global/EU model
> (the LineageOS install page lists both model numbers under `avalon` but names no regions). The bundled profile accepts the
> identifiers the owner observed on `CPH2661`; `CPH2663` has never been tested on hardware, so treat it as unverified. Always flash an official OxygenOS
> package matching your phone's original factory region (`CPH2661` IN vs. `CPH2663` EU/EEA or Global) — never lock the
> bootloader on a cross-region ROM. China's OnePlus Ace 3V (`PJF110`) is a different model and is not supported by this profile.

> **Lenovo / Moto Tab safety note:** The bundled tablet profile permits `lk`/`lk_a`/`lk_b` in Bootloader Fastboot for the
> community-LK unlock workflow (`flashing unlock_critical` + `flashing unlock` + `--disable-verity --disable-verification` on `vbmeta*`).
> Always confirm `unlocked: yes` and restore your SKU's official stock `lk_a` before booting Android (booting Android with community LK
> triggers Red State), and never relock the bootloader on a custom or port ROM. ROM flashing runs over Fastboot / FastbootD / ADB Sideload
> (requires an unlocked bootloader; not a BROM/Preloader unbrick tool).
