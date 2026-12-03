package com.example.otgfastbootflasher.core.safety

import com.example.otgfastbootflasher.core.device.DeviceMode
import com.example.otgfastbootflasher.core.device.DeviceProfile
import com.example.otgfastbootflasher.core.device.PartitionClasses
import com.example.otgfastbootflasher.core.fastboot.FastbootClient
import com.example.otgfastbootflasher.core.firmware.ChecksumState
import com.example.otgfastbootflasher.core.firmware.CompatibilitySource
import com.example.otgfastbootflasher.core.firmware.Integrity
import com.example.otgfastbootflasher.core.operations.OperationStep

/**
 * The single gatekeeper for destructive operations.
 *
 * [com.example.otgfastbootflasher.core.operations.OperationEngine] calls [evaluate] immediately before sending each
 * flash / logical-partition / erase / unlock / set-active command, using a device reading taken just beforehand. The
 * policy is a final class with a private constructor and no interface to implement, so UI code cannot substitute a
 * permissive one, and the destructive client methods are module-internal, so UI code cannot skip the engine.
 *
 * The policy only ever *adds* refusals: user confirmations in [Approvals] are necessary, never sufficient.
 */
class SafetyPolicy private constructor(val config: SafetyConfig) {

    fun evaluate(step: OperationStep, ctx: SafetyContext, live: LiveState): SafetyDecision {
        val v = ArrayList<Violation>()
        if (!live.connected) {
            v += Violation(ViolationCode.NOT_CONNECTED, "The device is not connected")
            return SafetyDecision.Refused(v)
        }
        if (!step.isDestructive) return SafetyDecision.Allowed

        // ---- plan-level checks
        if (!ctx.plan.isExecutable) {
            v += Violation(ViolationCode.INVALID_PLAN, "The plan is invalid: ${ctx.plan.problems.joinToString("; ")}")
        }
        if (ctx.approvals.confirmedPlanHash == null || ctx.approvals.confirmedPlanHash != ctx.plan.hash) {
            v += Violation(ViolationCode.NO_PLAN_APPROVAL, "The exact plan being executed has not been confirmed by the user")
        }

        // ---- identity: verified earlier, still the same device, same connection, re-read just now
        val verified = ctx.verified
        val snap = live.snapshot
        if (verified == null) {
            v += Violation(ViolationCode.IDENTITY_UNVERIFIED, "The device identity has not been verified")
        } else if (verified.snapshot.sessionId != live.currentSessionId) {
            v += Violation(ViolationCode.SESSION_CHANGED, "The device was reconnected or rebooted since it was verified; verify it again")
        }
        if (snap == null) {
            v += Violation(ViolationCode.IDENTITY_UNAVAILABLE, "The device identity could not be read just before this step")
            return SafetyDecision.Refused(v)
        }
        if (snap.sessionId != live.currentSessionId) {
            v += Violation(ViolationCode.SESSION_CHANGED, "The identity reading belongs to an earlier connection")
        }
        if (verified != null && !snap.identityMatches(verified.snapshot)) {
            v += Violation(
                ViolationCode.IDENTITY_CHANGED,
                "The device no longer matches what was verified (verified: ${describe(verified.snapshot.mode, verified.snapshot.product, verified.snapshot.variant)}; now: ${describe(snap.mode, snap.product, snap.variant)})",
                expected = verified.snapshot.product,
                detected = snap.product,
            )
        }
        v += IdentityVerifier.checkIdentity(ctx.profile, snap)

        val profile = ctx.profile
        if (profile != null) {
            when (step) {
                is OperationStep.Flash -> checkFlash(step, ctx, profile, snap, v)
                // A leftover Virtual A/B snapshot (`system_a-cow`) may be deleted when the partition it belongs to ("system_a") is
                // on the allowlist and logical. Only deletion is treated this way: nothing may be created or flashed as a -cow.
                is OperationStep.DeleteLogicalPartition -> checkLogicalOp(
                    step.partition, null, ctx, profile, snap, v,
                    policySubject = if (com.example.otgfastbootflasher.core.device.PartitionClasses.isSnapshotCow(step.partition)) {
                        com.example.otgfastbootflasher.core.device.PartitionClasses.cowStem(step.partition)
                    } else {
                        step.partition
                    },
                )
                is OperationStep.CreateLogicalPartition -> checkLogicalOp(step.partition, step.sizeBytes, ctx, profile, snap, v)
                is OperationStep.ResizeLogicalPartition -> checkLogicalOp(step.partition, step.sizeBytes, ctx, profile, snap, v)
                is OperationStep.Erase -> checkErase(step, ctx, profile, v)
                OperationStep.Unlock -> checkUnlock(ctx, profile, snap, v)
                is OperationStep.SetActiveSlot -> checkSlot(step, profile, snap, v)
                is OperationStep.Reboot -> Unit
            }
        }
        return if (v.isEmpty()) SafetyDecision.Allowed else SafetyDecision.Refused(v.distinct())
    }

