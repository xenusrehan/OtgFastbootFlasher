# OnePlus Nord 4 (CPH2661) - UNVERIFIED.
#
# Documentation gives the device codename as "avalon". A unit of this model was observed to report a different
# Fastboot product value. That discrepancy has NOT been resolved, so this profile deliberately:
#   - lists only the documented codename (no alias is added on the strength of one observation),
#   - is marked unverified, and
#   - allows no flashing, no erasing, no unlocking and no slot changes.
# Read-only diagnostics still work. See docs/DEVICE_PROFILES.md for how a profile becomes verified.
profile-format: 1
id: oneplus-nord-4-cph2661
marketing-name: OnePlus Nord 4
model: CPH2661
fastboot-product: avalon
verification: unverified
flash-allowlist:
erase-allowlist:
critical-partitions-permitted:
allow-unlock: false
allow-slot-change: false
notes: Identity unresolved - a different Fastboot product value has been observed on one unit. Destructive actions disabled until independently established.
