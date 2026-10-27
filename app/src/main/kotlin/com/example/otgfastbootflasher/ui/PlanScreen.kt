package com.example.otgfastbootflasher.ui

import androidx.compose.foundation.layout.Arrangement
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
import com.example.otgfastbootflasher.core.operations.OperationPlan
import com.example.otgfastbootflasher.core.operations.OperationStep
import com.example.otgfastbootflasher.core.operations.RebootTarget
import com.example.otgfastbootflasher.core.operations.RestorePhase
import com.example.otgfastbootflasher.core.safety.SafetyDecision

@Composable
fun PlanScreen(vm: AppViewModel, onOpenConsole: () -> Unit) {
    var showRunDialog by remember { mutableStateOf(false) }

    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        ScreenTitle("Operation plan")
        Notice("Each plan contains one kind of destructive action. The safety policy re-checks the phone before every step and may refuse even a confirmed plan.", Tone.NEUTRAL)

        Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            PlanKind.entries.forEach { k ->
                FilterChip(selected = vm.planKind == k, onClick = { vm.selectPlanKind(k) }, label = { Text(kindLabel(k)) })
            }
        }

        when (vm.planKind) {
            PlanKind.FLASH -> FlashEditor(vm)
            PlanKind.RESTORE -> RestoreEditor(vm)
            PlanKind.ERASE -> SectionCard("Erase a partition") {
                Text("Disabled unless the device profile lists the partition on its erase allowlist. Critical partitions (boot chain, user data, calibration) need an explicit permit in the profile.", style = MaterialTheme.typography.bodySmall)
                val allowed = vm.selectedProfile?.eraseAllowlist?.sorted().orEmpty()
                if (allowed.isEmpty()) Notice("The selected profile allows no erases.", Tone.WARN)
                OutlinedTextField(value = vm.erasePartition, onValueChange = { vm.erasePartition = it }, label = { Text("Partition name") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                if (allowed.isNotEmpty()) Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    allowed.forEach { name -> FilterChip(selected = vm.erasePartition == name, onClick = { vm.erasePartition = name }, label = { Text(name) }) }
                }
            }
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

        val plan = vm.currentPlan()
        val destructive = plan.steps.any { it.isDestructive }

        SectionCard("Plan to be executed") {
            if (plan.steps.isEmpty()) Text("Nothing selected yet.")
            plan.describe().forEach { Text(it) }
            plan.problems.forEach { Notice(it, Tone.BAD) }
            val snap = vm.snapshot
            if (snap != null) Text("Target as reported now: mode ${snap.mode}, product '${snap.product ?: "?"}', slot '${snap.currentSlot ?: "?"}', serial ${vm.displaySerial(snap.serial)}", style = MaterialTheme.typography.bodySmall)
        }

        if (destructive) ConfirmationBox(vm, plan)

        val canRun = vm.linkKind == LinkKind.FASTBOOT && !vm.running && plan.isExecutable && confirmationsReady(vm, plan)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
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
    PlanKind.ERASE -> "Erase"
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
                "extracting one partition image at a time on demand to keep storage use low. Critical bootloader and modem " +
                "partitions are skipped by default.",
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
                }
                bundle.logicalItems.forEach { item ->
                    Text("• ${item.image.name} (${formatBytes(item.image.size)}) -> ${item.targetPartition}", style = MaterialTheme.typography.bodySmall)
                }
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Switch(checked = vm.restoreRebootAfterPhase2, onCheckedChange = { vm.restoreRebootAfterPhase2 = it })
                    Text("Reboot after Phase 2 finishes")
                }
                if (vm.restoreRebootAfterPhase2) {
                    Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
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
                        "When returning from a custom ROM (such as Axion OS) to stock OxygenOS, boot into Recovery after Phase 2 and format data so stock Android can mount /data.",
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
            }
        }

        if (bundle.skippedImages.isNotEmpty()) {
            Text(
                "Skipped automatically (${bundle.skippedImages.size} firmware/critical partition(s), never extracted): " +
                    bundle.skippedImages.joinToString(", ") { it.basePartition },
                style = MaterialTheme.typography.bodySmall,
            )
        }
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
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Checkbox(checked = row.include, onCheckedChange = { row.include = it })
                Column(Modifier.weight(1f)) {
                    Text(row.imageName)
                    Text(formatBytes(row.size), style = MaterialTheme.typography.bodySmall)
                }
                OutlinedTextField(value = row.partition, onValueChange = { row.partition = it }, label = { Text("Partition") }, singleLine = true, modifier = Modifier.weight(1f))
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
    if (plan.steps.any { it is OperationStep.Unlock }) ok = ok && vm.backupConfirmed && vm.unlockDeviceConfirmActive()
    return ok
}
