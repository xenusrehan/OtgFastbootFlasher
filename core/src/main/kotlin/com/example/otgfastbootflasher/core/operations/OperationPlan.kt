package com.example.otgfastbootflasher.core.operations

import com.example.otgfastbootflasher.core.fastboot.FastbootClient
import com.example.otgfastbootflasher.core.firmware.Hex
import com.example.otgfastbootflasher.core.firmware.Sha256
import com.example.otgfastbootflasher.core.firmware.VbmetaPatcher
import java.util.UUID

enum class RebootTarget { NORMAL, BOOTLOADER, FASTBOOTD, RECOVERY, SIDELOAD }

/**
 * High-level destructive category. A single [OperationPlan] may contain at most one category so that unlocking,
 * erasing, slot switching, and partition flashing/reshaping are never mixed into one confirmation.
 */
enum class DestructiveCategory { FLASH, ERASE, UNLOCK, SLOT }

sealed class OperationStep {
    /** True for anything that writes to, erases, reshapes, or changes the security state of the device. */
    abstract val isDestructive: Boolean

    abstract val destructiveCategory: DestructiveCategory?

    /** Canonical, unambiguous text. It is shown to the user and hashed into the plan hash. */
    abstract fun canonical(): String

    data class Flash(
        val partition: String,
        val imageName: String,
        val imageSize: Long,
        val imageSha256: String,
        val disableVerity: Boolean = false,
        val disableVerification: Boolean = false,
    ) : OperationStep() {
        override val isDestructive get() = true
        override val destructiveCategory get() = DestructiveCategory.FLASH
        override fun canonical(): String {
            val base = "flash|$partition|$imageName|$imageSize|$imageSha256"
            val flags = VbmetaPatcher.formatFlags(disableVerity, disableVerification)
            return if (flags.isEmpty()) base else "$base|$flags"
        }
    }

    data class DeleteLogicalPartition(val partition: String) : OperationStep() {
        override val isDestructive get() = true
        override val destructiveCategory get() = DestructiveCategory.FLASH
        override fun canonical() = "delete-logical|$partition"
    }

    data class CreateLogicalPartition(val partition: String, val sizeBytes: Long) : OperationStep() {
        override val isDestructive get() = true
        override val destructiveCategory get() = DestructiveCategory.FLASH
        override fun canonical() = "create-logical|$partition|$sizeBytes"
    }

    data class ResizeLogicalPartition(val partition: String, val sizeBytes: Long) : OperationStep() {
        override val isDestructive get() = true
        override val destructiveCategory get() = DestructiveCategory.FLASH
        override fun canonical() = "resize-logical|$partition|$sizeBytes"
    }

    data class Erase(val partition: String) : OperationStep() {
        override val isDestructive get() = true
        override val destructiveCategory get() = DestructiveCategory.ERASE
        override fun canonical() = "erase|$partition"
    }

    data object Unlock : OperationStep() {
        override val isDestructive get() = true
        override val destructiveCategory get() = DestructiveCategory.UNLOCK
        override fun canonical() = "unlock"
    }

    data class SetActiveSlot(val slot: String) : OperationStep() {
        override val isDestructive get() = true
        override val destructiveCategory get() = DestructiveCategory.SLOT
        override fun canonical() = "set-active|$slot"
    }

    data class Reboot(val target: RebootTarget) : OperationStep() {
        override val isDestructive get() = false
        override val destructiveCategory: DestructiveCategory? get() = null
        override fun canonical() = "reboot|${target.name.lowercase()}"
    }
}

/**
 * An ordered list of steps the user reviews and confirms as a whole. Confirmation is bound to [hash]: change any
 * step and the confirmation no longer matches.
 *
 * A plan is deliberately limited (see [problems]) so that no single plan can unlock, erase, flash and switch slots in
 * one go: each kind of destructive action needs its own plan, its own confirmation and its own identity check.
 */
