@file:OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)

package com.example.otgfastbootflasher.ui

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.horizontalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Button
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.example.otgfastbootflasher.AppViewModel
import com.example.otgfastbootflasher.LinkKind
import com.example.otgfastbootflasher.PlanKind
import com.example.otgfastbootflasher.core.device.DeviceMode
import com.example.otgfastbootflasher.core.firmware.VbmetaPatcher
import com.example.otgfastbootflasher.core.device.PartitionClasses
import com.example.otgfastbootflasher.core.operations.OperationPlan
import com.example.otgfastbootflasher.core.operations.OperationStep
import com.example.otgfastbootflasher.core.operations.RebootTarget
import com.example.otgfastbootflasher.core.operations.RestorePhase
import com.example.otgfastbootflasher.core.safety.SafetyDecision

@Composable
fun PlanScreen(vm: AppViewModel, onOpenConsole: () -> Unit, onOpenSideload: () -> Unit = {}) {
    var showRunDialog by remember { mutableStateOf(false) }

    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        ScreenTitle("Operation plan")
        PausedRunCard(vm, onResumed = onOpenConsole)
        FinishCard(vm, onOpenPlan = {})
        Notice("Each plan contains one kind of destructive action. The safety policy re-checks the phone before every step and may refuse even a confirmed plan.", Tone.NEUTRAL)

        Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            PlanKind.entries.forEach { k ->
                FilterChip(selected = vm.planKind == k, onClick = { vm.selectPlanKind(k) }, label = { Text(kindLabel(k)) })
            }
        }

        CableTestCard(vm)

        AnimatedContent(
            targetState = vm.planKind,
            transitionSpec = {
                (fadeIn(tween(200, easing = FastOutSlowInEasing)) +
                    slideInVertically(tween(220, easing = FastOutSlowInEasing)) { it / 16 }) togetherWith
                    fadeOut(tween(140))
            },
            label = "planKindEditor",
        ) { kind ->
            when (kind) {
                PlanKind.FLASH -> FlashEditor(vm)
                PlanKind.RESTORE -> RestoreEditor(vm)
                PlanKind.PORT_ROM -> PortRomEditor(vm, onOpenSideload)
                PlanKind.ERASE -> SectionCard("Erase a partition") {
                    Text("Disabled unless the device profile lists the partition on its erase allowlist. Critical partitions (boot chain, user data, calibration) need an explicit permit in the profile.", style = MaterialTheme.typography.bodySmall)
                    val allowed = vm.selectedProfile?.eraseAllowlist?.sorted().orEmpty()
                    if (allowed.isEmpty()) Notice("The selected profile allows no erases.", Tone.WARN)
                    OutlinedTextField(value = vm.erasePartition, onValueChange = { vm.erasePartition = it }, label = { Text("Partition name") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                    if (allowed.isNotEmpty()) Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        allowed.forEach { name -> FilterChip(selected = vm.erasePartition == name, onClick = { vm.erasePartition = name }, label = { Text(name) }) }
                    }
                }
                PlanKind.WIPE -> WipeEditor(vm)
                PlanKind.UNLOCK -> SectionCard("Unlock the bootloader") {
                    Notice("Unlocking can ERASE ALL USER DATA and changes the phone's security state. You must also confirm on the phone yourself; this app never presses that button. The manufacturer's unlock restrictions are not bypassed.", Tone.BAD)
                }
                PlanKind.SLOT -> SectionCard("Change the active slot") {
                    Text("Only if the profile permits it.", style = MaterialTheme.typography.bodySmall)
                    OutlinedTextField(value = vm.slotInput, onValueChange = { vm.slotInput = it }, label = { Text("Slot letter (a or b)") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                }
                PlanKind.REBOOT -> SectionCard("Reboot the phone") {
                    Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        RebootTarget.entries.forEach { t ->
                            FilterChip(
                                selected = vm.rebootTarget == t,
                                onClick = { vm.rebootTarget = t },
                                label = {
                                    Text(
                                        when (t) {
                                            RebootTarget.NORMAL -> "Normal"
                                            RebootTarget.BOOTLOADER -> "Bootloader"
                                            RebootTarget.FASTBOOTD -> "FastbootD"
                                            RebootTarget.RECOVERY -> "Recovery"
                                            RebootTarget.SIDELOAD -> "Recovery (sideload)"
                                        },
                                    )
                                },
                            )
                        }
                    }
                    Text("A reboot is not destructive, but the phone leaves the bus and must be verified again afterwards.", style = MaterialTheme.typography.bodySmall)
                }
            }
        }

        val plan = vm.currentPlan()
        val destructive = plan.steps.any { it.isDestructive }

        SectionCard("Plan to be executed") {
            if (plan.steps.isEmpty()) Text("Nothing selected yet.")
            plan.describe().forEach { Text(it) }
            plan.problems.forEach { Notice(it, Tone.BAD) }
            val snap = vm.snapshot
            if (snap != null) Text("Target as reported now: mode ${snap.mode}, product '${snap.product ?: "?"}', slot '${snap.currentSlot ?: "?"}', serial ${vm.displaySerial(snap.serial)}", style = MaterialTheme.typography.bodySmall)
        }

        AnimatedVisibility(
            visible = destructive,
            enter = expandVertically(
                animationSpec = spring(
                    dampingRatio = Spring.DampingRatioNoBouncy,
                    stiffness = Spring.StiffnessMediumLow,
                ),
            ) + fadeIn(tween(200)),
            exit = shrinkVertically(
                animationSpec = spring(
                    dampingRatio = Spring.DampingRatioNoBouncy,
                    stiffness = Spring.StiffnessMediumLow,
                ),
            ) + fadeOut(tween(150)),
        ) {
            ConfirmationBox(vm, plan)
        }

        val canRun = vm.linkKind == LinkKind.FASTBOOT && !vm.running && plan.isExecutable && confirmationsReady(vm, plan)
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            OutlinedButton(onClick = { vm.runPreflight(plan) }, enabled = vm.linkKind == LinkKind.FASTBOOT && !vm.running && destructive) { Text("Check plan (dry run)") }
            if (destructive) DestructiveButton("Review and run...", canRun) { showRunDialog = true }
            else Button(onClick = { showRunDialog = true }, enabled = canRun) { Text("Run") }
        }
        if (vm.linkKind != LinkKind.FASTBOOT) Text("Connect a device in Fastboot mode to run plans.", style = MaterialTheme.typography.bodySmall)

        vm.preflight?.let { lines ->
            SectionCard("Dry-run result (nothing was sent)") {
                lines.forEach { l ->
                    when (val d = l.decision) {
                        SafetyDecision.Allowed -> Notice("${l.step}: the safety policy would allow this right now.", Tone.OK)
                        is SafetyDecision.Refused -> {
                            Notice("${l.step}: REFUSED", Tone.BAD)
                            d.violations.forEach { Text("- ${it.message}", style = MaterialTheme.typography.bodySmall) }
                        }
                    }
                }
            }
        }

        if (showRunDialog) {
            val snap = vm.snapshot
            AlertDialog(
                onDismissRequest = { showRunDialog = false },
                title = { Text(if (destructive) "Run this destructive plan?" else "Run this plan?") },
                text = {
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text("Device: product '${snap?.product ?: "?"}', slot '${snap?.currentSlot ?: "?"}', serial ${vm.displaySerial(snap?.serial)}")
                        Text("Profile: ${vm.selectedProfile?.marketingName ?: "none"}")
                        plan.describe().forEach { Text(it, style = MaterialTheme.typography.bodySmall) }
                        if (destructive) Text("Do not unplug the cable or leave this app while it runs. The safety policy may still refuse a step; if so, nothing is sent for it.", style = MaterialTheme.typography.bodySmall)
                    }
                },
                confirmButton = {
                    TextButton(onClick = { showRunDialog = false; vm.runPlan(plan); onOpenConsole() }) { Text("Run plan") }
                },
                dismissButton = { TextButton(onClick = { showRunDialog = false }) { Text("Cancel") } },
            )
        }
    }
}