    // ------------------------------------------------------------------ flash & logical partitions

    private fun isLogicalTarget(partition: String, ctx: SafetyContext): Boolean {
        val base = PartitionClasses.base(partition)
        val pkgLogical = ctx.pkg?.logicalPartitions?.map { PartitionClasses.base(it) }?.toSet() ?: emptySet()
        return PartitionClasses.isLogical(base) || base in pkgLogical
    }

    private fun checkLogicalOp(
        partition: String,
        sizeBytes: Long?,
        ctx: SafetyContext,
        profile: DeviceProfile,
        snap: com.example.otgfastbootflasher.core.device.DeviceSnapshot,
        v: MutableList<Violation>,
        policySubject: String = partition,
    ) {
        checkPartition(policySubject, profile.flashAllowlist, "flash", profile, v)
        if (!isLogicalTarget(policySubject, ctx)) {
            v += Violation(
                ViolationCode.PARTITION_NOT_ALLOWED,
                "Partition '$partition' is not a dynamic logical partition inside 'super'",
            )
        }
        if (snap.mode != DeviceMode.FASTBOOTD) {
            v += Violation(
                ViolationCode.MODE_NOT_ALLOWED,
                "Logical partition '$partition' can only be created, deleted, or resized in userspace FastbootD mode (device is in ${snap.mode})",
            )
        }
        if (sizeBytes != null && sizeBytes <= 0L) {
            v += Violation(ViolationCode.INVALID_PLAN, "Logical partition '$partition' size must be positive")
        }
        val a = ctx.approvals
        val product = snap.product
        val targetOk = a.manualTargetProduct != null && a.manualTargetProduct == product
        val partitionOk = partition in a.manualPartitions
        if (!targetOk || !partitionOk) {
            v += Violation(
                ViolationCode.MANUAL_CONFIRMATION_REQUIRED,
                "Confirm the target product ('${product ?: "?"}') and logical partition '$partition' manually",
                expected = product,
                detected = a.manualTargetProduct,
            )
        }
    }

