# Supported devices

The app selects the matching profile automatically from the connected phone's exact Fastboot `product` (or, for sideload,
the recovery's `ro.product.device`). Phones with no matching profile are **not** supported on the guided flashing tabs:
they are never verified and nothing destructive is allowed.

| Device | Models & Regions | Community Codenames / Fastboot / FastbootD | Profile | Status |
|---|---|---|---|---|
| **OnePlus Nord 4** | **CPH2661** (India), **CPH2663** (Global & EU/EEA) | `avalon` (listed by LineageOS for both models) / `audi` (owner-stated regional name, not independently sourced) · Fastboot: `pineapple` · FastbootD: `OP5E93L1`, `ossi` | `oneplus-nord-4-cph2661` (bundled) | **Hardware-verified on physical `CPH2661` only (v0.6.3–v1.1.1). `CPH2663` is listed alongside `CPH2661` under `avalon` on the LineageOS Wiki install page, but is untested on physical hardware.** |

> **Region safety note:** `CPH2661` is the India model and `CPH2663` is described by the project owner as the Global/EU model
> (the LineageOS install page lists both model numbers under `avalon` but names no regions). The bundled profile accepts the
> identifiers the owner observed on `CPH2661`; `CPH2663` has never been tested on hardware, so treat it as unverified. Always flash an official OxygenOS
> package matching your phone's original factory region (`CPH2661` IN vs. `CPH2663` EU/EEA or Global) — never lock the
> bootloader on a cross-region ROM. China's OnePlus Ace 3V (`PJF110`) is a different model and is not supported by this profile.
