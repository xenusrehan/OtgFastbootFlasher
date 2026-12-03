package com.example.otgfastbootflasher.core.operations

import com.example.otgfastbootflasher.core.device.DeviceProfile
import com.example.otgfastbootflasher.core.device.PartitionClasses
import com.example.otgfastbootflasher.core.firmware.FirmwareImage
import com.example.otgfastbootflasher.core.firmware.FirmwarePackage

data class PortRomPlanBundle(
    val plan: OperationPlan,
    val scriptName: String?,
    val targetSlot: String?,
    val requestsWipe: Boolean,
    val hasRootVariantChoice: Boolean,
    val selectedInitBootImage: String?,
    val blockingProblems: List<String>,
    val skippedNotes: List<String>,
) {
    val isReady: Boolean get() = blockingProblems.isEmpty() && plan.isExecutable
}

/**
 * Builds a single-category Bootloader-mode FLASH [OperationPlan] for monolithic `super.img` Port ROMs (such as
 * ColorOS ports packaged with `super.img`, `vbmeta*.img`, `init_boot*.img`, and an optional `.bat`/`.sh` script).
 *
 * `OperationPlan` intentionally allows only one destructive category per plan, so slot switching ([targetSlot])
 * and data wipe ([requestsWipe]) are surfaced separately to be confirmed and executed as their own steps.
 */
object PortRomPlanner {

    fun isPortRomPackage(pkg: FirmwarePackage): Boolean {
        val hasSuper = pkg.images.any { it.name.equals("super.img", ignoreCase = true) }
        if (hasSuper) return true
        return pickPrimaryScript(pkg) != null
    }

    fun hasRootVariantChoice(pkg: FirmwarePackage): Boolean {
        val names = pkg.images.map { it.name.lowercase() }.toSet()
        return "init_boot.img" in names && "init_boot_stock.img" in names
    }

    fun pickPrimaryScript(pkg: FirmwarePackage): ParsedFlashScript? {
        val candidates = pkg.scripts.entries
            .sortedWith(compareBy<Map.Entry<String, String>>({ !it.key.lowercase().endsWith(".bat") }, { it.key.lowercase() }))
        for ((name, text) in candidates) {
            val parsed = FastbootScriptParser.parse(name, text)
            if (parsed.actions.any { it is ScriptAction.Flash }) return parsed
        }
        return null
    }

