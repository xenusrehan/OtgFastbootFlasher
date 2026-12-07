@file:OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)

package com.example.otgfastbootflasher.ui

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.selection.selectable
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import com.example.otgfastbootflasher.AppViewModel
import com.example.otgfastbootflasher.LinkKind
import com.example.otgfastbootflasher.core.adb.AdbConnectionState
import com.example.otgfastbootflasher.core.device.TransitionPhase
import com.example.otgfastbootflasher.core.firmware.ChecksumState
import com.example.otgfastbootflasher.core.firmware.RecoveryCompatibilitySource
import com.example.otgfastbootflasher.core.operations.RebootTarget
import com.example.otgfastbootflasher.core.safety.RecoveryIdentityVerdict
import com.example.otgfastbootflasher.core.safety.SafetyDecision

@Composable
fun SideloadScreen(vm: AppViewModel, onOpenConsole: () -> Unit) {
    val pickRecoveryZip = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
        if (uri != null) vm.importRecoveryZip(uri)
    }
    var showConfirmDialog by remember { mutableStateOf(false) }

    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        ScreenTitle("Recovery / ADB Sideload")
        Notice(
            "Streams a recovery-flashable ROM ZIP over the ADB sideload-host protocol. " +
                "The safety policy blocks sideloading unless the connected device is in Recovery Sideload mode, matches a verified profile with allow-sideload: true, and the ROM ZIP provides sufficient compatibility evidence.",
            Tone.NEUTRAL,
        )

        // 1. Mode transition & current state card
        SectionCard("1. Device mode & transition tracking") {
            KeyValue("Current link mode", vm.currentMode)
            val t = vm.transitionStatus
            if (t.phase != TransitionPhase.IDLE) {
                val tone = when (t.phase) {
                    TransitionPhase.RECONNECTED_VERIFIED -> Tone.OK
                    TransitionPhase.IDENTITY_MISMATCH -> Tone.BAD
                    else -> Tone.WARN
                }
                StatusPill(t.phase.name.replace('_', ' '), tone)
                Text(t.message, style = MaterialTheme.typography.bodySmall)
                t.warning?.let { Notice(it, Tone.BAD) }
                t.continuityEvidence?.let { ev ->
                    Text(
                        "Continuity from session #${ev.fromSessionId} (${ev.fromMode.name.lowercase()}): verified product '${ev.verifiedProduct}'",
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
                OutlinedButton(onClick = { vm.resetTransitionTracking() }, enabled = !vm.running) {
                    Text("Clear transition status")
                }
            } else {
                Text(
                    "If the phone is currently in Fastboot or FastbootD, you can reboot it into Recovery below. When it disconnects and re-enumerates in Recovery / ADB Sideload, reconnect it on the Connect screen and verify its recovery state.",
                    style = MaterialTheme.typography.bodySmall,
                )
            }

            when (vm.linkKind) {
                LinkKind.FASTBOOT -> {
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        OutlinedButton(
                            onClick = { vm.fastbootRebootTo(RebootTarget.RECOVERY) },
                            enabled = !vm.running,
                        ) { Text("Reboot Fastboot -> Recovery") }
                        OutlinedButton(
                            onClick = { vm.prepareRecoveryTransition() },
                            enabled = !vm.running && vm.snapshot != null,
                        ) { Text("Prepare manual transition to Recovery") }
                    }
                }
                LinkKind.ADB -> {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(onClick = { vm.refreshRecoveryInfo() }, enabled = !vm.running) {
                            Text("Read recovery state")
                        }
                        if (vm.adbConnectionState != AdbConnectionState.SIDELOAD) {
                            OutlinedButton(onClick = { vm.adbReboot(RebootTarget.SIDELOAD) }, enabled = !vm.running) {
                                Text("Reboot to ADB Sideload")
                            }
                            OutlinedButton(onClick = { vm.adbReboot(RebootTarget.BOOTLOADER) }, enabled = !vm.running) {
                                Text("Reboot to Bootloader")
                            }
                            OutlinedButton(onClick = { vm.adbReboot(RebootTarget.FASTBOOTD) }, enabled = !vm.running) {
                                Text("Reboot to FastbootD")
                            }
                        }
                    }
                }
                LinkKind.NONE -> {
                    Notice("No USB device connected. Connect the phone in Recovery ('Apply update from ADB') on the Connect screen.", Tone.WARN)
                }
            }
        }

        // 2. Recovery device verification card
        SectionCard("2. Detect & verify recovery state") {
            val rec = vm.recoverySnapshot
            if (vm.linkKind != LinkKind.ADB || rec == null) {
                Text("Connect the phone in Recovery / ADB Sideload mode to inspect and verify its recovery state.")
            } else {
                val stateTone = when (rec.state) {
                    AdbConnectionState.SIDELOAD -> Tone.OK
                    AdbConnectionState.RECOVERY, AdbConnectionState.RESCUE -> Tone.WARN
                    else -> Tone.BAD
                }
                StatusPill("ADB STATE: ${rec.state.name}", stateTone)
                KeyValue("Effective target device", rec.effectiveTargetDevice ?: "(unavailable)")
                KeyValue("Reported device (ro.product.device)", rec.device ?: "(not in banner)")
                KeyValue("Reported product (ro.product.name)", rec.product ?: "(not in banner)")
                KeyValue("Model", rec.model ?: "(not reported)")
                KeyValue("Active slot", rec.currentSlot ?: "(not reported)")
                KeyValue("Serial", vm.displaySerial(rec.serial))
                if (!rec.consistent) {
                    Notice("Contradictory recovery identity: ${rec.inconsistencyReason}", Tone.BAD)
                }
            }

            Text(
                "Select a verified device profile that permits recovery sideload (allow-sideload: true):",
                style = MaterialTheme.typography.bodySmall,
            )
            vm.profiles.forEach { p ->
                Row(
                    Modifier
                        .fillMaxWidth()
                        .selectable(
                            selected = vm.selectedProfileId == p.id,
                            onClick = { vm.selectedProfileId = p.id },
                            role = Role.RadioButton,
                        )
                        .padding(vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    RadioButton(selected = vm.selectedProfileId == p.id, onClick = null)
                    Column(Modifier.weight(1f)) {
                        Text("${p.marketingName}${p.model?.let { " ($it)" } ?: ""}")
                        Text(
                            "sideload targets: ${p.acceptedSideloadDevices.sorted().joinToString(", ")}; allow-sideload: ${p.allowSideload}",
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                    StatusPill(
                        if (p.isVerified && p.allowSideload) "SIDELOAD ENABLED" else if (p.isVerified) "NO SIDELOAD PERMIT" else "UNVERIFIED",
                        if (p.isVerified && p.allowSideload) Tone.OK else Tone.WARN,
                    )
                }
            }
            Button(
                onClick = { vm.verifyRecoveryIdentity() },
                enabled = !vm.running && vm.linkKind == LinkKind.ADB && vm.selectedProfile != null,
            ) {
                Text("Verify recovery state & device")
            }

            when (val rv = vm.recoveryVerdict) {
                is RecoveryIdentityVerdict.Verified -> {
                    StatusPill("RECOVERY IDENTITY VERIFIED (${rv.identity.targetDevice})", Tone.OK)
                    Text(
                        "Verified against '${rv.identity.profile.marketingName}' for USB session #${rv.identity.snapshot.sessionId}.",
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
                is RecoveryIdentityVerdict.NotVerified -> {
                    StatusPill("RECOVERY NOT VERIFIED - sideload blocked", Tone.BAD)
                    rv.violations.forEach { viol ->
                        Text("- ${viol.message}", style = MaterialTheme.typography.bodySmall)
                    }
                }
                null -> Unit
            }
        }

        // 3. Recovery-flashable ROM ZIP selection & SHA-256
        SectionCard("3. Select recovery-flashable ROM ZIP & calculate SHA-256") {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(
                    onClick = { pickRecoveryZip.launch(arrayOf("application/zip", "application/octet-stream", "*/*")) },
                    enabled = !vm.running && vm.recoveryBusy == null,
                ) {
                    Text("Select Recovery ROM ZIP")
                }
                if (vm.recoveryPackage != null) {
                    OutlinedButton(onClick = { vm.clearRecoveryFirmware() }, enabled = !vm.running) {
                        Text("Clear ROM ZIP")
                    }
                }
            }

            vm.recoveryBusy?.let { busy ->
                Text(busy)
                val p = vm.recoveryProgress
                if (p != null && p.second > 0) {
                    LinearProgressIndicator(
                        progress = { (p.first.toFloat() / p.second.toFloat()).coerceIn(0f, 1f) },
                        modifier = Modifier.fillMaxWidth(),
                    )
                } else {
                    LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                }
            }
            vm.recoveryError?.let { Notice(it, Tone.BAD) }

            val pkg = vm.recoveryPackage
            if (pkg == null) {
                Text("No recovery ROM ZIP selected.")
            } else {
                KeyValue("File", pkg.label)
                KeyValue("Size", formatBytes(pkg.size))
                KeyValue("Format", pkg.format.name)
                KeyValue("SHA-256", pkg.sha256 ?: "(failed to compute)")
                KeyValue("Compatibility source", pkg.compatibility.source.name)
                KeyValue(
                    "Declared target device(s)",
                    pkg.compatibility.declaredDevices.sorted().joinToString(", ").ifEmpty { "(none declared)" },
                )
                pkg.compatibility.otaType?.let { KeyValue("OTA type", it) }
                pkg.compatibility.postBuild?.let { KeyValue("Post-build", it) }
                pkg.compatibility.postSecurityPatchLevel?.let { KeyValue("Security patch", it) }
                pkg.compatibility.preBuild?.let { KeyValue("Required base build (incremental)", it) }
                KeyValue("OTA certificate present", if (pkg.compatibility.hasOtaCert) "yes" else "no")

                if (pkg.compatibility.source == RecoveryCompatibilitySource.NONE || pkg.compatibility.declaredDevices.isEmpty()) {
                    Notice(
                        "Insufficient package compatibility evidence: this ZIP does not declare a target device in META-INF/com/android/metadata or updater-script.",
                        Tone.BAD,
                    )
                }
                pkg.problems.forEach { prob ->
                    Notice(
                        (if (prob.blocking) "BLOCKS SIDELOAD: " else "Note: ") + prob.message,
                        if (prob.blocking) Tone.BAD else Tone.WARN,
                    )
                }

                OutlinedTextField(
                    value = vm.sideloadChecksumInput,
                    onValueChange = { vm.sideloadChecksumInput = it },
                    label = { Text("Reference SHA-256 checksum (from vendor / ROM release page)") },
                    isError = vm.sideloadChecksumInputInvalid,
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                when (vm.sideloadChecksumState) {
                    ChecksumState.MATCHED -> StatusPill("SHA-256 MATCHES reference", Tone.OK)
                    ChecksumState.MISMATCH -> StatusPill("SHA-256 MISMATCH - sideload is blocked", Tone.BAD)
                    ChecksumState.NOT_PROVIDED -> StatusPill(
                        if (vm.sideloadChecksumInput.isBlank()) "NO REFERENCE SHA-256 PROVIDED" else "INVALID SHA-256 FORMAT",
                        Tone.WARN,
                    )
                }
            }
        }

        // 4. Sideload confirmations, preflight & execution
        val plan = vm.currentSideloadPlan()
        if (plan != null) {
            SectionCard("4. Compatibility gating & start ADB sideload") {
                plan.describe().forEach { Text(it, style = MaterialTheme.typography.bodySmall) }
                plan.problems.forEach { Notice(it, Tone.BAD) }

                val target = vm.recoverySnapshot?.effectiveTargetDevice
                Row(
                    Modifier.fillMaxWidth().padding(vertical = 2.dp),
                    verticalAlignment = Alignment.Top,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Checkbox(
                        checked = vm.sideloadTargetConfirmActive(),
                        onCheckedChange = { vm.setSideloadTargetConfirm(it) },
                        enabled = target != null,
                    )
                    Text(
                        "I confirm the connected recovery device is '${target ?: "?"}' and I intend to sideload '${plan.packageLabel}' (sha256 ${plan.zipSha256.take(12)}…).",
                        style = MaterialTheme.typography.bodyMedium,
                        modifier = Modifier.padding(top = 12.dp),
                    )
                }

                val canRun = vm.linkKind == LinkKind.ADB &&
                    !vm.running &&
                    plan.isExecutable &&
                    vm.recoveryVerdict is RecoveryIdentityVerdict.Verified &&
                    vm.sideloadTargetConfirmActive()

                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    OutlinedButton(
                        onClick = { vm.runSideloadPreflight() },
                        enabled = vm.linkKind == LinkKind.ADB && !vm.running,
                    ) {
                        Text("Check sideload readiness (dry run)")
                    }
                    DestructiveButton(
                        text = "Review and start ADB sideload...",
                        enabled = canRun,
                        onClick = { showConfirmDialog = true },
                    )
                }

                vm.sideloadPreflight?.let { decision ->
                    when (decision) {
                        SafetyDecision.Allowed -> Notice("Preflight passed: SideloadSafetyPolicy allows this sideload right now.", Tone.OK)
                        is SafetyDecision.Refused -> {
                            Notice("Preflight REFUSED by SideloadSafetyPolicy:", Tone.BAD)
                            decision.violations.forEach { v ->
                                Text("- [${v.code}] ${v.message}", style = MaterialTheme.typography.bodySmall)
                            }
                        }
                    }
                }
            }
        }

        if (showConfirmDialog && plan != null) {
            val target = vm.recoverySnapshot?.effectiveTargetDevice
            AlertDialog(
                onDismissRequest = { showConfirmDialog = false },
                title = { Text("Start Recovery ADB Sideload?") },
                text = {
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text("Target device: '${target ?: "?"}' (state: ${vm.adbConnectionState.name.lowercase()})")
                        Text("Profile: ${vm.selectedProfile?.marketingName ?: "none"}")
                        plan.describe().forEach { Text(it, style = MaterialTheme.typography.bodySmall) }
                        Text(
                            "Keep the OTG cable connected and stay in this app while blocks are transferred and recovery installs the package.",
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                },
                confirmButton = {
                    TextButton(
                        onClick = {
                            showConfirmDialog = false
                            vm.runSideload()
                            onOpenConsole()
                        },
                    ) { Text("Start sideload") }
                },
                dismissButton = {
                    TextButton(onClick = { showConfirmDialog = false }) { Text("Cancel") }
                },
            )
        }
    }
}