private fun kindLabel(k: PlanKind) = when (k) {
    PlanKind.FLASH -> "Flash"
    PlanKind.RESTORE -> "Stock Restore"
    PlanKind.PORT_ROM -> "Port / Scatter ROM"
    PlanKind.ERASE -> "Erase"
    PlanKind.WIPE -> "Delete data"
    PlanKind.UNLOCK -> "Unlock"
    PlanKind.SLOT -> "Slot"
    PlanKind.REBOOT -> "Reboot"
}

@Composable
private fun RestoreEditor(vm: AppViewModel) {
    SectionCard("Two-phase Stock ROM Restore (current slot only)") {
        val pkg = vm.firmware
        if (pkg == null) {
            Text("Select a firmware ZIP (with payload.bin) or folder on the Firmware screen first.")
            return@SectionCard
        }
        val snap = vm.snapshot
        val bundle = vm.currentRestoreBundle()
        Text(
            "Restores stock partitions onto the phone's current active slot only ('${snap?.currentSlot ?: "?"}'), " +
                "extracting one partition image at a time on demand to keep storage use low. The boot chain (abl, xbl, tz, ...) " +
                "and calibration partitions are never flashed. Radio firmware (modem, DSP, Bluetooth) is only offered when " +
                "the device profile permits it, as a separate Phase 3 in the bootloader.",
            style = MaterialTheme.typography.bodySmall,
        )

        if (bundle == null) {
            Notice("No restore plan available.", Tone.WARN)
            return@SectionCard
        }

        bundle.blockingProblems.forEach { Notice(it, Tone.BAD) }

        Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            FilterChip(
                selected = vm.restorePhase == RestorePhase.BOOTLOADER_PHYSICAL,
                onClick = { vm.selectRestorePhase(RestorePhase.BOOTLOADER_PHYSICAL) },
                label = { Text("Phase 1: Boot & AVB (${bundle.bootItems.size}) -> FastbootD") },
            )
            FilterChip(
                selected = vm.restorePhase == RestorePhase.FASTBOOTD_LOGICAL,
                onClick = { vm.selectRestorePhase(RestorePhase.FASTBOOTD_LOGICAL) },
                label = { Text("Phase 2: FastbootD Logical (${bundle.logicalItems.size})") },
            )
            if (bundle.firmwareItems.isNotEmpty()) {
                FilterChip(
                    selected = vm.restorePhase == RestorePhase.BOOTLOADER_FIRMWARE,
                    onClick = { vm.selectRestorePhase(RestorePhase.BOOTLOADER_FIRMWARE) },
                    label = { Text("Phase 3: Radio firmware (${bundle.firmwareItems.size}) - Bootloader") },
                )
            }
        }

        when (vm.restorePhase) {
            RestorePhase.BOOTLOADER_PHYSICAL -> {
                Notice(
                    "Phase 1 runs in Bootloader Fastboot (or FastbootD). It flashes the stock physical boot, AVB, and recovery " +
                        "partitions to slot '${bundle.activeSlot ?: "?"}' and reboots the phone into stock FastbootD.",
                    Tone.NEUTRAL,
                )
                bundle.bootItems.forEach { item ->
                    Text("• ${item.image.name} (${formatBytes(item.image.size)}) -> ${item.targetPartition}", style = MaterialTheme.typography.bodySmall)
                }
            }
            RestorePhase.FASTBOOTD_LOGICAL -> {
                if (snap != null && snap.mode != DeviceMode.FASTBOOTD) {
                    Notice(
                        "Phone is currently in ${snap.mode}, not FastbootD. Run Phase 1 (or reboot to FastbootD) and reconnect before running Phase 2.",
                        Tone.WARN,
                    )
                } else {
                    Notice(
                        "Phase 2 runs in userspace FastbootD. It deletes old logical partitions on slot '${bundle.activeSlot ?: "?"}', " +
                            "recreates each one at its exact stock byte size in 'super', and flashes each partition one at a time.",
                        Tone.NEUTRAL,
                    )
                    if (bundle.missingOplusPartitions.isNotEmpty()) {
                        Notice(
                            "Missing factory partition(s): ${bundle.missingOplusPartitions.joinToString()} " +
                                "(absent or <= 4096 B in 'super' and not included in this OTA). " +
                                "Do not create zero-filled placeholders—flash genuine factory images for your exact model in FastbootD via the Terminal tab before relocking, or stock Camera and Play Store certification may break.",
                            Tone.WARN,
                        )
                    }
                    if (bundle.missingOplusPartitions.isNotEmpty() || vm.includeBundledOplusImages) {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Switch(
                                checked = vm.includeBundledOplusImages,
                                onCheckedChange = { vm.toggleBundledOplusImages(it) },
                            )
                            Text("Include built-in my_company.img & my_preload.img for missing partition(s)")
                        }
                        if (vm.includeBundledOplusImages) {
                            Notice(
                                "Built-in images enabled (only missing/placeholder partitions will be written; genuine partitions already in 'super' are untouched). " +
                                    "Both images are signed with OnePlus AVB RSA-2048 key 313de220... (matching CPH2661 factory images). " +
                                    "Note: my_preload.img (2.1 MB, export_22877_OnePlus_IN_NA) comes from another OnePlus IN model—for a strict model-exact match before relocking, flash your own model's EDL image via the Terminal tab.",
                                Tone.WARN,
                            )
                        }
                    }
                }
                bundle.logicalItems.forEach { item ->
                    Text("• ${item.image.name} (${formatBytes(item.image.size)}) -> ${item.targetPartition}", style = MaterialTheme.typography.bodySmall)
                }
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Switch(checked = vm.restoreRebootAfterPhase2, onCheckedChange = { vm.restoreRebootAfterPhase2 = it })
                    Text("Reboot automatically after Phase 2 (leave off to be asked what to do next)")
                }
                if (vm.restoreRebootAfterPhase2) {
                    Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        if (bundle.firmwareItems.isNotEmpty()) {
                            FilterChip(
                                selected = vm.restorePhase2RebootTarget == RebootTarget.BOOTLOADER,
                                onClick = { vm.restorePhase2RebootTarget = RebootTarget.BOOTLOADER },
                                label = { Text("Reboot to Bootloader (for Phase 3)") },
                            )
                        }
                        FilterChip(
                            selected = vm.restorePhase2RebootTarget == RebootTarget.RECOVERY,
                            onClick = { vm.restorePhase2RebootTarget = RebootTarget.RECOVERY },
                            label = { Text("Reboot to Recovery (to Format Data)") },
                        )
                        FilterChip(
                            selected = vm.restorePhase2RebootTarget == RebootTarget.NORMAL,
                            onClick = { vm.restorePhase2RebootTarget = RebootTarget.NORMAL },
                            label = { Text("Reboot to System") },
                        )
                    }
                    Text(
                        "When returning from a custom ROM (such as Axion OS) to stock OxygenOS, the old data usually has to be deleted before the first boot. With the reboot switch off, the app asks you afterwards: Delete all data, or reboot.",
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
            }
            RestorePhase.BOOTLOADER_FIRMWARE -> {
                if (snap != null && snap.mode != DeviceMode.FASTBOOT_BOOTLOADER) {
                    Notice(
                        "Phone is currently in ${snap.mode}. Phase 3 only runs in the bootloader's fastboot (not FastbootD). Reboot to the bootloader and reconnect first.",
                        Tone.WARN,
                    )
                    OutlinedButton(onClick = { vm.fastbootRebootTo(RebootTarget.BOOTLOADER) }, enabled = vm.linkKind == LinkKind.FASTBOOT && !vm.running) { Text("Reboot to bootloader") }
                } else {
                    Notice(
                        "Phase 3 runs in the bootloader's own fastboot and flashes the radio firmware (modem, DSP, Bluetooth) to slot '${bundle.activeSlot ?: "?"}' only.",
                        Tone.NEUTRAL,
                    )
                }
                Notice(
                    "This replaces the phone's radio firmware with the version inside this package. If your current ROM is newer than the package, that is a firmware downgrade, which can break calls or mobile data until firmware and ROM match again. The boot-chain firmware (abl, xbl, tz, ...) and calibration data (persist, modemst1/2, fsg) are never touched.",
                    Tone.WARN,
                )
                bundle.firmwareItems.forEach { item ->
                    Text("• ${item.image.name} (${formatBytes(item.image.size)}) -> ${item.targetPartition}", style = MaterialTheme.typography.bodySmall)
                }
            }
        }

        if (bundle.skippedImages.isNotEmpty()) {
            Text(
                "Skipped automatically (${bundle.skippedImages.size} partition(s) this profile does not permit, never extracted): " +
                    bundle.skippedImages.joinToString(", ") { it.basePartition },
                style = MaterialTheme.typography.bodySmall,
            )
        }
    }
}

