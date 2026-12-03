package com.example.otgfastbootflasher.core.safety

import com.example.otgfastbootflasher.core.adb.AdbConnectionState
import com.example.otgfastbootflasher.core.adb.RecoverySnapshot
import com.example.otgfastbootflasher.core.device.DeviceProfile
import com.example.otgfastbootflasher.core.firmware.ChecksumState
import com.example.otgfastbootflasher.core.firmware.Hex
import com.example.otgfastbootflasher.core.firmware.RecoveryCompatibilitySource
import com.example.otgfastbootflasher.core.firmware.RecoveryPackage
import com.example.otgfastbootflasher.core.firmware.RecoveryPackageFormat
import com.example.otgfastbootflasher.core.firmware.Sha256
import java.util.UUID

/**
 * Immutable plan for a single Recovery / ADB Sideload operation.
 *
 * User confirmation is bound to [hash], which commits to the profile, package label, byte size, full ZIP SHA-256,
 * and declared target devices.
 */
class SideloadPlan private constructor(
    val id: String,
    val profileId: String?,
    val packageLabel: String,
    val zipSize: Long,
    val zipSha256: String,
    val packageFormat: RecoveryPackageFormat,
    val declaredDevices: Set<String>,
) {
    val hash: String = Sha256.hex(
        buildString {
            append("sideload-plan-v1\n")
            append("profile=").append(profileId).append('\n')
            append("package=").append(packageLabel).append('\n')
            append("size=").append(zipSize).append('\n')
            append("sha256=").append(zipSha256.lowercase()).append('\n')
            append("format=").append(packageFormat.name).append('\n')
            append("devices=").append(declaredDevices.sorted().joinToString(",")).append('\n')
        }.toByteArray(Charsets.UTF_8),
    )

    val problems: List<String> = validate()
    val isExecutable: Boolean get() = problems.isEmpty()

    private fun validate(): List<String> {
        val out = ArrayList<String>()
        if (packageLabel.isBlank()) out += "No ROM ZIP package is selected"
        if (zipSize <= 0L) out += "ROM ZIP size must be greater than zero"
        if (!Hex.isSha256(zipSha256)) out += "ROM ZIP does not have a valid SHA-256 digest"
        if (packageFormat != RecoveryPackageFormat.AB_PAYLOAD_OTA && packageFormat != RecoveryPackageFormat.UPDATER_SCRIPT_ROM) {
            out += "Selected file is not a recovery-flashable ROM ZIP (detected format: ${packageFormat.name.lowercase()})"
        }
        return out
    }

    fun describe(): List<String> = listOf(
        "SIDELOAD recovery ROM '$packageLabel' ($zipSize bytes, sha256 ${zipSha256.take(12)}…) [${packageFormat.name}]",
        "Declared package target(s): ${declaredDevices.sorted().joinToString(", ").ifEmpty { "(none declared in package metadata)" }}",
    )

    companion object {
        fun fromPackage(pkg: RecoveryPackage, profileId: String?): SideloadPlan =
            SideloadPlan(
                id = UUID.randomUUID().toString(),
                profileId = profileId,
                packageLabel = pkg.label,
                zipSize = pkg.size,
                zipSha256 = pkg.sha256.orEmpty(),
                packageFormat = pkg.format,
                declaredDevices = pkg.compatibility.declaredDevices,
            )

        fun create(
            profileId: String?,
            packageLabel: String,
            zipSize: Long,
            zipSha256: String,
            packageFormat: RecoveryPackageFormat,
            declaredDevices: Set<String>,
        ): SideloadPlan = SideloadPlan(
            id = UUID.randomUUID().toString(),
            profileId = profileId,
            packageLabel = packageLabel,
            zipSize = zipSize,
            zipSha256 = zipSha256,
            packageFormat = packageFormat,
            declaredDevices = declaredDevices.toSet(),
        )
    }
}

/** Explicit user confirmations for a sideload operation. Necessary, never sufficient to override safety checks. */
data class SideloadApprovals(
    val confirmedPlanHash: String? = null,
    val confirmedTargetDevice: String? = null,
    val manualPackageTargetConfirmed: Boolean = false,
)

data class SideloadSafetyConfig(
    /** When true (default), a matching user-supplied reference SHA-256 is required before sideloading. */
    val requireTrustedChecksum: Boolean = true,
    /**
     * When true (default), the ROM ZIP itself must contain compatibility metadata (`META-INF/com/android/metadata`,
     * `updater-script`, `otg-manifest.txt`, or `android-info.txt`) that explicitly declares the connected target device.
     */
    val requireDeclaredPackageDevice: Boolean = true,
)

data class SideloadSafetyContext(
    val plan: SideloadPlan,
    val profile: DeviceProfile?,
    val verified: VerifiedRecoveryIdentity?,
    val pkg: RecoveryPackage?,
    val checksum: ChecksumState,
    val approvals: SideloadApprovals,
)

data class SideloadLiveState(
    val snapshot: RecoverySnapshot?,
    val currentSessionId: Long,
    val connected: Boolean,
)