    private fun checkFlash(
        step: OperationStep.Flash,
        ctx: SafetyContext,
        profile: DeviceProfile,
        snap: com.example.otgfastbootflasher.core.device.DeviceSnapshot,
        v: MutableList<Violation>,
    ) {
        checkPartition(step.partition, profile.flashAllowlist, "flash", profile, v)
        if (PartitionClasses.isFirmware(step.partition) && snap.mode != DeviceMode.FASTBOOT_BOOTLOADER) {
            v += Violation(
                ViolationCode.MODE_NOT_ALLOWED,
                "Firmware partition '${step.partition}' is only flashed from the bootloader's fastboot, not from ${snap.mode}",
            )
        }
        if (isLogicalTarget(step.partition, ctx) && snap.mode != DeviceMode.FASTBOOTD) {
            v += Violation(
                ViolationCode.MODE_NOT_ALLOWED,
                "Logical partition '${step.partition}' resides inside 'super' and can only be flashed in userspace FastbootD mode (device is in ${snap.mode})",
            )
        }

        val pkg = ctx.pkg
        if (pkg == null) {
            v += Violation(ViolationCode.PACKAGE_MISSING, "No firmware package is loaded for this flash")
            return
        }
        if (pkg.hasBlockingProblems) {
            v += Violation(ViolationCode.PACKAGE_PROBLEMS, "The firmware package has problems: ${pkg.problems.filter { it.blocking }.joinToString("; ") { it.message }}")
        }
        val image = pkg.image(step.imageName)
        if (image == null) {
            v += Violation(ViolationCode.PACKAGE_MISSING, "Image '${step.imageName}' is not in the loaded package")
            return
        }
        if (image.integrity != Integrity.INTACT || image.sha256 == null) {
            v += Violation(ViolationCode.IMAGE_CORRUPT, "Image '${image.name}' failed integrity checks or was not fully verified")
        } else if (image.sha256 != step.imageSha256 || image.size != step.imageSize) {
            v += Violation(ViolationCode.IMAGE_CHANGED, "Image '${image.name}' differs from the one in the confirmed plan")
        }
        val max = snap.maxDownloadSize
        if (max == null) {
            v += Violation(ViolationCode.IMAGE_TOO_LARGE, "The device did not report max-download-size, so the image size cannot be checked")
        } else if (step.imageSize > max && !profile.allowChunkedDownload) {
            v += Violation(
                ViolationCode.IMAGE_TOO_LARGE,
                "Image is ${step.imageSize} bytes but the device accepts at most $max per download, and profile '${profile.id}' does not allow sending it in pieces (allow-chunked-download)",
                expected = max.toString(), detected = step.imageSize.toString(),
            )
        }

        // ---- firmware compatibility
        val compat = pkg.compatibility
        val product = snap.product
        if (compat.declaredProducts.isNotEmpty() && product != null && product !in compat.declaredProducts) {
            v += Violation(
                ViolationCode.FIRMWARE_INCOMPATIBLE,
                "Package is for ${compat.declaredProducts.sorted().joinToString(" or ") { "'$it'" }} but the device reports '$product'",
                expected = compat.declaredProducts.sorted().joinToString(","), detected = product,
            )
        }
        compat.imagePartitions[step.imageName]?.let { declared ->
            if (declared != step.partition) {
                v += Violation(
                    ViolationCode.FIRMWARE_INCOMPATIBLE,
                    "Package declares '${step.imageName}' for partition '$declared', not '${step.partition}'",
                    expected = declared, detected = step.partition,
                )
            }
        }
        if (compat.bootloaderVersions.isNotEmpty() && snap.bootloaderVersion !in compat.bootloaderVersions) {
            v += Violation(
                ViolationCode.FIRMWARE_VERSION_MISMATCH,
                "Package requires bootloader version ${compat.bootloaderVersions.sorted().joinToString(" or ") { "'$it'" }} but the device reports '${snap.bootloaderVersion ?: "(none)"}'",
                expected = compat.bootloaderVersions.sorted().joinToString(","), detected = snap.bootloaderVersion,
            )
        }

        // ---- trust: a manifest counts only if the package matched a checksum the user obtained independently
        // A manifest that names no product tells us nothing about the target, so it can never replace manual confirmation.
        val trustedManifest = compat.source != CompatibilitySource.NONE &&
            compat.declaredProducts.isNotEmpty() &&
            compat.unverifiableRequirements.isEmpty() && ctx.checksum == ChecksumState.MATCHED
        if (!trustedManifest) {
            val a = ctx.approvals
            val targetOk = a.manualTargetProduct != null && a.manualTargetProduct == product
            val partitionOk = step.partition in a.manualPartitions
            if (!targetOk || !partitionOk) {
                v += Violation(
                    ViolationCode.MANUAL_CONFIRMATION_REQUIRED,
                    "This package has no trusted manifest; confirm the target product ('${product ?: "?"}') and partition '${step.partition}' manually",
                    expected = product, detected = a.manualTargetProduct,
                )
            }
        }

        // ---- checksum
        when {
            ctx.checksum == ChecksumState.MISMATCH ->
                v += Violation(ViolationCode.CHECKSUM_MISMATCH, "The package does not match the checksum you supplied; it may be corrupt or tampered with")
            config.requireTrustedChecksum && ctx.checksum != ChecksumState.MATCHED ->
                v += Violation(ViolationCode.CHECKSUM_REQUIRED, "A matching reference checksum is required before flashing (obtain it independently of the download)")
        }
    }

    // ------------------------------------------------------------------ erase / unlock / slot