@Composable
private fun WipeEditor(vm: AppViewModel) {
    SectionCard("Delete all data (factory reset)") {
        Notice(
            "This erases the 'userdata' and 'metadata' partitions: every app, photo, account and setting on the phone's internal storage is destroyed and cannot be recovered. The ROM itself is not touched. Disabled unless the device profile permits both erases.",
            Tone.BAD,
        )
        val p = vm.selectedProfile
        if (p == null || "userdata" !in p.eraseAllowlist || "metadata" !in p.eraseAllowlist) {
            Notice("The selected profile does not allow erasing userdata and metadata, so this plan will be refused.", Tone.WARN)
        }
        Text("When it finishes:", style = MaterialTheme.typography.bodySmall)
        Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            FilterChip(selected = vm.wipeRebootTarget == null, onClick = { vm.wipeRebootTarget = null }, label = { Text("Stay connected") })
            FilterChip(selected = vm.wipeRebootTarget == RebootTarget.NORMAL, onClick = { vm.wipeRebootTarget = RebootTarget.NORMAL }, label = { Text("Reboot to system") })
            FilterChip(selected = vm.wipeRebootTarget == RebootTarget.RECOVERY, onClick = { vm.wipeRebootTarget = RebootTarget.RECOVERY }, label = { Text("Reboot to recovery") })
        }
        Text(
            "If this erase does not take effect on your phone, use 'Format data' in the stock recovery instead.",
            style = MaterialTheme.typography.bodySmall,
        )
    }
}

