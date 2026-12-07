package com.example.otgfastbootflasher.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.FilterChip
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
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
import com.example.otgfastbootflasher.core.adb.AdbConnectionState
import com.example.otgfastbootflasher.core.adb.DebloatSafety
import com.example.otgfastbootflasher.core.adb.InstalledAppEntry
import com.example.otgfastbootflasher.core.adb.PackageInstallState

private enum class DebloatFilter(val label: String) {
    RECOMMENDED("Recommended"),
    ADVANCED("Advanced"),
    EXPERT("Expert"),
    UNKNOWN("Unlisted"),
    REMOVED("Removed / Disabled"),
    ALL("All"),
}

private data class PendingDebloatAction(val entry: InstalledAppEntry, val isDisable: Boolean)

@Composable
fun DebloaterScreen(vm: AppViewModel) {
    var query by remember { mutableStateOf("") }
    var filter by remember { mutableStateOf(DebloatFilter.RECOMMENDED) }
    var showDangerous by remember { mutableStateOf(false) }
    var pending by remember { mutableStateOf<PendingDebloatAction?>(null) }
    var dangerAck by remember { mutableStateOf(false) }

    val adbReady = vm.linkKind == LinkKind.ADB && vm.adbConnectionState == AdbConnectionState.DEVICE

    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        ScreenTitle("ADB Universal Debloater")

        SectionCard("Connection & Controls") {
            if (!adbReady) {
                Notice(
                    "Connect a booted Android phone with USB Debugging enabled (ADB device mode). Debloating uses user-0 commands that do not modify /system, and Restore undoes them. Packages marked DANGEROUS can still bootloop the phone.",
                    Tone.WARN,
                )
            } else {
                StatusPill("ADB connected (OS mode) — ready to scan or debloat", Tone.OK)
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                Button(
                    onClick = { vm.loadDebloatApps() },
                    enabled = adbReady && !vm.debloatLoading && vm.debloatBusyPkg == null && !vm.running,
                ) { Text(if (vm.debloatLoading) "Scanning..." else if (vm.debloatApps.isEmpty()) "Load apps from phone" else "Refresh apps") }
                if (vm.debloatApps.isNotEmpty()) {
                    Text("${vm.debloatApps.size} packages loaded", style = MaterialTheme.typography.bodySmall)
                }
            }
            AnimatedVisibility(
                visible = vm.debloatLoading || vm.debloatBusyPkg != null,
                enter = expandVertically() + fadeIn(),
                exit = shrinkVertically() + fadeOut(),
            ) {
                LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
            }
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Switch(checked = showDangerous, onCheckedChange = { showDangerous = it })
                Text("Show DANGEROUS core system packages (can bootloop if removed)")
            }
        }

        if (vm.debloatApps.isNotEmpty()) {
            SectionCard("Search & Filter") {
                OutlinedTextField(
                    value = query,
                    onValueChange = { query = it },
                    label = { Text("Search by app name, package name, or vendor") },
                    placeholder = { Text("e.g. HeyTap, Facebook, Google Meet, com.oplus.games") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    DebloatFilter.entries.forEach { f ->
                        FilterChip(selected = filter == f, onClick = { filter = f }, label = { Text(f.label) })
                    }
                }
            }

            val q = query.trim().lowercase()
            val visible = vm.debloatApps.filter { app ->
                if (app.safety == DebloatSafety.UNSAFE && !showDangerous) return@filter false
                val matchesFilter = when (filter) {
                    DebloatFilter.RECOMMENDED -> app.safety == DebloatSafety.RECOMMENDED && app.state == PackageInstallState.ENABLED
                    DebloatFilter.ADVANCED -> app.safety == DebloatSafety.ADVANCED && app.state == PackageInstallState.ENABLED
                    DebloatFilter.EXPERT -> app.safety == DebloatSafety.EXPERT && app.state == PackageInstallState.ENABLED
                    DebloatFilter.UNKNOWN -> app.safety == DebloatSafety.UNKNOWN && app.state == PackageInstallState.ENABLED
                    DebloatFilter.REMOVED -> app.state != PackageInstallState.ENABLED
                    DebloatFilter.ALL -> true
                }
                if (!matchesFilter) return@filter false
                if (q.isEmpty()) true
                else app.appName.lowercase().contains(q) || app.packageName.lowercase().contains(q) || app.vendor.lowercase().contains(q)
            }

            Text("Showing ${minOf(visible.size, 150)} of ${visible.size} matching app(s)", style = MaterialTheme.typography.bodySmall)

            visible.take(150).forEach { app ->
                SectionCard(app.appName) {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                        val tone = when (app.safety) {
                            DebloatSafety.RECOMMENDED -> Tone.OK
                            DebloatSafety.ADVANCED, DebloatSafety.UNKNOWN -> Tone.NEUTRAL
                            DebloatSafety.EXPERT -> Tone.WARN
                            DebloatSafety.UNSAFE -> Tone.BAD
                        }
                        StatusPill(app.safety.label, tone)
                        StatusPill(app.state.label, if (app.state == PackageInstallState.ENABLED) Tone.NEUTRAL else Tone.WARN)
                        Text(app.vendor, style = MaterialTheme.typography.bodySmall)
                    }
                    Mono(app.packageName)
                    if (app.safety == DebloatSafety.UNSAFE) {
                        Notice(app.description, Tone.BAD)
                    } else {
                        Text(app.description, style = MaterialTheme.typography.bodySmall)
                    }
                    val busy = vm.debloatBusyPkg != null || vm.debloatLoading || vm.running
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        if (app.state == PackageInstallState.ENABLED) {
                            if (app.safety == DebloatSafety.UNSAFE || app.safety == DebloatSafety.EXPERT) {
                                DestructiveButton("Uninstall (User 0)", enabled = adbReady && !busy) {
                                    dangerAck = false
                                    pending = PendingDebloatAction(app, isDisable = false)
                                }
                            } else {
                                Button(
                                    onClick = { dangerAck = false; pending = PendingDebloatAction(app, isDisable = false) },
                                    enabled = adbReady && !busy,
                                ) { Text("Uninstall (User 0)") }
                            }
                            OutlinedButton(
                                onClick = { dangerAck = false; pending = PendingDebloatAction(app, isDisable = true) },
                                enabled = adbReady && !busy,
                            ) { Text("Disable") }
                        } else {
                            Button(
                                onClick = { vm.debloatRestore(app) },
                                enabled = adbReady && !busy,
                            ) { Text("Restore") }
                        }
                    }
                }
            }
        }

        if (vm.debloatLog.isNotEmpty()) {
            SectionCard("Debloater activity") {
                vm.debloatLog.take(20).forEach { Mono(it) }
            }
        }
    }

    pending?.let { act ->
        val app = act.entry
        val isDangerous = app.safety == DebloatSafety.UNSAFE
        val verb = if (act.isDisable) "Disable" else "Uninstall for User 0"
        AlertDialog(
            onDismissRequest = { pending = null },
            title = { Text(if (isDangerous) "DANGEROUS SYSTEM APP" else "$verb: ${app.appName}") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("${app.appName} (${app.packageName})")
                    if (isDangerous) {
                        Notice(app.description, Tone.BAD)
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Checkbox(checked = dangerAck, onCheckedChange = { dangerAck = it })
                            Text("I understand removing this package can break or bootloop the phone.", style = MaterialTheme.typography.bodySmall)
                        }
                    } else {
                        Text(app.description, style = MaterialTheme.typography.bodySmall)
                        Text("This runs on User 0 only without modifying /system and can be undone anytime via Restore.", style = MaterialTheme.typography.bodySmall)
                    }
                }
            },
            confirmButton = {
                TextButton(
                    enabled = !isDangerous || dangerAck,
                    onClick = {
                        pending = null
                        if (act.isDisable) vm.debloatDisable(app) else vm.debloatUninstall(app)
                    },
                ) { Text(if (isDangerous) "Remove anyway" else verb) }
            },
            dismissButton = {
                TextButton(onClick = { pending = null }) { Text("Cancel") }
            },
        )
    }
}
