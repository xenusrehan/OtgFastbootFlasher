package com.example.otgfastbootflasher.core.operations

import com.example.otgfastbootflasher.core.device.DeviceProfile
import com.example.otgfastbootflasher.core.device.PartitionClasses
import com.example.otgfastbootflasher.core.firmware.FirmwareImage
import com.example.otgfastbootflasher.core.firmware.FirmwarePackage
import com.example.otgfastbootflasher.core.firmware.MtkFlashConfig
import com.example.otgfastbootflasher.core.firmware.MtkScatter
import com.example.otgfastbootflasher.core.firmware.MtkScatterParser
import com.example.otgfastbootflasher.core.firmware.VbmetaPatcher

data class PortRomPlanBundle(
    val plan: OperationPlan,
    val scriptName: String?,
    val targetSlot: String?,
    val requestsWipe: Boolean,
    val hasRootVariantChoice: Boolean,
    val selectedInitBootImage: String?,
    val blockingProblems: List<String>,
    val skippedNotes: List<String>,
    val scatterName: String? = null,
    val scatterProject: String? = null,
    val scatterPlatform: String? = null,
    val scatterStorage: String? = null,
    val hasSuperImage: Boolean = false,
    val hasVbmetaInPlan: Boolean = false,
    val optionalRecoveryZips: List<String> = emptyList(),
) {
    val isReady: Boolean get() = blockingProblems.isEmpty() && plan.isExecutable
}

/**
 * Builds a single-category Bootloader-mode FLASH [OperationPlan] for monolithic `super.img` Port ROMs and
 * MediaTek SP Flash Tool v6 scatter packages (`flash.xml` + `*scatter*.xml`), flashing safely over an unlocked
 * Fastboot bootloader.
 *
 * `OperationPlan` intentionally allows only one destructive category per plan, so slot switching ([targetSlot]),
 * data wipe ([requestsWipe]), and optional Recovery DFE sideloading are surfaced separately to be confirmed and
 * executed as their own steps.
 */
object PortRomPlanner {

    /**
     * MediaTek boot-chain, identity, calibration, and low-level firmware partitions that must NEVER be auto-flashed
     * from an MTK scatter file (especially readback/dump scatters where every partition has `is_download=true`).
     * `lk` is included here so it can only ever be flashed deliberately via the manual Flash tab.
     */
    private val MTK_SCATTER_NEVER_FLASH: Set<String> = setOf(
        "pgpt", "sgpt", "preloader", "preloader_raw", "efuse", "nvcfg", "nvdata", "nvram",
        "proinfo", "protect1", "protect2", "persist", "seccfg", "frp", "tee", "gz", "scp",
        "sspm", "mcupm", "dpm", "spmfw", "pi_img", "cam_vpu1", "cam_vpu2", "cam_vpu3",
        "md1img", "audio_dsp", "connsys_wifi", "connsys_bt", "connsys_gnss", "boot_para",
        "expdb", "otp", "sec1", "misc", "para", "lk", "userdata", "metadata",
    )

    private val SAFE_FLASH_ORDER: List<String> = listOf(
        "vbmeta", "vbmeta_system", "vbmeta_vendor", "dtbo", "boot", "init_boot", "vendor_boot", "recovery", "super",
    )

