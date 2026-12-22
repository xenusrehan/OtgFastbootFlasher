# Lenovo Idea Tab Pro (TB373FU) / Xiaoxin Pad Pro 2025 (TB375FC) / Motorola Moto Pad 60 Pro (XT2571-1) — MediaTek Dimensity 8300 (MT8792 / MT6897).
#
# Verified from a direct `fastboot getvar all` capture on a physical Lenovo Idea Tab Pro (TB373FU):
#   product: P98300DA1 (P98300DA2 also used on sibling TB375FC / MT6897 SPFT v6 ROM packages)
#   modelname: TB373FU
#   hwboardid: MT8792_12+256_19
#   version-bootloader: P98300DA1_1fbf52d6_202503030909
#   max-download-size: 0x8000000 (128 MiB)
#   slot-count: 2 (A/B)
#
# Physical partitions exposed by bootloader fastboot:
#   boot (_a/_b), init_boot (_a/_b), vendor_boot (_a/_b), dtbo (_a/_b),
#   vbmeta (_a/_b), vbmeta_system (_a/_b), vbmeta_vendor (_a/_b), super, userdata, lk (_a/_b).
#
# Critical partitions explicitly permitted for this device's documented bootloader unlock workflow:
#   - lk, lk_a, lk_b : required to flash the temporary community lk_a image before unlocking, and to restore
#                      your SKU's official stock lk_a image after confirming `unlocked: yes` (never boot Android
#                      with community LK installed, or the tablet enters Red State). Bootloader Fastboot mode only.
#   - userdata, metadata : permitted for the confirmation-gated "Delete data" flow.
# All other boot-chain and calibration partitions (preloader, tee, nvdata, nvram, proinfo, persist, seccfg, frp...)
# remain blocked by SafetyPolicy.
#
# Lenovo Xiaoxin Pad Pro 2025 (TB375FC) and Motorola Moto Pad 60 Pro (XT2571-1) share the same hardware platform
# and are included for model reference, FastbootD, and Recovery / ADB Sideload matching (untested on physical
# TB375FC / XT2571-1 hardware).
profile-format: 1
id: lenovo-idea-tab-pro-tb373fu
marketing-name: Lenovo Idea Tab Pro / Xiaoxin Pad Pro 2025 / Moto Pad 60 Pro
model: TB373FU / TB375FC / XT2571-1
fastboot-product: P98300DA1, P98300DA2
fastbootd-product: TB373FU, TB375FC, XT2571-1
verification: verified
evidence: Bootloader identity captured directly via `fastboot getvar all` on physical Lenovo Idea Tab Pro TB373FU (product P98300DA1, hwboardid MT8792_12+256_19, build TB373FU_ROW_OPEN_USER_M1.491_U_ZUI_16.0); P98300DA2 observed in TB375FC MT6897 SPFT v6 flash.xml and scatter manifests. Xiaoxin Pad Pro 2025 (TB375FC) and Moto Pad 60 Pro (XT2571-1) are included as same-hardware siblings (untested on physical TB375FC/XT2571-1 hardware). Patched-LK unlock workflow documented on XDA threads 4717695 and 4756968.
flash-allowlist: super, lk, lk_a, lk_b, boot, boot_a, boot_b, init_boot, init_boot_a, init_boot_b, vendor_boot, vendor_boot_a, vendor_boot_b, dtbo, dtbo_a, dtbo_b, vbmeta, vbmeta_a, vbmeta_b, vbmeta_system, vbmeta_system_a, vbmeta_system_b, vbmeta_vendor, vbmeta_vendor_a, vbmeta_vendor_b, system, system_a, system_b, system_ext, system_ext_a, system_ext_b, system_dlkm, system_dlkm_a, system_dlkm_b, product, product_a, product_b, vendor, vendor_a, vendor_b, vendor_dlkm, vendor_dlkm_a, vendor_dlkm_b, odm, odm_a, odm_b, odm_dlkm, odm_dlkm_a, odm_dlkm_b
erase-allowlist: userdata, metadata
critical-partitions-permitted: lk, lk_a, lk_b, userdata, metadata
allow-unlock: true
allow-slot-change: true
allow-chunked-download: true
allow-sideload: true
sideload-devices: P98300DA1, P98300DA2, TB373FU, TB375FC, XT2571-1
notes: Supports Lenovo Idea Tab Pro (TB373FU), Xiaoxin Pad Pro 2025 (TB375FC), and Motorola Moto Pad 60 Pro (XT2571-1). Bootloader Fastboot matches exact products 'P98300DA1' and 'P98300DA2' (max-download-size 128 MiB, chunked sparse download enabled for 9 GiB super). Permits lk/lk_a/lk_b in bootloader Fastboot for the community-LK unlock workflow — always verify `unlocked: yes` and restore your SKU's stock lk_a before booting Android.
