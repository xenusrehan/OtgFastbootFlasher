package com.example.otgfastbootflasher.core.operations

import com.example.otgfastbootflasher.core.device.DeviceProfile
import com.example.otgfastbootflasher.core.device.PartitionClasses
import com.example.otgfastbootflasher.core.firmware.FirmwareImage
import com.example.otgfastbootflasher.core.firmware.FirmwarePackage

enum class RestorePhase {
    /** Phase 1: Flash physical boot/AVB/recovery images to the active slot and reboot into userspace FastbootD. */
    BOOTLOADER_PHYSICAL,
    /** Phase 2: In userspace FastbootD, delete & recreate logical partitions in `super` for the active slot and flash them. */
    FASTBOOTD_LOGICAL,
}

data class RestoreItem(
    val basePartition: String,
    val targetPartition: String,
    val image: FirmwareImage,
    val phase: RestorePhase,
)

data class SkippedRestoreImage(
    val imageName: String,
    val basePartition: String,
    val reason: String,
)

data class RestorePlanBundle(
    val activeSlot: String?,
    val bootItems: List<RestoreItem>,
    val logicalItems: List<RestoreItem>,
    val skippedImages: List<SkippedRestoreImage>,
    val blockingProblems: List<String>,
    val phase1Plan: OperationPlan,
    val phase2Plan: OperationPlan,
) {
    val isReady: Boolean get() = blockingProblems.isEmpty() && (bootItems.isNotEmpty() || logicalItems.isNotEmpty())
}

/**
 * Builds deterministic, single-slot, two-phase stock ROM restore plans from a loaded [FirmwarePackage] (such as an
 * indexed `payload.bin` from an official OxygenOS OTA ZIP).
 *
 * Design rules:
 * 1. **Automatic active-slot selection (`a` or `b`)**: Every target partition is automatically bound to whichever slot
 *    the phone reports in `current-slot` (`a` or `b`, normalized across `"a"`, `"_a"`, `"b"`, `"_b"`). The active slot
 *    is never changed and the inactive slot is never modified.
 * 2. **Firmware/critical partitions off by default**: Low-level bootloader, modem, and calibration images (`abl`,
 *    `xbl`, `tz`, `modem`, etc.) are automatically skipped and never extracted to disk.
 * 3. **Two phases separated by a FastbootD transition**:
 *    - **Phase 1 ([RestorePhase.BOOTLOADER_PHYSICAL])**: Flashes physical boot, AVB, and recovery images (`vbmeta*`,
 *      `dtbo`, `boot`, `init_boot`, `vendor_boot`, `recovery`) to the active slot and ends with
 *      `Reboot(RebootTarget.FASTBOOTD)` so the phone boots into the stock ramdisk's `fastbootd`.
 *    - **Phase 2 ([RestorePhase.FASTBOOTD_LOGICAL])**: Runs in userspace `FastbootD`. First deletes all target-slot
 *      logical partitions in the batch (freeing any oversized custom-ROM extents in `super`), then creates each
 *      target-slot logical partition at its exact new byte size, and then flashes each logical partition image.
 */
object RestorePlanner {

