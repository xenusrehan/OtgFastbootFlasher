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
    /**
     * Phase 3 (optional): back in the bootloader's own fastboot, flash the firmware images (radio, DSP...) that the device
     * profile explicitly permits, to the active slot only.
     */
    BOOTLOADER_FIRMWARE,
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
    /** Firmware images the profile permits flashing in phase 3 (empty unless the profile lists them). */
    val firmwareItems: List<RestoreItem> = emptyList(),
    /** Phase 3 plan; has no steps when [firmwareItems] is empty. */
    val phase3Plan: OperationPlan = OperationPlan.create(emptyList(), null, null),
    /** Leftover Virtual A/B snapshot partitions of the active slot that phase 2 deletes first to free space in `super`. */
    val snapshotDeletes: List<String> = emptyList(),
    /** Null when the phone gave no FastbootD partition information, so the fit could not be checked. */
    val superSpace: SuperSpaceReport? = null,
    /**
     * Expected OPLUS factory partitions (e.g. `my_company_a`, `my_preload_a`) that are missing or <= 4096 bytes
     * in `super` and absent from the selected OTA package. Surface as a warning so users know to flash genuine
     * factory images before relocking (never zero-filled placeholders).
     */
    val missingOplusPartitions: List<String> = emptyList(),
) {
    val isReady: Boolean get() = blockingProblems.isEmpty() && (bootItems.isNotEmpty() || logicalItems.isNotEmpty() || firmwareItems.isNotEmpty())
}

