package com.example.otgfastbootflasher.core.safety

import com.example.otgfastbootflasher.core.device.DeviceMode
import com.example.otgfastbootflasher.core.device.DeviceProfile
import com.example.otgfastbootflasher.core.device.DeviceSnapshot

sealed class IdentityVerdict {
    class Verified(val identity: VerifiedIdentity) : IdentityVerdict()
    data class NotVerified(val violations: List<Violation>) : IdentityVerdict()
}

/**
 * Decides whether a device reading counts as a verified identity for a profile.
 *
 * "Connected" is never "verified": verification needs a consistent reading, a known Fastboot mode, a reported
 * product, a VERIFIED profile, and an exact match of product (and variant, if the profile constrains it).
 * There is no alias table: a product value seen on one unit is never treated as another codename. It is accepted only if a
 * verified profile lists that exact value.
 */
object IdentityVerifier {
    fun verify(snapshot: DeviceSnapshot, profile: DeviceProfile?): IdentityVerdict {
        val violations = checkIdentity(profile, snapshot)
        return if (violations.isEmpty() && profile != null) {
            IdentityVerdict.Verified(VerifiedIdentity(snapshot, profile))
        } else {
            IdentityVerdict.NotVerified(violations)
        }
    }

    /** Shared by [verify] and [SafetyPolicy]. Returns every reason the reading does not match the profile. */
    internal fun checkIdentity(profile: DeviceProfile?, live: DeviceSnapshot): List<Violation> {
        val out = ArrayList<Violation>()
        if (!live.consistent) {
            out += Violation(ViolationCode.IDENTITY_INCONSISTENT, "Device identity is contradictory: ${live.inconsistencyReason ?: "inconsistent answers"}")
        }
        when (live.mode) {
            DeviceMode.FASTBOOT_BOOTLOADER, DeviceMode.FASTBOOTD -> Unit
            DeviceMode.ADB -> out += Violation(ViolationCode.MODE_NOT_ALLOWED, "Device is in ADB mode; flashing, erasing and unlocking need Fastboot mode")
            DeviceMode.UNKNOWN -> out += Violation(ViolationCode.MODE_NOT_ALLOWED, "The device did not say whether it is in bootloader or FastbootD mode (is-userspace unavailable)")
        }
        val product = live.product
        if (product == null) {
            out += Violation(ViolationCode.IDENTITY_UNAVAILABLE, "The device did not report its product identifier")
        }
        if (profile == null) {
            out += Violation(ViolationCode.NO_PROFILE, "No device profile is selected; destructive actions are disabled")
            return out
        }
        if (!profile.isVerified) {
            out += Violation(
                ViolationCode.PROFILE_UNVERIFIED,
                "Profile '${profile.id}' has not been independently verified; destructive actions stay disabled",
            )
        }
        if (product != null && product !in profile.fastbootProducts) {
            out += Violation(
                ViolationCode.PRODUCT_MISMATCH,
                "Device reports product '$product' but profile '${profile.id}' expects ${profile.fastbootProducts.sorted().joinToString(" or ") { "'$it'" }}",
                expected = profile.fastbootProducts.sorted().joinToString(","),
                detected = product,
            )
        }
        if (profile.fastbootVariants.isNotEmpty() && live.variant !in profile.fastbootVariants) {
            out += Violation(
                ViolationCode.VARIANT_MISMATCH,
                "Device variant '${live.variant ?: "(none)"}' is not one of ${profile.fastbootVariants.sorted().joinToString { "'$it'" }}",
                expected = profile.fastbootVariants.sorted().joinToString(","),
                detected = live.variant,
            )
        }
        return out
    }
}
