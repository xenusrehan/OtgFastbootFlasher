package com.example.otgfastbootflasher.core.operations

import com.example.otgfastbootflasher.core.fastboot.FastbootClient
import com.example.otgfastbootflasher.core.firmware.Hex
import com.example.otgfastbootflasher.core.firmware.Sha256
import java.util.UUID

enum class RebootTarget { NORMAL, BOOTLOADER, FASTBOOTD, RECOVERY, SIDELOAD }

sealed class OperationStep {
    /** True for anything that writes to, erases or changes the security state of the device. */
    abstract val isDestructive: Boolean

    /** Canonical, unambiguous text. It is shown to the user and hashed into the plan hash. */
    abstract fun canonical(): String

    data class Flash(val partition: String, val imageName: String, val imageSize: Long, val imageSha256: String) : OperationStep() {
        override val isDestructive get() = true
        override fun canonical() = "flash|$partition|$imageName|$imageSize|$imageSha256"
    }

    data class Erase(val partition: String) : OperationStep() {
        override val isDestructive get() = true
        override fun canonical() = "erase|$partition"
    }

    data object Unlock : OperationStep() {
        override val isDestructive get() = true
        override fun canonical() = "unlock"
    }

    data class SetActiveSlot(val slot: String) : OperationStep() {
        override val isDestructive get() = true
        override fun canonical() = "set-active|$slot"
    }

    data class Reboot(val target: RebootTarget) : OperationStep() {
        override val isDestructive get() = false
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

    private fun validate(): List<String> {
        val out = ArrayList<String>()
        if (steps.isEmpty()) out += "The plan has no steps"
        if (steps.size > MAX_STEPS) out += "The plan has more than $MAX_STEPS steps"
        val destructive = steps.filter { it.isDestructive }
        val categories = destructive.map { it::class }.toSet()
        if (categories.size > 1) {
            out += "A plan may contain only one kind of destructive action (found: ${categories.joinToString { it.simpleName ?: "?" }}); create separate plans so each is confirmed and verified on its own"
        }
        if (steps.count { it is OperationStep.Unlock } > 1) out += "A plan may unlock only once"
        if (steps.count { it is OperationStep.SetActiveSlot } > 1) out += "A plan may change the active slot only once"
        val reboots = steps.withIndex().filter { it.value is OperationStep.Reboot }
        if (reboots.size > 1) out += "A plan may contain at most one reboot"
        if (reboots.isNotEmpty() && reboots.first().index != steps.lastIndex) out += "A reboot must be the last step because the device must be re-verified afterwards"
        val flashes = steps.filterIsInstance<OperationStep.Flash>()
        flashes.groupBy { it.partition }.filter { it.value.size > 1 }.keys.forEach { out += "Partition '$it' is flashed more than once" }
        val erases = steps.filterIsInstance<OperationStep.Erase>()
        erases.groupBy { it.partition }.filter { it.value.size > 1 }.keys.forEach { out += "Partition '$it' is erased more than once" }
        flashes.forEach {
            if (!FastbootClient.isValidPartitionName(it.partition)) out += "Invalid partition name in flash step"
            if (it.imageSize <= 0) out += "Flash of '${it.partition}' has no image size"
            if (!Hex.isSha256(it.imageSha256)) out += "Flash of '${it.partition}' has no valid image hash"
        }
        erases.forEach {
            if (!FastbootClient.isValidPartitionName(it.partition)) out += "Invalid partition name in erase step"
            if (it.partition.lowercase() in GENERIC_ERASE_NAMES) out += "Generic erase-all is not supported"
        }
        flashes.forEach { if (it.partition.lowercase() in GENERIC_ERASE_NAMES) out += "'${it.partition}' is not a real partition name" }
        return out
    }

    /** Human-readable lines, e.g. for the confirmation dialog. */
    fun describe(): List<String> = steps.mapIndexed { i, s ->
        "${i + 1}. " + when (s) {
            is OperationStep.Flash -> "FLASH ${s.imageName} (${s.imageSize} bytes, sha256 ${s.imageSha256.take(12)}…) -> partition '${s.partition}'"
            is OperationStep.Erase -> "ERASE partition '${s.partition}'"
            OperationStep.Unlock -> "UNLOCK BOOTLOADER (may erase all user data)"
            is OperationStep.SetActiveSlot -> "SET ACTIVE SLOT to '${s.slot}'"
            is OperationStep.Reboot -> "Reboot (${s.target.name.lowercase()})"
        }
    }

    companion object {
        const val MAX_STEPS = 64
        private val GENERIC_ERASE_NAMES = setOf("all", "*")

        fun create(steps: List<OperationStep>, profileId: String?, packageLabel: String?): OperationPlan =
            OperationPlan(UUID.randomUUID().toString(), steps.toList(), profileId, packageLabel)
    }
}