    fun build(
        pkg: FirmwarePackage,
        profile: DeviceProfile?,
        currentSlot: String?,
        useRootedInitBoot: Boolean = false,
        rebootAfter: Boolean = false,
    ): PortRomPlanBundle {
        val problems = ArrayList<String>()
        val skipped = ArrayList<String>()
        if (profile == null) {
            problems += "No verified device profile is selected"
        } else if (!profile.isVerified) {
            problems += "Selected profile '${profile.id}' is not verified"
        }
        if (pkg.hasBlockingProblems) {
            problems += pkg.problems.filter { it.blocking }.map { it.message }
        }

        val hasChoice = hasRootVariantChoice(pkg)
        val chosenInitBoot = when {
            hasChoice && useRootedInitBoot -> pkg.images.firstOrNull { it.name.equals("init_boot.img", ignoreCase = true) }?.name
            hasChoice -> pkg.images.firstOrNull { it.name.equals("init_boot_stock.img", ignoreCase = true) }?.name
            else -> pkg.images.firstOrNull { it.name.equals("init_boot.img", ignoreCase = true) }?.name
                ?: pkg.images.firstOrNull { it.name.equals("init_boot_stock.img", ignoreCase = true) }?.name
        }

        val script = pickPrimaryScript(pkg)
        val steps = ArrayList<OperationStep>()
        val flashedPartitions = HashSet<String>()
        var targetSlot: String? = null
        var requestsWipe = false

        if (script != null) {
            skipped += script.skippedNotes
            for (action in script.actions) {
                when (action) {
                    is ScriptAction.SetActiveSlot -> {
                        if (targetSlot == null) targetSlot = action.slot
                    }
                    is ScriptAction.Flash -> {
                        if (action.slotAll) {
                            skipped += "Blocked unsafe '--slot=all' flash for '${action.partition}' (overwriting both slots removes fallback)"
                            continue
                        }
                        val part = action.partition
                        if (PartitionClasses.isCritical(part) && (profile == null || part !in profile.criticalPermitted)) {
                            skipped += "Skipped critical boot-chain/calibration partition '$part' from script"
                            continue
                        }
                        if (profile != null && part !in profile.flashAllowlist) {
                            skipped += "Skipped '$part' (not on profile '${profile.id}' flash allowlist)"
                            continue
                        }
                        val img = resolveScriptImage(pkg, part, action.imageToken, chosenInitBoot)
                        if (img == null) {
                            problems += "Script references '${action.imageToken}' for '$part', but that image is missing from the package"
                            continue
                        }
                        if (flashedPartitions.add(part)) {
                            steps += OperationStep.Flash(part, img.name, img.size, img.sha256.orEmpty())
                        }
                    }
                    is ScriptAction.Erase -> {
                        if (PartitionClasses.isUserData(action.partition) || action.partition.equals("metadata", ignoreCase = true)) {
                            requestsWipe = true
                        } else {
                            skipped += "Erase '${action.partition}' is run separately (not mixed into a flash plan)"
                        }
                    }
                    ScriptAction.WipeUserdata -> requestsWipe = true
                    is ScriptAction.Reboot -> Unit
                }
            }
        } else {
            val slot = PartitionClasses.normalizeSlot(currentSlot) ?: "a"
            targetSlot = slot
            requestsWipe = true
            val orderedBases = listOf("vbmeta", "vbmeta_system", "vbmeta_vendor", "super", "dtbo", "boot", "init_boot", "vendor_boot", "recovery")
            for (base in orderedBases) {
                val img: FirmwareImage? = if (base == "init_boot" && chosenInitBoot != null) {
                    pkg.image(chosenInitBoot)
                } else {
                    pkg.images.firstOrNull { it.name.equals("$base.img", ignoreCase = true) }
                }
                if (img == null) continue
                val target = if (base == "super") "super" else PartitionClasses.withSlot(base, slot)
                if (profile != null && target !in profile.flashAllowlist) {
                    skipped += "Skipped '$target' (not on profile '${profile.id}' flash allowlist)"
                    continue
                }
                if (flashedPartitions.add(target)) {
                    steps += OperationStep.Flash(target, img.name, img.size, img.sha256.orEmpty())
                }
            }
        }

        if (rebootAfter && steps.isNotEmpty()) {
            steps += OperationStep.Reboot(RebootTarget.NORMAL)
        }

        if (steps.none { it is OperationStep.Flash }) {
            problems += "No flashable Port ROM images (such as super.img / vbmeta*.img / init_boot*.img) were found in this package"
        }

        val plan = OperationPlan.create(steps, profile?.id, pkg.label)
        if (!plan.isExecutable) problems += plan.problems

        return PortRomPlanBundle(
            plan = plan,
            scriptName = script?.scriptName,
            targetSlot = targetSlot,
            requestsWipe = requestsWipe,
            hasRootVariantChoice = hasChoice,
            selectedInitBootImage = chosenInitBoot,
            blockingProblems = problems.distinct(),
            skippedNotes = skipped.distinct(),
        )
    }

    private fun resolveScriptImage(
        pkg: FirmwarePackage,
        partition: String,
        token: String,
        chosenInitBoot: String?,
    ): FirmwareImage? {
        if (token.isBlank()) return null
        if (token.contains('%') || token.startsWith('$')) {
            // Only map a script variable to the chosen init_boot variant when flashing init_boot*.
            if (PartitionClasses.base(partition) == "init_boot") {
                return chosenInitBoot?.let { pkg.image(it) }
            }
            return null
        }
        return pkg.images.firstOrNull { it.name.equals(token, ignoreCase = true) }
    }
}