@Composable
private fun FlashEditor(vm: AppViewModel) {
    SectionCard("Flash images") {
        val pkg = vm.firmware
        if (pkg == null) {
            Text("Select firmware first.")
            return@SectionCard
        }
        Text("Nothing is selected by default. Choose each image and type the partition it should go to. A file name does not decide the partition: boot.img is not automatically right for any device.", style = MaterialTheme.typography.bodySmall)
        val slot = vm.snapshot?.currentSlot?.trim()?.lowercase()?.removePrefix("slot")?.removePrefix("_")?.removePrefix("-")
        if (slot == "a" || slot == "b") {
            Notice("Active slot '$slot' detected from the phone: slotted partition names automatically target '_$slot'.", Tone.NEUTRAL)
            OutlinedButton(onClick = { vm.applyActiveSlotToFlashRows() }) {
                Text("Re-apply active slot (_$slot) to partition names")
            }
        }
        vm.flashRows.forEach { row ->
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Checkbox(checked = row.include, onCheckedChange = { row.include = it })
                    Column(Modifier.weight(1f)) {
                        Text(row.imageName)
                        Text(formatBytes(row.size), style = MaterialTheme.typography.bodySmall)
                    }
                    OutlinedTextField(value = row.partition, onValueChange = { row.partition = it }, label = { Text("Partition") }, singleLine = true, modifier = Modifier.weight(1f))
                }
                if (VbmetaPatcher.isVbmetaPartition(row.partition)) {
                    FlowRow(
                        modifier = Modifier.padding(start = 48.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        FilterChip(
                            selected = row.disableVerity,
                            onClick = { row.disableVerity = !row.disableVerity },
                            label = { Text("--disable-verity") },
                        )
                        FilterChip(
                            selected = row.disableVerification,
                            onClick = { row.disableVerification = !row.disableVerification },
                            label = { Text("--disable-verification") },
                        )
                    }
                }
            }
        }
        val allowed = vm.selectedProfile?.flashAllowlist?.sorted().orEmpty()
        Text(if (allowed.isEmpty()) "The selected profile allows no flashing." else "Allowed partitions for this profile: ${allowed.joinToString(", ")}", style = MaterialTheme.typography.bodySmall)
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Switch(checked = vm.rebootAfterFlash, onCheckedChange = { vm.rebootAfterFlash = it })
            Text("Reboot after flashing (the phone must then be verified again)")
        }
    }
}

