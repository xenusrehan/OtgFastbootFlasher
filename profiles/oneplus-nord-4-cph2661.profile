# OnePlus Nord 4 (CPH2661).
#
# The Fastboot `product` value a Nord 4 reports is "pineapple" (observed on a unit and accepted by the project owner;
# "avalon" is the name the community uses for the phone and is NOT what Fastboot reports). The profile matches that
# exact value only.
#
# It is still marked unverified and allows no flashing, no erasing, no unlocking and no slot changes, because nothing
# here has been independently documented. To enable flashing, import a reviewed profile of your own (see
# docs/DEVICE_PROFILES.md). Read-only diagnostics work as they are.
profile-format: 1
id: oneplus-nord-4-cph2661
marketing-name: OnePlus Nord 4
model: CPH2661
fastboot-product: pineapple
verification: unverified
flash-allowlist:
erase-allowlist:
critical-partitions-permitted:
allow-unlock: false
allow-slot-change: false
notes: Fastboot product is pineapple; community name is avalon. Destructive actions disabled until a reviewed profile is imported.