    private fun checkErase(step: OperationStep.Erase, ctx: SafetyContext, profile: DeviceProfile, v: MutableList<Violation>) {
        checkPartition(step.partition, profile.eraseAllowlist, "erase", profile, v)
        if (step.partition !in ctx.approvals.eraseConfirmedPartitions) {
            v += Violation(ViolationCode.ERASE_NOT_CONFIRMED, "Erasing '${step.partition}' needs its own explicit confirmation")
        }
        if (PartitionClasses.isUserData(step.partition) && !ctx.approvals.dataWipeBackupConfirmed) {
            v += Violation(
                ViolationCode.DATA_WIPE_NOT_CONFIRMED,
                "Erasing '${step.partition}' deletes everything on the phone (apps, photos, accounts). Confirm that you have a backup first",
            )
        }
    }

    private fun checkUnlock(
        ctx: SafetyContext,
        profile: DeviceProfile,
        snap: com.example.otgfastbootflasher.core.device.DeviceSnapshot,
        v: MutableList<Violation>,
    ) {
        if (!profile.allowUnlock) {
            v += Violation(ViolationCode.UNLOCK_NOT_PERMITTED, "Profile '${profile.id}' does not permit bootloader unlocking")
        }
        if (snap.mode != DeviceMode.FASTBOOT_BOOTLOADER) {
            v += Violation(ViolationCode.MODE_NOT_ALLOWED, "Unlocking is only attempted from bootloader Fastboot mode")
        }
        if (!ctx.approvals.unlockBackupConfirmed) {
            v += Violation(ViolationCode.UNLOCK_NOT_CONFIRMED, "You must confirm that important data is backed up (unlocking may erase everything)")
        }
        if (ctx.approvals.unlockConfirmedForProduct == null || ctx.approvals.unlockConfirmedForProduct != snap.product) {
            v += Violation(ViolationCode.UNLOCK_NOT_CONFIRMED, "A separate unlock confirmation naming the exact device ('${snap.product ?: "?"}') is required")
        }
        when (snap.unlocked) {
            null -> v += Violation(ViolationCode.UNLOCK_STATE_AMBIGUOUS, "The device did not clearly report whether its bootloader is locked")
            true -> v += Violation(ViolationCode.ALREADY_UNLOCKED, "The bootloader is already unlocked")
            false -> Unit
        }
    }

    private fun checkSlot(
        step: OperationStep.SetActiveSlot,
        profile: DeviceProfile,
        snap: com.example.otgfastbootflasher.core.device.DeviceSnapshot,
        v: MutableList<Violation>,
    ) {
        if (!profile.allowSlotChange) {
            v += Violation(ViolationCode.SLOT_CHANGE_NOT_PERMITTED, "Profile '${profile.id}' does not permit changing the active slot")
        }
        val count = snap.slotCount
        val index = step.slot.singleOrNull()?.let { it - 'a' }
        if (count == null || count < 2 || index == null || index !in 0 until count) {
            v += Violation(ViolationCode.SLOT_INVALID, "Slot '${step.slot}' is not valid for this device (slot-count: ${count ?: "unknown"})")
        }
    }

    private fun checkPartition(partition: String, allowlist: Set<String>, verb: String, profile: DeviceProfile, v: MutableList<Violation>) {
        if (!FastbootClient.isValidPartitionName(partition) || partition.lowercase() in FORBIDDEN_NAMES) {
            v += Violation(ViolationCode.PARTITION_NOT_ALLOWED, "'$partition' is not an acceptable partition name")
            return
        }
        if (partition !in allowlist) {
            v += Violation(ViolationCode.PARTITION_NOT_ALLOWED, "Partition '$partition' is not on profile '${profile.id}' $verb allowlist")
        }
        if (PartitionClasses.isCritical(partition) && partition !in profile.criticalPermitted) {
            v += Violation(ViolationCode.PARTITION_CRITICAL, "Partition '$partition' is critical (boot chain, calibration or user data) and profile '${profile.id}' does not explicitly permit modifying it")
        }
    }

    private fun describe(mode: DeviceMode, product: String?, variant: String?) =
        "${mode.name.lowercase()}, product '${product ?: "?"}', variant '${variant ?: "?"}'"

    companion object {
        private val FORBIDDEN_NAMES = setOf("all", "*")

        fun standard(config: SafetyConfig = SafetyConfig()): SafetyPolicy = SafetyPolicy(config)
    }
}
