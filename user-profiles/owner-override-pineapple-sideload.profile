# OWNER-OVERRIDE profile with Recovery / ADB Sideload enabled for the unit connected on 2026-10-12.
#
# Product string was read from this phone by the owner (Device information screen): "pineapple".
# The documented codename for OnePlus Nord 4 (CPH2661) is "avalon". Some recovery builds report "pineapple" or "avalon"
# in ro.product.device / META-INF/com/android/metadata.
# Check Settings > About device > Model number (or the box / SIM-tray label) BEFORE flashing or sideloading anything.
# This file is meant to be IMPORTED by the owner; it is deliberately not bundled with the app (see user-profiles/README.txt).
profile-format: 1
id: owner-override-pineapple-unit-sideload
marketing-name: Owner unit reporting product pineapple with Recovery Sideload (believed OnePlus Nord 4 CPH2661)
model: CPH2661
fastboot-product: pineapple
verification: verified
evidence: Product string read by the owner from the connected unit in Fastboot (bootloader unlocked, 2 slots). Not independently documented; differs from documented Nord 4 codename avalon. Owner accepts the risk for both Fastboot and Recovery ADB Sideload.
flash-allowlist: super, boot, boot_a, boot_b, init_boot, init_boot_a, init_boot_b, vendor_boot, vendor_boot_a, vendor_boot_b, dtbo, dtbo_a, dtbo_b, recovery, recovery_a, recovery_b, vbmeta, vbmeta_a, vbmeta_b, vbmeta_system, vbmeta_system_a, vbmeta_system_b, vbmeta_vendor, vbmeta_vendor_a, vbmeta_vendor_b
erase-allowlist:
critical-partitions-permitted:
allow-unlock: false
allow-slot-change: false
allow-chunked-download: true
allow-sideload: true
sideload-devices: pineapple, avalon, OP5D5BL1, OP5E93L1
notes: Owner override with allow-sideload enabled. Model identity unconfirmed. Verify against a test device before claiming real-device support.