/** Separate, explicit confirmations. They are bound to what the user saw: changing the plan or device clears them. */
@Composable
private fun ConfirmationBox(vm: AppViewModel, plan: OperationPlan) {
    SectionCard("Confirmations") {
        val snap = vm.snapshot
        if (plan.touchedFlashPartitions.isNotEmpty()) {
            val flashPairs = plan.steps.filterIsInstance<OperationStep.Flash>().map { "${it.imageName} -> ${it.partition}" }
            val summary = if (flashPairs.isNotEmpty()) {
                flashPairs.joinToString(", ")
            } else {
                plan.touchedFlashPartitions.sorted().joinToString(", ")
            }
            LabeledCheck(
                checked = vm.manualConfirmActive(plan),
                enabled = snap?.product != null,
                label = "I confirm the target phone reports product '${snap?.product ?: "?"}' and these target partitions/mappings are intended: $summary",
            ) { vm.setManualConfirm(it, plan) }
        }
        if (plan.steps.any { it is OperationStep.Erase }) {
            val parts = plan.steps.filterIsInstance<OperationStep.Erase>().joinToString(", ") { it.partition }
            LabeledCheck(vm.eraseConfirmActive(plan), true, "I understand erasing $parts permanently destroys its contents.") { vm.setEraseConfirm(it, plan) }
        }
        if (plan.steps.any { it is OperationStep.Erase && PartitionClasses.isUserData(it.partition) }) {
            LabeledCheck(vm.backupConfirmed, true, "I have a backup of everything I want to keep. I understand that ALL apps, photos, accounts and settings on this phone will be deleted and cannot be restored.") { vm.confirmBackup(it) }
        }
        if (plan.steps.any { it is OperationStep.Unlock }) {
            LabeledCheck(vm.backupConfirmed, true, "I have backed up everything important. Unlocking may erase all data.") { vm.confirmBackup(it) }
            LabeledCheck(vm.unlockDeviceConfirmActive(), snap?.product != null, "I confirm the device to unlock is product '${snap?.product ?: "?"}', serial ${vm.displaySerial(snap?.serial)}.") { vm.setUnlockDeviceConfirm(it) }
        }
        if (plan.steps.any { it is OperationStep.SetActiveSlot }) {
            Text("Changing the active slot can make the phone boot different firmware. Only continue if the device procedure calls for it.", style = MaterialTheme.typography.bodySmall)
        }
    }
}