    fun isPortRomPackage(pkg: FirmwarePackage): Boolean {
        val hasSuper = pkg.images.any { it.name.equals("super.img", ignoreCase = true) }
        if (hasSuper) return true
        if (pickPrimaryScript(pkg) != null) return true
        return pickPrimaryScatter(pkg) != null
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

    fun pickFlashConfig(pkg: FirmwarePackage): MtkFlashConfig? {
        for ((name, text) in pkg.scatterFiles.entries.sortedBy { it.key.lowercase() }) {
            if (MtkScatterParser.isFlashXmlFileName(name)) {
                MtkScatterParser.parseFlashXml(name, text)?.let { return it }
            }
        }
        return null
    }

    fun pickPrimaryScatter(pkg: FirmwarePackage): MtkScatter? {
        val flashCfg = pickFlashConfig(pkg)
        val scatterEntries = pkg.scatterFiles.entries
            .filter { (name, _) -> MtkScatterParser.isScatterFileName(name) }
            .sortedWith(
                compareBy<Map.Entry<String, String>>(
                    { !(flashCfg?.scatterFileName != null && it.key.equals(flashCfg.scatterFileName, ignoreCase = true)) },
                    { it.key.lowercase() },
                ),
            )
        for ((name, text) in scatterEntries) {
            MtkScatterParser.parseScatterXml(name, text)?.let { return it }
        }
        return null
    }

    fun build(
        pkg: FirmwarePackage,
        profile: DeviceProfile?,
        currentSlot: String?,
        useRootedInitBoot: Boolean = false,
        rebootAfter: Boolean = false,
        superOnly: Boolean = false,
        disableAvbOnVbmeta: Boolean = false,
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

        val superImg = pkg.images.firstOrNull { it.name.equals("super.img", ignoreCase = true) }
        val hasChoice = hasRootVariantChoice(pkg)
        val chosenInitBoot = when {
            hasChoice && useRootedInitBoot -> pkg.images.firstOrNull { it.name.equals("init_boot.img", ignoreCase = true) }?.name
            hasChoice -> pkg.images.firstOrNull { it.name.equals("init_boot_stock.img", ignoreCase = true) }?.name
            else -> pkg.images.firstOrNull { it.name.equals("init_boot.img", ignoreCase = true) }?.name
                ?: pkg.images.firstOrNull { it.name.equals("init_boot_stock.img", ignoreCase = true) }?.name
        }

        val script = pickPrimaryScript(pkg)
        val flashCfg = pickFlashConfig(pkg)
        val scatter = pickPrimaryScatter(pkg)
        val steps = ArrayList<OperationStep>()
        val flashedPartitions = HashSet<String>()
        var targetSlot: String? = null
        var requestsWipe = false

        fun makeFlashStep(part: String, img: FirmwareImage): OperationStep.Flash {
            val isVb = VbmetaPatcher.isVbmetaPartition(part)
            return OperationStep.Flash(
                partition = part,
                imageName = img.name,
                imageSize = img.size,
                imageSha256 = img.sha256.orEmpty(),
                disableVerity = isVb && disableAvbOnVbmeta,
                disableVerification = isVb && disableAvbOnVbmeta,
            )
        }

        if (superOnly) {
            requestsWipe = true
            if (superImg == null) {
                problems += "Quick ROM switch (super.img only) requires super.img in the selected package"
            } else if (profile != null && "super" !in profile.flashAllowlist) {
                problems += "Profile '${profile.id}' does not permit flashing 'super'"
            } else {
                flashedPartitions.add("super")
                steps += makeFlashStep("super", superImg)
            }
        } else if (script != null) {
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
                            steps += makeFlashStep(part, img)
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
        } else if (scatter != null) {
            val slot = PartitionClasses.normalizeSlot(currentSlot) ?: "a"
            targetSlot = slot
            requestsWipe = true
            val resolved = LinkedHashMap<String, Pair<String, FirmwareImage>>()
            for (entry in scatter.partitions) {
                if (!entry.isDownload || entry.fileName.isBlank() || entry.fileName.equals("NONE", ignoreCase = true)) {
                    continue
                }
                val base = PartitionClasses.base(entry.partitionName.lowercase())
                if (base in MTK_SCATTER_NEVER_FLASH || PartitionClasses.isCritical(base)) {
                    skipped += "Skipped unsafe/factory MTK scatter partition '${entry.partitionName}' (never auto-flashed over Fastboot)"
                    continue
                }
                val target = if (base == "super") "super" else PartitionClasses.withSlot(base, slot)
                if (profile != null && target !in profile.flashAllowlist) {
                    skipped += "Skipped '${entry.partitionName}' -> '$target' (not on profile '${profile.id}' flash allowlist)"
                    continue
                }
                val img = resolveScatterImage(pkg, base, target, entry.fileName, chosenInitBoot)
                if (img == null) {
                    skipped += "Scatter lists '${entry.fileName}' for '${entry.partitionName}', not present in selected package"
                    continue
                }
                if (target !in resolved) {
                    resolved[target] = base to img
                }
            }
            val orderedTargets = resolved.entries.sortedWith(
                compareBy<Map.Entry<String, Pair<String, FirmwareImage>>>(
                    { val idx = SAFE_FLASH_ORDER.indexOf(it.value.first); if (idx >= 0) idx else Int.MAX_VALUE },
                    { it.key },
                ),
            )
            for ((target, pair) in orderedTargets) {
                if (flashedPartitions.add(target)) {
                    steps += makeFlashStep(target, pair.second)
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
                    steps += makeFlashStep(target, img)
                }
            }
        }

        if (rebootAfter && steps.isNotEmpty()) {
            steps += OperationStep.Reboot(RebootTarget.NORMAL)
        }

        if (steps.none { it is OperationStep.Flash }) {
            problems += "No flashable Port / Scatter ROM images (such as super.img / vbmeta*.img / boot.img) were found in this package"
        }

        val plan = OperationPlan.create(steps, profile?.id, pkg.label)
        if (!plan.isExecutable) problems += plan.problems

        val hasVbmeta = steps.any { it is OperationStep.Flash && VbmetaPatcher.isVbmetaPartition(it.partition) }
        return PortRomPlanBundle(
            plan = plan,
            scriptName = script?.scriptName,
            targetSlot = targetSlot,
            requestsWipe = requestsWipe,
            hasRootVariantChoice = hasChoice,
            selectedInitBootImage = chosenInitBoot,
            blockingProblems = problems.distinct(),
            skippedNotes = skipped.distinct(),
            scatterName = scatter?.sourceName,
            scatterProject = scatter?.project ?: flashCfg?.project,
            scatterPlatform = scatter?.platform ?: flashCfg?.platform,
            scatterStorage = scatter?.storageType ?: flashCfg?.storageType,
            hasSuperImage = superImg != null,
            hasVbmetaInPlan = hasVbmeta,
            optionalRecoveryZips = pkg.optionalRecoveryZips,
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

    private fun resolveScatterImage(
        pkg: FirmwarePackage,
        base: String,
        target: String,
        fileName: String,
        chosenInitBoot: String?,
    ): FirmwareImage? {
        if (base == "init_boot" && chosenInitBoot != null) {
            pkg.image(chosenInitBoot)?.let { return it }
        }
        val clean = fileName.replace('\\', '/').substringAfterLast('/')
        val candidates = listOf(clean, "$clean.img", "$base.img", "$target.img")
        for (c in candidates) {
            pkg.images.firstOrNull { it.name.equals(c, ignoreCase = true) }?.let { return it }
        }
        return null
    }
}
