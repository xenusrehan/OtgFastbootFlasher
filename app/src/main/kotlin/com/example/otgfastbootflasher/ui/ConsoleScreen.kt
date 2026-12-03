package com.example.otgfastbootflasher.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.example.otgfastbootflasher.AppViewModel
import com.example.otgfastbootflasher.LinkKind
import com.example.otgfastbootflasher.core.operations.OverallStatus
import com.example.otgfastbootflasher.core.operations.StepStatus

@Composable
fun ConsoleScreen(vm: AppViewModel, onOpenPlan: () -> Unit = {}) {
    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        ScreenTitle("Flashing console")
        PausedRunCard(vm)
        FinishCard(vm, onOpenPlan)

        SectionCard(if (vm.running) "Running: ${vm.runTitle}" else "Status") {
            if (vm.running) {
                Text(vm.phase)
                val p = vm.progress
                if (p != null && p.second > 0) {
                    LinearProgressIndicator(progress = { (p.first.toFloat() / p.second.toFloat()).coerceIn(0f, 1f) }, modifier = Modifier.fillMaxWidth())
                    Text("${formatBytes(p.first)} of ${formatBytes(p.second)} (measured from real USB transfer activity)", style = MaterialTheme.typography.bodySmall)
                } else {
                    LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                }
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    OutlinedButton(onClick = { vm.cancel() }, enabled = vm.cancellable) { Text("Stop") }
                    if (!vm.cancellable) Text("Cancelling is no longer safe: the command has been sent to the phone.", style = MaterialTheme.typography.bodySmall, modifier = Modifier.weight(1f))
                }
                Text("Stop pauses the plan at a safe point; if it can be continued, a Resume button appears.", style = MaterialTheme.typography.bodySmall)
                Notice("Keep the cable connected and stay in this app.", Tone.WARN)
            } else {
                Text("No operation is running.")
            }
        }

        vm.lastReport?.let { r ->
            SectionCard("Last Fastboot result") {
                when (r.overall) {
                    OverallStatus.SUCCEEDED -> StatusPill("SUCCEEDED - every step acknowledged and checked", Tone.OK)
                    OverallStatus.BLOCKED -> StatusPill("BLOCKED by the safety policy - nothing was sent", Tone.WARN)
                    OverallStatus.CANCELLED -> StatusPill("STOPPED - can be resumed if a Resume button is shown above", Tone.WARN)
                    OverallStatus.UNCONFIRMED -> StatusPill("UNCONFIRMED - result unknown, check the phone", Tone.BAD)
                    OverallStatus.FAILED -> StatusPill("FAILED", Tone.BAD)
                }
                r.outcomes.forEachIndexed { i, o ->
                    Text("${i + 1}. ${o.step.canonical().substringBefore('|')}: ${o.status} - ${o.message}")
                    if (o.status == StepStatus.BLOCKED) o.violations.forEach { Text("   - ${it.message}", style = MaterialTheme.typography.bodySmall) }
                }
            }
        }

        vm.lastSideloadReport?.let { sr ->
            SectionCard("Last Recovery / ADB Sideload result") {
                when (sr.status) {
                    OverallStatus.SUCCEEDED -> StatusPill("SUCCEEDED - recovery reported DONEDONE", Tone.OK)
                    OverallStatus.BLOCKED -> StatusPill("BLOCKED by sideload safety policy - nothing was sent", Tone.WARN)
                    OverallStatus.CANCELLED -> StatusPill("CANCELLED", Tone.WARN)
                    OverallStatus.UNCONFIRMED -> StatusPill("UNCONFIRMED - check the recovery screen", Tone.BAD)
                    OverallStatus.FAILED -> StatusPill("FAILED", Tone.BAD)
                }
                Text(sr.message)
                KeyValue("Bytes transferred", "${formatBytes(sr.bytesSent)} (${sr.blocksSent} block(s))")
                sr.violations.forEach { Text("   - ${it.message}", style = MaterialTheme.typography.bodySmall) }
                if (sr.recoveryMessages.isNotEmpty()) {
                    Text("Recovery responses:", style = MaterialTheme.typography.bodySmall)
                    sr.recoveryMessages.forEach { Mono("  $it") }
                }
            }
        }

        if (vm.needReconnect) {
            // Not an error: after a reboot step the phone leaves the bus and the app reconnects by itself.
            Notice(
                if (vm.linkKind == LinkKind.NONE) {
                    "The phone is restarting or changing mode. The app reconnects by itself when it reappears; only replug the cable if it does not. Verify its identity again before doing anything else."
                } else {
                    "The phone has reconnected. Verify its identity again before doing anything else."
                },
                Tone.WARN,
            )
        }

        SectionCard("Log") {
            if (vm.consoleLines.isEmpty()) Text("Empty.")
            vm.consoleLines.takeLast(200).forEach { Mono(it) }
        }
    }
}