    fun build(
        pkg: FirmwarePackage,
        profile: DeviceProfile?,
        currentSlot: String?,
        rebootAfterPhase2: Boolean = false,
        phase2RebootTarget: RebootTarget = RebootTarget.RECOVERY,
    ): RestorePlanBundle {
        val problems = ArrayList<String>()
        if (profile == null) {
            problems += "No verified device profile is selected"
        } else if (!profile.isVerified) {
            problems += "Selected profile '${profile.id}' is not verified"
        }
        if (pkg.hasBlockingProblems) {
            problems += pkg.problems.filter { it.blocking }.map { it.message }
        }
        val cleanSlot = PartitionClasses.normalizeSlot(currentSlot)
        if (cleanSlot == null) {
            problems += "Active slot ('current-slot') must be 'a' or 'b' to build a single-slot restore plan (device reported: '${currentSlot ?: "none"}')"
        }

        val bootCandidates = ArrayList<RestoreItem>()
        val logicalCandidates = ArrayList<RestoreItem>()
        val skipped = ArrayList<SkippedRestoreImage>()

        val declaredLogicalBases = pkg.logicalPartitions.map { PartitionClasses.base(it) }.toSet()

        for (img in pkg.images) {
            val rawBase = img.declaredPartition ?: img.suggestedPartition ?: img.name.removeSuffix(".img").removeSuffix(".IMG")
            val base = PartitionClasses.base(rawBase)
            val isLogical = base in declaredLogicalBases || PartitionClasses.isLogical(base)
            val isBootPhysical = !isLogical && PartitionClasses.isBootloaderPhysical(base)

            if (PartitionClasses.isCritical(base)) {
                skipped += SkippedRestoreImage(
                    imageName = img.name,
                    basePartition = base,
                    reason = "Critical bootloader/modem/firmware partition (off by default for anti-rollback and safety)",
                )
                continue
            }

            if (!isLogical && !isBootPhysical) {
                skipped += SkippedRestoreImage(
                    imageName = img.name,
                    basePartition = base,
                    reason = "Vendor firmware/auxiliary partition not part of the boot or super logical restore set",
                )
                continue
            }

            val slottedTarget = if (cleanSlot != null) {
                PartitionClasses.withSlot(base, cleanSlot)
            } else {
                base
            }

            if (profile != null && slottedTarget !in profile.flashAllowlist) {
                skipped += SkippedRestoreImage(
                    imageName = img.name,
                    basePartition = base,
                    reason = "Target partition '$slottedTarget' is not on profile '${profile.id}' flash allowlist",
                )
                continue
            }

            val phase = if (isLogical) RestorePhase.FASTBOOTD_LOGICAL else RestorePhase.BOOTLOADER_PHYSICAL
            val item = RestoreItem(basePartition = base, targetPartition = slottedTarget, image = img, phase = phase)
            if (isLogical) logicalCandidates += item else bootCandidates += item
        }

        val orderMap = PartitionClasses.BOOTLOADER_PHYSICAL_ORDER.withIndex().associate { it.value to it.index }
        val sortedBoot = bootCandidates.sortedWith(
            compareBy<RestoreItem> { orderMap[it.basePartition] ?: Int.MAX_VALUE }.thenBy { it.basePartition },
        )
        val sortedLogical = logicalCandidates.sortedWith(
            compareBy<RestoreItem> { logicalSortRank(it.basePartition) }.thenBy { it.basePartition },
        )

        if (sortedBoot.isEmpty() && sortedLogical.isEmpty()) {
            problems += "The loaded package contains no allowlisted boot or logical partitions for this profile"
        }

        val phase1Steps = ArrayList<OperationStep>()
        sortedBoot.forEach { item ->
            phase1Steps += OperationStep.Flash(
                partition = item.targetPartition,
                imageName = item.image.name,
                imageSize = item.image.size,
                imageSha256 = item.image.sha256.orEmpty(),
            )
        }
        if (phase1Steps.isNotEmpty()) {
            phase1Steps += OperationStep.Reboot(RebootTarget.FASTBOOTD)
        }

        val phase2Steps = ArrayList<OperationStep>()
        sortedLogical.forEach { item ->
            phase2Steps += OperationStep.DeleteLogicalPartition(item.targetPartition)
        }
        sortedLogical.forEach { item ->
            phase2Steps += OperationStep.CreateLogicalPartition(item.targetPartition, item.image.size)
        }
        sortedLogical.forEach { item ->
            phase2Steps += OperationStep.Flash(
                partition = item.targetPartition,
                imageName = item.image.name,
                imageSize = item.image.size,
                imageSha256 = item.image.sha256.orEmpty(),
            )
        }
        if (rebootAfterPhase2 && phase2Steps.isNotEmpty()) {
            phase2Steps += OperationStep.Reboot(phase2RebootTarget)
        }

        val phase1Plan = OperationPlan.create(phase1Steps, profile?.id, pkg.label)
        val phase2Plan = OperationPlan.create(phase2Steps, profile?.id, pkg.label)

        return RestorePlanBundle(
            activeSlot = cleanSlot,
            bootItems = sortedBoot,
            logicalItems = sortedLogical,
            skippedImages = skipped,
            blockingProblems = problems,
            phase1Plan = phase1Plan,
            phase2Plan = phase2Plan,
        )
    }

    private fun logicalSortRank(base: String): Int = when (base) {
        "system" -> 0
        "system_ext" -> 1
        "system_dlkm" -> 2
        "product" -> 3
        "vendor" -> 4
        "vendor_dlkm" -> 5
        "odm" -> 6
        "odm_dlkm" -> 7
        else -> 10
    }
}
