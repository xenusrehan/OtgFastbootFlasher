package com.example.otgfastbootflasher.core.safety

import com.example.otgfastbootflasher.core.adb.AdbConnectionState
import com.example.otgfastbootflasher.core.adb.RecoverySnapshot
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

    /**
     * Verifies a connected device's recovery / ADB sideload reading against [profile].
     */
    fun verifyRecovery(snapshot: RecoverySnapshot, profile: DeviceProfile?): RecoveryIdentityVerdict {
        val violations = checkRecoveryIdentity(profile, snapshot)
        val target = snapshot.effectiveTargetDevice
        return if (violations.isEmpty() && profile != null && target != null) {
            RecoveryIdentityVerdict.Verified(VerifiedRecoveryIdentity(snapshot, profile, target))
        } else {
            RecoveryIdentityVerdict.NotVerified(violations)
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
            DeviceMode.RECOVERY, DeviceMode.SIDELOAD -> out += Violation(ViolationCode.MODE_NOT_ALLOWED, "Device is in recovery/sideload mode; Fastboot flashing, erasing and unlocking need Fastboot mode")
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
        // FastbootD may use a different product name than the bootloader; those extra names are accepted only there.
        val acceptedProducts = if (live.mode == DeviceMode.FASTBOOTD) profile.fastbootProducts + profile.fastbootdProducts else profile.fastbootProducts
        if (product != null && product !in acceptedProducts) {
            out += Violation(
                ViolationCode.PRODUCT_MISMATCH,
                "Device reports product '$product' but profile '${profile.id}' expects ${acceptedProducts.sorted().joinToString(" or ") { "'$it'" }}",
                expected = acceptedProducts.sorted().joinToString(","),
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

    /** Shared by [verifyRecovery] and [SideloadSafetyPolicy]. Returns every reason the recovery reading does not match [profile]. */
    internal fun checkRecoveryIdentity(profile: DeviceProfile?, live: RecoverySnapshot): List<Violation> {
        val out = ArrayList<Violation>()
        if (!live.consistent) {
            out += Violation(
                ViolationCode.IDENTITY_INCONSISTENT,
                "Recovery identity is contradictory: ${live.inconsistencyReason ?: "inconsistent answers"}",
            )
        }
        when (live.state) {
            AdbConnectionState.SIDELOAD -> Unit
            AdbConnectionState.RECOVERY, AdbConnectionState.RESCUE ->
                out += Violation(
                    ViolationCode.RECOVERY_STATE_INVALID,
                    "Device is in recovery ADB mode (${live.state.name.lowercase()}), not ADB Sideload mode. Start 'Apply update from ADB' on the phone first.",
                    expected = "sideload",
                    detected = live.state.name.lowercase(),
                )
            AdbConnectionState.DEVICE ->
                out += Violation(
                    ViolationCode.MODE_NOT_ALLOWED,
                    "Device is booted into normal Android OS (device::); reboot into Recovery and select 'Apply update from ADB' first.",
                    expected = "sideload",
                    detected = "device",
                )
            AdbConnectionState.UNKNOWN ->
                out += Violation(
                    ViolationCode.RECOVERY_STATE_INVALID,
                    "Device did not report a valid recovery sideload state in its ADB banner.",
                    expected = "sideload",
                    detected = "unknown",
                )
        }
        val target = live.effectiveTargetDevice
        if (target == null) {
            out += Violation(
                ViolationCode.IDENTITY_UNAVAILABLE,
                "Recovery did not report a device identifier (ro.product.device / ro.product.name) and no verified transition identity is available",
            )
        }
        if (profile == null) {
            out += Violation(ViolationCode.NO_PROFILE, "No device profile is selected; recovery sideload is disabled")
            return out
        }
        if (!profile.isVerified) {
            out += Violation(
                ViolationCode.PROFILE_UNVERIFIED,
                "Profile '${profile.id}' has not been independently verified; recovery sideload stays disabled",
            )
        }
        if (!profile.allowSideload) {
            out += Violation(
                ViolationCode.SIDELOAD_NOT_PERMITTED,
                "Profile '${profile.id}' does not permit recovery ADB sideload (allow-sideload: true is required)",
            )
        }
        val accepted = profile.acceptedSideloadDevices
        if (target != null && target !in accepted) {
            out += Violation(
                ViolationCode.PRODUCT_MISMATCH,
                "Recovery reports device '$target' but profile '${profile.id}' expects ${accepted.sorted().joinToString(" or ") { "'$it'" }}",
                expected = accepted.sorted().joinToString(","),
                detected = target,
            )
        }
        return out
    }
}
