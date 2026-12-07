@file:OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)

package com.example.otgfastbootflasher.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Switch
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
import com.example.otgfastbootflasher.core.operations.RebootTarget

/** Shown when a plan stopped at a step that can safely be repeated: continue exactly there, or give up. */
@Composable
fun PausedRunCard(vm: AppViewModel, onResumed: () -> Unit = {}) {
    val p = vm.pausedRun ?: return
    var confirm by remember { mutableStateOf(false) }
    val total = p.plan.steps.size
    val next = p.resume.nextIndex
    val needReplug = p.resume.requiresNewSession && vm.connectionNumber == p.resume.failedSessionId
    SectionCard("Paused: ${p.title}") {
        Notice("The run stopped: ${p.resume.reason}", Tone.WARN)
        Text("Steps already done: $next of $total. Resuming continues at step ${next + 1}: ${p.plan.describe().getOrNull(next) ?: "?"}")
        if (needReplug) {
            Notice(
                "The connection broke in the middle of a transfer. Unplug and re-plug the cable (try another cable or port), let the phone reconnect in the same mode, then resume.",
                Tone.BAD,
            )
        }
        Text(
            "Resuming checks that it is the same phone in the same mode, re-checks its identity, and asks the safety policy about every remaining step again. The step that stopped is sent again from its beginning; steps that already finished are not repeated.",
            style = MaterialTheme.typography.bodySmall,
        )
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Button(onClick = { confirm = true }, enabled = vm.linkKind == LinkKind.FASTBOOT && !vm.running && !needReplug) { Text("Resume from step ${next + 1}") }
            OutlinedButton(onClick = { vm.discardPausedRun() }, enabled = !vm.running) { Text("Discard") }
        }
        if (vm.linkKind != LinkKind.FASTBOOT) Text("Reconnect the phone in Fastboot mode to resume.", style = MaterialTheme.typography.bodySmall)
    }
    if (confirm) {
        AlertDialog(
            onDismissRequest = { confirm = false },
            title = { Text("Resume this plan?") },
            text = { Text("Continue '${p.title}' at step ${next + 1} of $total. The confirmations you gave for this exact plan are reused; nothing else is added.") },
            confirmButton = { TextButton(onClick = { confirm = false; vm.resumePausedRun(); onResumed() }) { Text("Resume") } },
            dismissButton = { TextButton(onClick = { confirm = false }) { Text("Cancel") } },
        )
    }
}

/** After a finished stock restore or data wipe: the user decides what happens next. Nothing happens by itself. */
@Composable
fun FinishCard(vm: AppViewModel, onOpenPlan: () -> Unit) {
    val kind = vm.finishFor ?: return
    if (vm.running || vm.linkKind != LinkKind.FASTBOOT) return
    val firmwarePending = kind == PlanKind.RESTORE && vm.snapshot?.mode == DeviceMode.FASTBOOTD &&
        vm.currentRestoreBundle()?.firmwareItems?.isNotEmpty() == true
    SectionCard(if (kind == PlanKind.WIPE) "Data deleted. What next?" else "Flashing finished. What next?") {
        if (kind == PlanKind.RESTORE) {
            Text(
                "Coming from a custom ROM, the old data usually cannot be read by stock Android. If you boot without deleting it, the phone may bootloop or ask for a password that no longer works. Deleting data erases everything on the phone's internal storage.",
                style = MaterialTheme.typography.bodySmall,
            )
            if (firmwarePending) {
                Notice("This package also contains radio firmware (modem, DSP, Bluetooth). It can only be flashed from the bootloader's fastboot: reboot to the bootloader, then run Phase 3.", Tone.NEUTRAL)
            }
        } else {
            Text("Choose how to start the phone now. Nothing is sent until you press a button.", style = MaterialTheme.typography.bodySmall)
        }
        Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            if (firmwarePending) Button(onClick = { vm.fastbootRebootTo(RebootTarget.BOOTLOADER) }) { Text("Reboot to bootloader (Phase 3)") }
            if (kind == PlanKind.RESTORE || kind == PlanKind.PORT_ROM) DestructiveButton("Delete all data...", true) { vm.startDataWipeFlow(); onOpenPlan() }
            Button(onClick = { vm.fastbootRebootTo(RebootTarget.NORMAL) }) { Text("Reboot to system") }
            OutlinedButton(onClick = { vm.fastbootRebootTo(RebootTarget.RECOVERY) }) { Text("Reboot to recovery") }
            TextButton(onClick = { vm.dismissFinishCard() }) { Text("Do nothing") }
        }
    }
}

@Composable
fun CableTestCard(vm: AppViewModel) {
    SectionCard("Cable test") {
        Text(
            "Sends 256 MiB of test data into the phone's memory and checks that every transfer completes. Nothing is written to the phone's storage. It catches a cable or port that stalls or disconnects under load; it cannot prove that the data arrived intact (Fastboot has no checksum for downloads).",
            style = MaterialTheme.typography.bodySmall,
        )
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Switch(checked = vm.cableTestBeforeRestore, onCheckedChange = { vm.updateCableTestBeforeRestore(it) })
            Text("Run it automatically before a stock restore (once per USB connection)")
        }
        Button(onClick = { vm.runCableTest() }, enabled = vm.linkKind == LinkKind.FASTBOOT && !vm.running) { Text("Test cable now") }
        vm.cableTestResult?.let { r ->
            val at = vm.cableTestAtMs?.let { " (${formatTime(it)})" }.orEmpty()
            when {
                r.passed -> {
                    val avg = r.averageMbPerSecond
                    val slow = r.slowestMbPerSecond
                    val text = "PASSED$at: ${"%.1f".format(avg ?: 0.0)} MB/s on average, slowest piece ${"%.1f".format(slow ?: 0.0)} MB/s"
                    StatusPill(text, if ((avg ?: 0.0) < 8.0) Tone.WARN else Tone.OK)
                    if ((avg ?: 0.0) < 8.0) Text("The link works but is slow; a full restore will take a long time. A shorter cable or another port may be faster.", style = MaterialTheme.typography.bodySmall)
                }
                r.cancelled -> StatusPill("CANCELLED$at", Tone.WARN)
                else -> {
                    StatusPill("FAILED$at", Tone.BAD)
                    Text(r.failure ?: "Unknown problem", style = MaterialTheme.typography.bodySmall)
                }
            }
        }
    }
}