class OperationPlan private constructor(
    val id: String,
    val steps: List<OperationStep>,
    val profileId: String?,
    val packageLabel: String?,
) {
    val hash: String = Sha256.hex(
        buildString {
            append("profile=").append(profileId).append('\n')
            append("package=").append(packageLabel).append('\n')
            steps.forEach { append(it.canonical()).append('\n') }
        }.toByteArray(Charsets.UTF_8),
    )

    /** Structural problems. A plan with any problem cannot be executed. */
    val problems: List<String> = validate()

    val isExecutable: Boolean get() = problems.isEmpty()

    /** All partitions modified by flash or logical-partition steps in this plan. */
    val touchedFlashPartitions: Set<String>
        get() = steps.mapNotNull { step ->
            when (step) {
                is OperationStep.Flash -> step.partition
                is OperationStep.DeleteLogicalPartition -> step.partition
                is OperationStep.CreateLogicalPartition -> step.partition
                is OperationStep.ResizeLogicalPartition -> step.partition
                else -> null
            }
        }.toSet()

    private fun validate(): List<String> {
        val out = ArrayList<String>()
        if (steps.isEmpty()) out += "The plan has no steps"
        if (steps.size > MAX_STEPS) out += "The plan has more than $MAX_STEPS steps"
        val destructive = steps.filter { it.isDestructive }
        val categories = destructive.mapNotNull { it.destructiveCategory }.toSet()
        if (categories.size > 1) {
            out += "A plan may contain only one kind of destructive action (found: ${categories.joinToString { it.name.lowercase() }}); create separate plans so each is confirmed and verified on its own"
        }
        if (steps.count { it is OperationStep.Unlock } > 1) out += "A plan may unlock only once"
        if (steps.count { it is OperationStep.SetActiveSlot } > 1) out += "A plan may change the active slot only once"
        val reboots = steps.withIndex().filter { it.value is OperationStep.Reboot }
        if (reboots.size > 1) out += "A plan may contain at most one reboot"
        if (reboots.isNotEmpty() && reboots.first().index != steps.lastIndex) out += "A reboot must be the last step because the device must be re-verified afterwards"
        val flashes = steps.filterIsInstance<OperationStep.Flash>()
        flashes.groupBy { it.partition }.filter { it.value.size > 1 }.keys.forEach { out += "Partition '$it' is flashed more than once" }
        val deletes = steps.filterIsInstance<OperationStep.DeleteLogicalPartition>()
        deletes.groupBy { it.partition }.filter { it.value.size > 1 }.keys.forEach { out += "Logical partition '$it' is deleted more than once" }
        val creates = steps.filterIsInstance<OperationStep.CreateLogicalPartition>()
        creates.groupBy { it.partition }.filter { it.value.size > 1 }.keys.forEach { out += "Logical partition '$it' is created more than once" }
        val resizes = steps.filterIsInstance<OperationStep.ResizeLogicalPartition>()
        resizes.groupBy { it.partition }.filter { it.value.size > 1 }.keys.forEach { out += "Logical partition '$it' is resized more than once" }
        val erases = steps.filterIsInstance<OperationStep.Erase>()
        erases.groupBy { it.partition }.filter { it.value.size > 1 }.keys.forEach { out += "Partition '$it' is erased more than once" }
        flashes.forEach {
            if (!FastbootClient.isValidPartitionName(it.partition)) out += "Invalid partition name in flash step"
            if (it.imageSize <= 0) out += "Flash of '${it.partition}' has no image size"
            if (!Hex.isSha256(it.imageSha256)) out += "Flash of '${it.partition}' has no valid image hash"
            if (it.partition.lowercase() in GENERIC_ERASE_NAMES) out += "'${it.partition}' is not a real partition name"
            if ((it.disableVerity || it.disableVerification) && !VbmetaPatcher.isVbmetaPartition(it.partition)) {
                out += "AVB disable-verity/disable-verification flags are only valid on vbmeta* partitions (not '${it.partition}')"
            }
        }
        deletes.forEach {
            if (!FastbootClient.isValidPartitionName(it.partition) || it.partition.lowercase() in GENERIC_ERASE_NAMES) {
                out += "Invalid partition name '${it.partition}' in delete-logical step"
            }
        }
        creates.forEach {
            if (!FastbootClient.isValidPartitionName(it.partition) || it.partition.lowercase() in GENERIC_ERASE_NAMES) {
                out += "Invalid partition name '${it.partition}' in create-logical step"
            }
            if (it.sizeBytes <= 0) out += "Create logical partition '${it.partition}' must have a positive size"
        }
        resizes.forEach {
            if (!FastbootClient.isValidPartitionName(it.partition) || it.partition.lowercase() in GENERIC_ERASE_NAMES) {
                out += "Invalid partition name '${it.partition}' in resize-logical step"
            }
            if (it.sizeBytes <= 0) out += "Resize logical partition '${it.partition}' must have a positive size"
        }
        // Check logical partition step ordering: delete must precede create/resize/flash, and create/resize must precede flash.
        val deleteIndex = steps.withIndex().filter { it.value is OperationStep.DeleteLogicalPartition }
            .associate { (it.value as OperationStep.DeleteLogicalPartition).partition to it.index }
        val createIndex = steps.withIndex().filter { it.value is OperationStep.CreateLogicalPartition }
            .associate { (it.value as OperationStep.CreateLogicalPartition).partition to it.index }
        val resizeIndex = steps.withIndex().filter { it.value is OperationStep.ResizeLogicalPartition }
            .associate { (it.value as OperationStep.ResizeLogicalPartition).partition to it.index }
        val flashIndex = steps.withIndex().filter { it.value is OperationStep.Flash }
            .associate { (it.value as OperationStep.Flash).partition to it.index }
        deleteIndex.forEach { (part, dIdx) ->
            createIndex[part]?.let { cIdx -> if (dIdx > cIdx) out += "Logical partition '$part' cannot be deleted after it is created" }
            flashIndex[part]?.let { fIdx -> if (dIdx > fIdx) out += "Logical partition '$part' cannot be deleted after it is flashed" }
        }
        createIndex.forEach { (part, cIdx) ->
            flashIndex[part]?.let { fIdx -> if (cIdx > fIdx) out += "Logical partition '$part' must be created before it is flashed" }
        }
        resizeIndex.forEach { (part, rIdx) ->
            flashIndex[part]?.let { fIdx -> if (rIdx > fIdx) out += "Logical partition '$part' must be resized before it is flashed" }
        }
        erases.forEach {
            if (!FastbootClient.isValidPartitionName(it.partition)) out += "Invalid partition name in erase step"
            if (it.partition.lowercase() in GENERIC_ERASE_NAMES) out += "Generic erase-all is not supported"
        }
        return out
    }

    /** Human-readable lines, e.g. for the confirmation dialog. */
    fun describe(): List<String> = steps.mapIndexed { i, s ->
        "${i + 1}. " + when (s) {
            is OperationStep.Flash -> {
                val flags = VbmetaPatcher.formatFlags(s.disableVerity, s.disableVerification)
                val suffix = if (flags.isEmpty()) "" else " [$flags]"
                "FLASH ${s.imageName} (${s.imageSize} bytes, sha256 ${s.imageSha256.take(12)}…) -> partition '${s.partition}'$suffix"
            }
            is OperationStep.DeleteLogicalPartition -> "DELETE LOGICAL PARTITION '${s.partition}' (if present in super)"
            is OperationStep.CreateLogicalPartition -> "CREATE LOGICAL PARTITION '${s.partition}' (${s.sizeBytes} bytes in super)"
            is OperationStep.ResizeLogicalPartition -> "RESIZE LOGICAL PARTITION '${s.partition}' to ${s.sizeBytes} bytes"
            is OperationStep.Erase -> "ERASE partition '${s.partition}'"
            OperationStep.Unlock -> "UNLOCK BOOTLOADER (may erase all user data)"
            is OperationStep.SetActiveSlot -> "SET ACTIVE SLOT to '${s.slot}'"
            is OperationStep.Reboot -> "Reboot (${s.target.name.lowercase()})"
        }
    }

    companion object {
        const val MAX_STEPS = 128
        private val GENERIC_ERASE_NAMES = setOf("all", "*")

        fun create(steps: List<OperationStep>, profileId: String?, packageLabel: String?): OperationPlan =
            OperationPlan(UUID.randomUUID().toString(), steps.toList(), profileId, packageLabel)
    }
}