/**
 * Builds deterministic, single-slot, two-phase stock ROM restore plans from a loaded [FirmwarePackage] (such as an
 * indexed `payload.bin` from an official OxygenOS OTA ZIP).
 *
 * Design rules:
 * 1. **Automatic active-slot selection (`a` or `b`)**: Every target partition is automatically bound to whichever slot
 *    the phone reports in `current-slot` (`a` or `b`, normalized across `"a"`, `"_a"`, `"b"`, `"_b"`). The active slot
 *    is never changed and the inactive slot is never modified.
 * 2. **Firmware/critical partitions off unless the profile permits them**: Low-level bootloader, modem, and calibration
 *    images (`abl`, `xbl`, `tz`, `modem`, etc.) are skipped and never extracted to disk, unless the device profile lists
 *    the exact slotted partition on its flash allowlist (and, for critical ones, in `critical-partitions-permitted`).
 *    Permitted ones go into the optional phase 3.
 * 3. **Two phases separated by a FastbootD transition**:
 *    - **Phase 1 ([RestorePhase.BOOTLOADER_PHYSICAL])**: Flashes physical boot, AVB, and recovery images (`vbmeta*`,
 *      `dtbo`, `boot`, `init_boot`, `vendor_boot`, `recovery`) to the active slot and ends with
 *      `Reboot(RebootTarget.FASTBOOTD)` so the phone boots into the stock ramdisk's `fastbootd`.
 *    - **Phase 3 ([RestorePhase.BOOTLOADER_FIRMWARE])**: optional, in the bootloader's own fastboot, flashes the firmware
 *      images the profile permits (never anything else) to the active slot.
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
        /** `getvar all` output of the phone in FastbootD. Without it no space check or snapshot clean-up is planned. */
        deviceVars: Map<String, String> = emptyMap(),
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
        val firmwareCandidates = ArrayList<RestoreItem>()
        val skipped = ArrayList<SkippedRestoreImage>()

        val declaredLogicalBases = pkg.logicalPartitions.map { PartitionClasses.base(it) }.toSet()

        for (img in pkg.images) {
            val rawBase = img.declaredPartition ?: img.suggestedPartition ?: img.name.removeSuffix(".img").removeSuffix(".IMG")
            val base = PartitionClasses.base(rawBase)
            val isLogical = base in declaredLogicalBases || PartitionClasses.isLogical(base)
            val isBootPhysical = !isLogical && PartitionClasses.isBootloaderPhysical(base)
            val slottedTarget = if (cleanSlot != null) PartitionClasses.withSlot(base, cleanSlot) else base

            if (!isLogical && !isBootPhysical) {
                // Firmware (boot chain, radio, calibration, DSP...). Only what the profile lists by exact slotted name is ever used.
                val critical = PartitionClasses.isCritical(base)
                val permitted = profile != null && slottedTarget in profile.flashAllowlist &&
                    (!critical || slottedTarget in profile.criticalPermitted)
                if (!permitted) {
                    skipped += SkippedRestoreImage(
                        imageName = img.name,
                        basePartition = base,
                        reason = if (critical) {
                            "Critical bootloader/modem/firmware partition: the profile does not permit flashing '$slottedTarget'"
                        } else {
                            "Vendor firmware/auxiliary partition not permitted by the profile for '$slottedTarget'"
                        },
                    )
                } else {
                    firmwareCandidates += RestoreItem(basePartition = base, targetPartition = slottedTarget, image = img, phase = RestorePhase.BOOTLOADER_FIRMWARE)
                }
                continue
            }

            if (PartitionClasses.isCritical(base)) {
                skipped += SkippedRestoreImage(
                    imageName = img.name,
                    basePartition = base,
                    reason = "Critical bootloader/modem/firmware partition (off by default for anti-rollback and safety)",
                )
                continue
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

        val sortedFirmware = firmwareCandidates.sortedWith(compareBy<RestoreItem> { if (it.basePartition == "modem") 0 else 1 }.thenBy { it.basePartition })

        if (sortedBoot.isEmpty() && sortedLogical.isEmpty() && sortedFirmware.isEmpty()) {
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

        // Leftover Virtual A/B snapshots (`system_a-cow`...) occupy `super` and are not part of the new system. Delete the
        // active slot's own first: if the phone refuses, nothing real has been touched yet.
        val existingLogical = SuperSpace.existingLogical(deviceVars)
        val snapshotDeletes: List<String> = if (cleanSlot != null && sortedLogical.isNotEmpty()) {
            existingLogical.keys
                .filter { PartitionClasses.isSnapshotCow(it) && PartitionClasses.cowStem(it).endsWith("_$cleanSlot") }
                .sorted()
        } else {
            emptyList()
        }
        val updateStatus = deviceVars["snapshot-update-status"]?.trim()
        if (sortedLogical.isNotEmpty() && updateStatus != null && !updateStatus.equals("none", ignoreCase = true)) {
            problems += "The phone reports snapshot-update-status '$updateStatus' (expected 'none'): an Android update is pending or merging. " +
                "Let it finish or cancel it (fastboot snapshot-update cancel) before restoring, or the logical partitions cannot be rewritten safely"
        }
        val isOplusRestore = sortedLogical.any { it.basePartition.startsWith("my_") }
        val missingOplus = if (isOplusRestore) {
            findMissingOplusPartitions(
                deviceVars = deviceVars,
                currentSlot = cleanSlot,
                profile = profile,
                flashedTargets = sortedLogical.map { it.targetPartition }.toSet(),
            )
        } else {
            emptyList()
        }

        var superSpace: SuperSpaceReport? = null
        if (sortedLogical.isNotEmpty()) {
            superSpace = SuperSpace.evaluate(
                vars = deviceVars,
                removing = snapshotDeletes.toSet() + sortedLogical.map { it.targetPartition },
                creating = sortedLogical.associate { it.targetPartition to it.image.size },
            )
            superSpace?.takeIf { !it.fits }?.let { r ->
                problems += "Not enough room in 'super': after this plan's deletes ${SuperSpace.gib(r.freeBytes)} are free, the new partitions need " +
                    "${SuperSpace.gib(r.neededBytes)} plus ${SuperSpace.gib(r.reserveBytes)} reserved for metadata, so it is short by " +
                    "${SuperSpace.gib(r.shortByBytes)}. Still occupying space: ${r.retainedNames.joinToString().ifEmpty { "(nothing)" }}. " +
                    "Nothing was deleted; the restore is blocked rather than leaving the phone without a system partition"
            }
        }

        val phase2Steps = ArrayList<OperationStep>()
        snapshotDeletes.forEach { phase2Steps += OperationStep.DeleteLogicalPartition(it) }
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

        val phase3Steps = ArrayList<OperationStep>()
        sortedFirmware.forEach { item ->
            phase3Steps += OperationStep.Flash(
                partition = item.targetPartition,
                imageName = item.image.name,
                imageSize = item.image.size,
                imageSha256 = item.image.sha256.orEmpty(),
            )
        }

        val phase1Plan = OperationPlan.create(phase1Steps, profile?.id, pkg.label)
        val phase2Plan = OperationPlan.create(phase2Steps, profile?.id, pkg.label)
        val phase3Plan = OperationPlan.create(phase3Steps, profile?.id, pkg.label)

        return RestorePlanBundle(
            activeSlot = cleanSlot,
            bootItems = sortedBoot,
            logicalItems = sortedLogical,
            skippedImages = skipped,
            blockingProblems = problems,
            phase1Plan = phase1Plan,
            phase2Plan = phase2Plan,
            firmwareItems = sortedFirmware,
            phase3Plan = phase3Plan,
            snapshotDeletes = snapshotDeletes,
            superSpace = superSpace,
            missingOplusPartitions = missingOplus,
        )
    }

    /**
     * The final "factory reset" plan: erase `userdata` and `metadata` (the user's data and the keys that unlock it), then
     * optionally reboot. Needs its own confirmation, a backup confirmation, and the profile must list both partitions on
     * its erase allowlist and in `critical-partitions-permitted`; otherwise the safety policy refuses each step.
     */
    fun buildDataWipe(profile: DeviceProfile?, rebootAfter: RebootTarget? = null): OperationPlan {
        val steps = ArrayList<OperationStep>()
        steps += OperationStep.Erase("userdata")
        steps += OperationStep.Erase("metadata")
        if (rebootAfter != null) steps += OperationStep.Reboot(rebootAfter)
        return OperationPlan.create(steps, profile?.id, null)
    }

    /**
     * Checks FastbootD logical partition vars for missing or placeholder-sized (<= 4096 B) OPLUS factory
     * partitions (`my_company`, `my_preload`) on [currentSlot]. Returns empty when no logical partition info
     * is present (e.g. Bootloader mode).
     */
    fun findMissingOplusPartitions(
        deviceVars: Map<String, String>,
        currentSlot: String?,
        profile: DeviceProfile?,
        flashedTargets: Set<String> = emptySet(),
    ): List<String> {
        val cleanSlot = currentSlot?.trim()?.lowercase()?.removePrefix("_")?.takeIf { it == "a" || it == "b" }
            ?: return emptyList()
        if (profile == null) return emptyList()
        val existingLogical = SuperSpace.existingLogical(deviceVars)
        if (existingLogical.isEmpty()) return emptyList()
        val missing = ArrayList<String>()
        for (base in OPLUS_EXPECTED_FACTORY_BASES) {
            val target = PartitionClasses.withSlot(base, cleanSlot)
            if (target !in profile.flashAllowlist || target in flashedTargets) continue
            val currentSize = existingLogical[target]
            if (currentSize == null || currentSize <= PLACEHOLDER_MAX_BYTES) {
                missing += target
            }
        }
        return missing
    }

    private val OPLUS_EXPECTED_FACTORY_BASES = listOf("my_company", "my_preload")
    private const val PLACEHOLDER_MAX_BYTES = 4096L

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
