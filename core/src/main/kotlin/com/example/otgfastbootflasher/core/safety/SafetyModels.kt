package com.example.otgfastbootflasher.core.safety

import com.example.otgfastbootflasher.core.adb.RecoverySnapshot
import com.example.otgfastbootflasher.core.device.DeviceProfile
import com.example.otgfastbootflasher.core.device.DeviceSnapshot
import com.example.otgfastbootflasher.core.firmware.ChecksumState
import com.example.otgfastbootflasher.core.firmware.FirmwarePackage
import com.example.otgfastbootflasher.core.operations.OperationPlan

enum class ViolationCode {
    INVALID_PLAN, NO_PLAN_APPROVAL, NOT_CONNECTED, IDENTITY_UNVERIFIED, SESSION_CHANGED, IDENTITY_UNAVAILABLE,
    IDENTITY_INCONSISTENT, IDENTITY_CHANGED, MODE_NOT_ALLOWED, NO_PROFILE, PROFILE_UNVERIFIED, PRODUCT_MISMATCH,
    VARIANT_MISMATCH, PARTITION_NOT_ALLOWED, PARTITION_CRITICAL, PACKAGE_MISSING, PACKAGE_PROBLEMS, IMAGE_CORRUPT,
    IMAGE_CHANGED, IMAGE_TOO_LARGE, FIRMWARE_INCOMPATIBLE, FIRMWARE_VERSION_MISMATCH, MANUAL_CONFIRMATION_REQUIRED,
    CHECKSUM_MISMATCH, CHECKSUM_REQUIRED, UNLOCK_NOT_PERMITTED, UNLOCK_NOT_CONFIRMED, UNLOCK_STATE_AMBIGUOUS,
    ALREADY_UNLOCKED, ERASE_NOT_CONFIRMED, SLOT_CHANGE_NOT_PERMITTED, SLOT_INVALID,
    INVALID_PACKAGE_TYPE, INSUFFICIENT_COMPATIBILITY_EVIDENCE, SIDELOAD_NOT_PERMITTED, RECOVERY_STATE_INVALID,
    DATA_WIPE_NOT_CONFIRMED,
}

/** One reason a step was refused, with the exact values involved so the UI can show them. */
data class Violation(
    val code: ViolationCode,
    val message: String,
    val expected: String? = null,
    val detected: String? = null,
)

sealed class SafetyDecision {
    data object Allowed : SafetyDecision()
    data class Refused(val violations: List<Violation>) : SafetyDecision() {
        fun summary(): String = violations.joinToString("; ") { it.message }
        fun has(code: ViolationCode) = violations.any { it.code == code }
    }
}

/** Confirmations the user gave. They can only add requirements being met; they can never override the other checks. */
data class Approvals(
    /** Hash of the plan the user reviewed and confirmed. */
    val confirmedPlanHash: String? = null,
    /** Partitions the user separately confirmed erasing. */
    val eraseConfirmedPartitions: Set<String> = emptySet(),
    val unlockBackupConfirmed: Boolean = false,
    /** The exact Fastboot product shown to the user in the separate unlock confirmation. */
    val unlockConfirmedForProduct: String? = null,
    /** For packages without a trusted manifest: the target product the user confirmed manually... */
    val manualTargetProduct: String? = null,
    /** ...and the partitions the user confirmed manually. */
    val manualPartitions: Set<String> = emptySet(),
    /** The user confirmed that a backup exists before erasing user data (`userdata` / `metadata`). Last so positional use keeps working. */
    val dataWipeBackupConfirmed: Boolean = false,
)

/** A device reading that was matched against a verified profile. Produced only by [IdentityVerifier]. */
class VerifiedIdentity internal constructor(val snapshot: DeviceSnapshot, val profile: DeviceProfile)

/** A recovery/sideload reading that was matched against a verified profile. Produced only by [IdentityVerifier]. */
class VerifiedRecoveryIdentity internal constructor(
    val snapshot: RecoverySnapshot,
    val profile: DeviceProfile,
    val targetDevice: String,
)

sealed class RecoveryIdentityVerdict {
    class Verified(val identity: VerifiedRecoveryIdentity) : RecoveryIdentityVerdict()
    data class NotVerified(val violations: List<Violation>) : RecoveryIdentityVerdict()
}

data class SafetyConfig(
    /** When true (default) flashing needs a reference checksum the user supplied and that matched. A mismatch always blocks. */
    val requireTrustedChecksum: Boolean = true,
)

/** Everything the policy needs to judge a step besides the live device state. */
data class SafetyContext(
    val plan: OperationPlan,
    val profile: DeviceProfile?,
    val verified: VerifiedIdentity?,
    val pkg: FirmwarePackage?,
    val checksum: ChecksumState,
    val approvals: Approvals,
)

/** The device state right now, as read immediately before the step. */
data class LiveState(
    val snapshot: DeviceSnapshot?,
    val currentSessionId: Long,
    val connected: Boolean,
)
