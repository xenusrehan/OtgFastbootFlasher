# OWNER-OVERRIDE profile for the unit connected on 2026-10-12.
#
# Product string was read from this phone by the owner (Device information screen): "pineapple".
# The documented codename for OnePlus Nord 4 (CPH2661) is "avalon". That discrepancy is NOT resolved.
# This profile exists only because the owner chose to proceed; it matches ANY phone that reports "pineapple".
# Check Settings > About device > Model number (or the box / SIM-tray label) BEFORE flashing anything.
# Allowed: boot-image-class partitions only. This version works with the app build that does NOT yet know
# 'allow-chunked-download' (images over the phone's 768 MiB download limit, such as super, are refused by that build).
# Not allowed: critical partitions, erase, unlock, slot change.
# This file is meant to be IMPORTED by the owner; it is deliberately not bundled with the app (see user-profiles/README.txt).
profile-format: 1
id: owner-override-pineapple-unit-nochunk
marketing-name: Owner unit reporting product pineapple (believed OnePlus Nord 4 CPH2661)
model: CPH2661
fastboot-product: pineapple
verification: verified
evidence: Product string read by the owner from the connected unit in Fastboot (bootloader unlocked, 2 slots). Not independently documented; differs from documented Nord 4 codename avalon. Owner accepts the risk.
flash-allowlist: boot, boot_a, boot_b, init_boot, init_boot_a, init_boot_b, vendor_boot, vendor_boot_a, vendor_boot_b, dtbo, dtbo_a, dtbo_b, recovery, recovery_a, recovery_b, vbmeta, vbmeta_a, vbmeta_b, vbmeta_system, vbmeta_system_a, vbmeta_system_b, vbmeta_vendor, vbmeta_vendor_a, vbmeta_vendor_b
erase-allowlist:
critical-partitions-permitted:
allow-unlock: false
allow-slot-change: false
notes: Owner override. Model identity unconfirmed. Do not use for firmware built for another model.