@Composable
private fun LabeledCheck(checked: Boolean, enabled: Boolean, label: String, onChange: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth().padding(vertical = 2.dp), verticalAlignment = Alignment.Top, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Checkbox(checked = checked, onCheckedChange = onChange, enabled = enabled)
        Text(label, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.padding(top = 12.dp))
    }
}

private fun confirmationsReady(vm: AppViewModel, plan: OperationPlan): Boolean {
    var ok = true
    if (plan.touchedFlashPartitions.isNotEmpty()) ok = ok && vm.manualConfirmActive(plan)
    if (plan.steps.any { it is OperationStep.Erase }) ok = ok && vm.eraseConfirmActive(plan)
    if (plan.steps.any { it is OperationStep.Erase && PartitionClasses.isUserData(it.partition) }) ok = ok && vm.backupConfirmed
    if (plan.steps.any { it is OperationStep.Unlock }) ok = ok && vm.backupConfirmed && vm.unlockDeviceConfirmActive()
    return ok
}

@Composable
private fun PortRomEditor(vm: AppViewModel, onOpenSideload: () -> Unit) {
    val pkg = vm.firmware
    if (pkg == null) {
        SectionCard("Port / MTK Scatter ROM flash (super.img / script / scatter.xml)") {
            Text("Load a Port ROM ZIP, SP Flash Tool v6 ROM folder (with image/ + scatter.xml), or extracted folder on the Firmware tab first.")
            Text(
                "Tip: Selecting an extracted folder via Select Folder uses zero extra cache and automatically scans image/ and download_agent/ for scatter.xml and flash.xml.",
                style = MaterialTheme.typography.bodySmall,
            )
        }
        return
    }
    val bundle = vm.currentPortRomBundle() ?: return
    SectionCard("Port / Scatter ROM flash (Bootloader mode)") {
        Notice(
            "Never lock the bootloader on a Port or custom ROM — locking on a modified ROM will brick the device.",
            Tone.BAD,
        )
        Notice(
            "Flashing super.img replaces the entire 'super' partition. Dangerous boot-chain and factory partitions (preloader, nvram, proinfo, efuse, lk, tee, pgpt) are automatically blocked from scatter files.",
            Tone.WARN,
        )
        when {
            vm.portSuperOnly -> Notice(
                "Quick ROM switch mode: flashing only super.img (ideal when switching decrypted ROMs before Wipe Data and optional Recovery DFE sideload).",
                Tone.OK,
            )
            bundle.scriptName != null -> Notice(
                "Parsed flash script '${bundle.scriptName}' safely (read-only — never executed). Every step still runs through SafetyPolicy.",
                Tone.OK,
            )
            bundle.scatterName != null -> {
                val meta = listOfNotNull(bundle.scatterPlatform, bundle.scatterProject, bundle.scatterStorage).joinToString(" / ")
                val suffix = if (meta.isEmpty()) "" else " ($meta)"
                Notice(
                    "Parsed MediaTek scatter '${bundle.scatterName}'$suffix safely (read-only, Fastboot mode — no da.auth or SPFT binary needed). Factory and boot-chain partitions were filtered out.",
                    Tone.OK,
                )
            }
            else -> Notice(
                "No flash script or MTK scatter detected; using standard Bootloader Port ROM order (vbmeta* -> super -> dtbo/boot/init_boot/vendor_boot).",
                Tone.NEUTRAL,
            )
        }
        if (bundle.hasSuperImage) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Switch(checked = vm.portSuperOnly, onCheckedChange = { vm.portSuperOnly = it; vm.clearConfirmations() })
                Text("Quick ROM switch (flash super.img only)")
            }
        }
        if (!vm.portSuperOnly && bundle.hasVbmetaInPlan) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Switch(checked = vm.portDisableAvbOnVbmeta, onCheckedChange = { vm.portDisableAvbOnVbmeta = it; vm.clearConfirmations() })
                Text("Patch vbmeta* with --disable-verity --disable-verification")
            }
        }
        if (!vm.portSuperOnly && bundle.hasRootVariantChoice) {
            Text("Installation variant (init_boot):", style = MaterialTheme.typography.labelLarge)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                FilterChip(
                    selected = !vm.portUseRootInitBoot,
                    onClick = { vm.portUseRootInitBoot = false; vm.clearConfirmations() },
                    label = { Text("Stock (init_boot_stock.img)") },
                )
                FilterChip(
                    selected = vm.portUseRootInitBoot,
                    onClick = { vm.portUseRootInitBoot = true; vm.clearConfirmations() },
                    label = { Text("Rooted (init_boot.img)") },
                )
            }
        }
        val curSlot = vm.snapshot?.currentSlot?.trim()?.lowercase()?.removePrefix("_")
        if (!vm.portSuperOnly && bundle.targetSlot != null && curSlot != null && curSlot != bundle.targetSlot) {
            Notice(
                "Plan targets slot '${bundle.targetSlot}', but the device is currently on slot '$curSlot'. Switch active slot to '${bundle.targetSlot}' first (via the Slot tab) before flashing.",
                Tone.WARN,
            )
            OutlinedButton(onClick = { vm.slotInput = bundle.targetSlot.orEmpty(); vm.selectPlanKind(PlanKind.SLOT) }) {
                Text("Go to Slot tab (set active '${bundle.targetSlot}')")
            }
        }
        if (bundle.requestsWipe) {
            Notice(
                "Clean install / ROM switch: leave auto-reboot OFF so you can wipe data or reboot into Recovery afterwards.",
                Tone.NEUTRAL,
            )
        }
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Switch(checked = vm.portRebootAfter, onCheckedChange = { vm.portRebootAfter = it; vm.clearConfirmations() })
            Text("Reboot automatically after flashing (leave off to wipe data or boot Recovery first)")
        }
        if (bundle.optionalRecoveryZips.isNotEmpty() || bundle.scatterName != null) {
            val dfeInfo = if (bundle.optionalRecoveryZips.isNotEmpty()) {
                "Optional recovery ZIP(s) found: ${bundle.optionalRecoveryZips.joinToString(", ")}. "
            } else {
                ""
            }
            Text(
                "${dfeInfo}After flashing (and wiping data if switching ROMs), you can reboot to Recovery (e.g. OrangeFox) and sideload a DFE ZIP from the Recovery / Sideload tab.",
                style = MaterialTheme.typography.bodySmall,
            )
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                OutlinedButton(
                    onClick = { vm.fastbootRebootTo(RebootTarget.RECOVERY) },
                    enabled = vm.linkKind == LinkKind.FASTBOOT && !vm.running,
                ) { Text("Reboot to Recovery") }
                OutlinedButton(onClick = onOpenSideload, enabled = !vm.running) {
                    Text("Open Recovery / Sideload")
                }
            }
        }
        if (bundle.blockingProblems.isNotEmpty()) {
            bundle.blockingProblems.forEach { Notice(it, Tone.BAD) }
        }
        if (bundle.skippedNotes.isNotEmpty()) {
            Text("Skipped / filtered from script or scatter:", style = MaterialTheme.typography.labelLarge)
            bundle.skippedNotes.forEach { Text("• $it", style = MaterialTheme.typography.bodySmall) }
        }
        if (bundle.plan.steps.isNotEmpty()) {
            Text("Steps to run in Bootloader mode (${bundle.plan.steps.size}):", style = MaterialTheme.typography.labelLarge)
            bundle.plan.describe().forEach { Text(it, style = MaterialTheme.typography.bodySmall) }
        }
    }
}
