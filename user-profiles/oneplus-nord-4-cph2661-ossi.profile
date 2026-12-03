# OWNER IMPORT FILE for app versions 0.6.0 and older (0.6.1+ already accepts 'ossi' in its bundled profile).
# The app ignores an imported profile whose id equals a bundled one, so this copy has its own id. It is the bundled
# 0.6.1 Nord 4 profile plus nothing else: FastbootD also accepts the stock recovery's name 'ossi'.
# In FastbootD (product 'ossi') only this profile matches, so the app selects it by itself.
# OnePlus Nord 4 (CPH2661).
#
# The company-assigned Fastboot `product` identifier reported by the OnePlus Nord 4 is "pineapple"
# ("avalon" and "audi" are community names used to distinguish regional variants, while OxygenOS recovery/OTA metadata
# also uses OP5D5BL1 / OP5E93L1).
#
# This profile is verified and enabled out of the box for Fastboot, Fastbootd (including chunked sparse transfers),
# and Recovery / ADB Sideload. The owner has also enabled bootloader unlock and active-slot changes. Both stay behind the
# safety policy: unlock needs a backup confirmation plus a separate confirmation naming the exact device, only runs from
# bootloader Fastboot mode and is refused when the phone is already unlocked; a slot change needs a valid slot and the
# plan confirmation.
#
# Critical partitions are NOT open by default. This profile permits exactly four, by exact slotted name:
#   - modem_a, modem_b : the radio firmware image only. It is flashed (to the ACTIVE slot only) in the optional phase 3 of a
#                        stock restore, from the bootloader's fastboot, together with dsp and bluetooth (not critical).
#   - userdata, metadata: only through the "Delete data" plan, which has its own confirmation and needs a backup confirmation.
# Everything else stays blocked: the boot chain (abl, xbl, xbl_config, tz, hyp, aop, devcfg, keymaster, imagefv, uefisecapp,
# qupfw, shrm, cpucp, featenabler, uefi...), calibration and identity (persist, modemst1/2, fsg, fsc, efs, devinfo...), misc and frp.
# Boot-chain images carry anti-rollback counters: flashing an older one can leave the phone unable to start at all.
#
# In userspace FastbootD this phone reports its Android device name OP5E93L1 instead of the bootloader name pineapple
# (seen on the owner's phone, 2026-10-29) under the custom ROM, and the name `ossi` under the stock OxygenOS recovery's
# FastbootD (seen on the owner's phone, 2026-11-24, right after the bootloader had verified the same phone as pineapple).
# fastbootd-product therefore accepts OP5E93L1 and ossi in FastbootD mode only. In bootloader Fastboot only `pineapple`
# is accepted. `ossi` is accepted on one observation of the owner's own phone; it is not independently documented.
#
# sideload-devices lists the names a RECOVERY may report: the Fastboot product, the community names that custom
# recoveries use, and this phone's own OTA code OP5E93L1. OP5D5BL1 is deliberately NOT listed: it is another regional
# variant's OTA code, and accepting it would let a package built for a different variant through.
profile-format: 1
id: oneplus-nord-4-cph2661-ossi
marketing-name: OnePlus Nord 4 (stock FastbootD name ossi)
model: CPH2661
fastboot-product: pineapple
fastbootd-product: OP5E93L1, ossi
verification: verified
evidence: Company-assigned Fastboot product identifier reported by OnePlus Nord 4 (CPH2661) is pineapple (avalon and audi are community regional variant names; OP5E93L1 is this unit's OxygenOS OTA device identifier). Not independently documented.
flash-allowlist: super, boot, boot_a, boot_b, init_boot, init_boot_a, init_boot_b, vendor_boot, vendor_boot_a, vendor_boot_b, dtbo, dtbo_a, dtbo_b, recovery, recovery_a, recovery_b, vbmeta, vbmeta_a, vbmeta_b, vbmeta_system, vbmeta_system_a, vbmeta_system_b, vbmeta_vendor, vbmeta_vendor_a, vbmeta_vendor_b, odm, odm_a, odm_b, odm_dlkm, odm_dlkm_a, odm_dlkm_b, product, product_a, product_b, system, system_a, system_b, system_ext, system_ext_a, system_ext_b, vendor, vendor_a, vendor_b, vendor_dlkm, vendor_dlkm_a, vendor_dlkm_b, system_dlkm, system_dlkm_a, system_dlkm_b, my_bigball, my_bigball_a, my_bigball_b, my_carrier, my_carrier_a, my_carrier_b, my_company, my_company_a, my_company_b, my_engineering, my_engineering_a, my_engineering_b, my_heytap, my_heytap_a, my_heytap_b, my_manifest, my_manifest_a, my_manifest_b, my_preload, my_preload_a, my_preload_b, my_product, my_product_a, my_product_b, my_region, my_region_a, my_region_b, my_stock, my_stock_a, my_stock_b, modem_a, modem_b, dsp_a, dsp_b, bluetooth_a, bluetooth_b
erase-allowlist: cache, userdata, metadata
critical-partitions-permitted: modem_a, modem_b, userdata, metadata
allow-unlock: true
allow-slot-change: true
allow-chunked-download: true
allow-sideload: true
sideload-devices: pineapple, avalon, audi, OP5E93L1
notes: Verified OnePlus Nord 4 (pineapple) profile with Fastboot, Fastbootd chunked download and Recovery ADB Sideload enabled. Unlock and slot change are enabled but still confirmation-gated. Critical partitions: only modem_a/modem_b (radio image) and userdata/metadata (Delete data plan); the boot chain and calibration partitions stay blocked.