/**
 * The gatekeeper for Recovery / ADB Sideload operations.
 *
 * Prevents the sideload action from proceeding when:
 * - the device is not connected or not in `sideload` recovery state,
 * - the device identity or session has changed since verification,
 * - the profile is missing, unverified, or does not permit sideloading,
 * - the package is missing, corrupt, modified since planning, or has the wrong package type (e.g. a Fastboot `.img` archive),
 * - the device target or package compatibility evidence (`pre-device` / `updater-script` / incremental `pre-build`) is
 *   insufficient or mismatched, or
 * - the reference checksum mismatches or is missing when required.
 */
class SideloadSafetyPolicy private constructor(val config: SideloadSafetyConfig) {

    fun evaluate(ctx: SideloadSafetyContext, live: SideloadLiveState): SafetyDecision {
        val v = ArrayList<Violation>()
        if (!live.connected) {
            v += Violation(ViolationCode.NOT_CONNECTED, "The device is not connected")
            return SafetyDecision.Refused(v)
        }

        // ---- 1. Plan & approval checks
        if (!ctx.plan.isExecutable) {
            v += Violation(ViolationCode.INVALID_PLAN, "The sideload plan is invalid: ${ctx.plan.problems.joinToString("; ")}")
        }
        if (ctx.approvals.confirmedPlanHash == null || ctx.approvals.confirmedPlanHash != ctx.plan.hash) {
            v += Violation(ViolationCode.NO_PLAN_APPROVAL, "The exact sideload plan being executed has not been confirmed by the user")
        }

        // ---- 2. Verified recovery identity & session continuity
        val verified = ctx.verified
        val snap = live.snapshot
        if (verified == null) {
            v += Violation(ViolationCode.IDENTITY_UNVERIFIED, "The connected recovery device has not been verified")
        } else if (verified.snapshot.sessionId != live.currentSessionId) {
            v += Violation(
                ViolationCode.SESSION_CHANGED,
                "The device disconnected, reconnected, or switched modes since verification; verify its recovery state again",
            )
        }
        if (snap == null) {
            v += Violation(ViolationCode.IDENTITY_UNAVAILABLE, "The device recovery state could not be read just before sideloading")
            return SafetyDecision.Refused(v)
        }
        if (snap.sessionId != live.currentSessionId) {
            v += Violation(ViolationCode.SESSION_CHANGED, "The recovery reading belongs to an earlier USB session")
        }
        if (verified != null && !snap.identityMatches(verified.snapshot)) {
            v += Violation(
                ViolationCode.IDENTITY_CHANGED,
                "The device state or identity changed since verification (was ${verified.snapshot.state.name.lowercase()} '${verified.targetDevice}', now ${snap.state.name.lowercase()} '${snap.effectiveTargetDevice ?: "?"}')",
                expected = verified.targetDevice,
                detected = snap.effectiveTargetDevice,
            )
        }
        if (snap.state != AdbConnectionState.SIDELOAD) {
            v += Violation(
                ViolationCode.RECOVERY_STATE_INVALID,
                "The device is in '${snap.state.name.lowercase()}' state, not 'sideload' state; start 'Apply update from ADB' in recovery first",
                expected = "sideload",
                detected = snap.state.name.lowercase(),
            )
        }

        v += IdentityVerifier.checkRecoveryIdentity(ctx.profile, snap)

        // ---- 3. Package type, integrity & compatibility evidence
        val pkg = ctx.pkg
        if (pkg == null) {
            v += Violation(ViolationCode.PACKAGE_MISSING, "No recovery ROM ZIP is loaded")
            return SafetyDecision.Refused(v.distinct())
        }
        if (pkg.hasBlockingProblems) {
            v += Violation(
                ViolationCode.PACKAGE_PROBLEMS,
                "The selected ROM ZIP has blocking problems: ${pkg.problems.filter { it.blocking }.joinToString("; ") { it.message }}",
            )
        }
        when (pkg.format) {
            RecoveryPackageFormat.AB_PAYLOAD_OTA, RecoveryPackageFormat.UPDATER_SCRIPT_ROM -> Unit
            RecoveryPackageFormat.FASTBOOT_IMAGE_ARCHIVE ->
                v += Violation(
                    ViolationCode.INVALID_PACKAGE_TYPE,
                    "Package '${pkg.label}' is a Fastboot partition image archive (.img), not a recovery-flashable ROM ZIP",
                    expected = "AB_PAYLOAD_OTA or UPDATER_SCRIPT_ROM",
                    detected = pkg.format.name,
                )
            RecoveryPackageFormat.UNRECOGNIZED_ARCHIVE ->
                v += Violation(
                    ViolationCode.INVALID_PACKAGE_TYPE,
                    "Package '${pkg.label}' is not a recognised recovery-flashable ROM ZIP",
                    expected = "AB_PAYLOAD_OTA or UPDATER_SCRIPT_ROM",
                    detected = pkg.format.name,
                )
        }
        if (pkg.sha256 == null || !Hex.isSha256(pkg.sha256) || pkg.size <= 0L) {
            v += Violation(ViolationCode.IMAGE_CORRUPT, "ROM ZIP '${pkg.label}' has no verified SHA-256 digest")
        } else if (!pkg.sha256.equals(ctx.plan.zipSha256, ignoreCase = true) || pkg.size != ctx.plan.zipSize) {
            v += Violation(ViolationCode.IMAGE_CHANGED, "ROM ZIP '${pkg.label}' differs from the file in the confirmed sideload plan")
        }

        val targetDevice = snap.effectiveTargetDevice
        val compat = pkg.compatibility
        val acceptedByProfile = ctx.profile?.takeIf { it.isVerified && it.allowSideload }?.acceptedSideloadDevices.orEmpty()
        val deviceMatchesPackage = targetDevice != null && (
            targetDevice in compat.declaredDevices ||
                (targetDevice in acceptedByProfile && compat.declaredDevices.any { it in acceptedByProfile })
            )

        // If the package declares target devices, the connected device (or its verified profile's sideload-devices) MUST match.
        if (compat.declaredDevices.isNotEmpty() && targetDevice != null && !deviceMatchesPackage) {
            v += Violation(
                ViolationCode.FIRMWARE_INCOMPATIBLE,
                "ROM ZIP declares target device(s) ${compat.declaredDevices.sorted().joinToString(" or ") { "'$it'" }} (${compat.source.name.lowercase()}), but the connected device is '$targetDevice'",
                expected = compat.declaredDevices.sorted().joinToString(","),
                detected = targetDevice,
            )
        }

        // Check sufficiency of compatibility evidence in the package.
        if (compat.source == RecoveryCompatibilitySource.NONE || compat.declaredDevices.isEmpty()) {
            if (config.requireDeclaredPackageDevice) {
                v += Violation(
                    ViolationCode.INSUFFICIENT_COMPATIBILITY_EVIDENCE,
                    "ROM ZIP '${pkg.label}' does not declare a target device in META-INF/com/android/metadata or updater-script; compatibility evidence is insufficient to sideload safely",
                    expected = targetDevice,
                    detected = "(undeclared)",
                )
            } else if (!ctx.approvals.manualPackageTargetConfirmed) {
                v += Violation(
                    ViolationCode.MANUAL_CONFIRMATION_REQUIRED,
                    "ROM ZIP '${pkg.label}' has no device declaration; explicit manual target confirmation is required",
                )
            }
        }

        // Check incremental OTA preconditions (`pre-build`).
        if (compat.isIncrementalOta) {
            val requiredPreBuild = compat.preBuild
            val liveFingerprint = snap.fingerprint
            if (requiredPreBuild != null && liveFingerprint != null && requiredPreBuild != liveFingerprint) {
                v += Violation(
                    ViolationCode.FIRMWARE_VERSION_MISMATCH,
                    "Incremental OTA requires base build '$requiredPreBuild' but the connected device reports '$liveFingerprint'",
                    expected = requiredPreBuild,
                    detected = liveFingerprint,
                )
            } else if (requiredPreBuild == null || liveFingerprint == null) {
                v += Violation(
                    ViolationCode.INSUFFICIENT_COMPATIBILITY_EVIDENCE,
                    "Package is an incremental OTA with base-build preconditions (${compat.preBuild ?: compat.preBuildIncremental ?: "unknown"}) that cannot be verified in sideload mode",
                )
            }
        }

        if (compat.unverifiableRequirements.isNotEmpty() && !compat.isIncrementalOta && !ctx.approvals.manualPackageTargetConfirmed) {
            v += Violation(
                ViolationCode.INSUFFICIENT_COMPATIBILITY_EVIDENCE,
                "Package states requirements this app cannot verify automatically: ${compat.unverifiableRequirements.joinToString("; ")}",
            )
        }

        // User must always confirm the target device for this sideload run.
        if (targetDevice == null || ctx.approvals.confirmedTargetDevice != targetDevice) {
            v += Violation(
                ViolationCode.MANUAL_CONFIRMATION_REQUIRED,
                "You must confirm that the recovery sideload target is '${targetDevice ?: "?"}'",
                expected = targetDevice,
                detected = ctx.approvals.confirmedTargetDevice,
            )
        }

        // ---- 4. Reference checksum
        when {
            ctx.checksum == ChecksumState.MISMATCH ->
                v += Violation(
                    ViolationCode.CHECKSUM_MISMATCH,
                    "The ROM ZIP does not match the reference SHA-256 you supplied; sideloading is blocked",
                )
            config.requireTrustedChecksum && ctx.checksum != ChecksumState.MATCHED ->
                v += Violation(
                    ViolationCode.CHECKSUM_REQUIRED,
                    "A matching reference SHA-256 checksum is required before sideloading",
                )
        }

        return if (v.isEmpty()) SafetyDecision.Allowed else SafetyDecision.Refused(v.distinct())
    }

    companion object {
        fun standard(config: SideloadSafetyConfig = SideloadSafetyConfig()): SideloadSafetyPolicy =
            SideloadSafetyPolicy(config)
    }
}
