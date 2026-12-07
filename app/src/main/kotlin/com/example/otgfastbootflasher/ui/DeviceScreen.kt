@file:OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)

package com.example.otgfastbootflasher.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.selection.selectable
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.dp
import com.example.otgfastbootflasher.AppViewModel
import com.example.otgfastbootflasher.LinkKind
import com.example.otgfastbootflasher.core.operations.RebootTarget
import com.example.otgfastbootflasher.core.safety.IdentityVerdict

@Composable
fun DeviceScreen(vm: AppViewModel) {
    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        ScreenTitle("Device information")

        if (vm.linkKind == LinkKind.NONE) {
            Notice("No device connected. Use the Connect screen first.", Tone.NEUTRAL)
            return@Column
        }

        Notice("Reading information and verifying identity are read-only. Nothing is written to the phone.", Tone.NEUTRAL)

        if (vm.linkKind == LinkKind.ADB) {
            AdbSection(vm)
            return@Column
        }

        Row(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
            OutlinedButton(onClick = { vm.refreshInfo() }, enabled = !vm.running && !vm.infoReading) {
                Text(if (vm.infoReading) "Reading..." else "Read device info")
            }
            // Without this a repeat read that returns the same values looks exactly like a tap that did nothing.
            vm.infoReadAtMs?.let { at ->
                val time = java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.US).format(java.util.Date(at))
                Text("Last read at $time", style = MaterialTheme.typography.bodySmall)
            }
        }

        SectionCard("What the device reports") {
            val s = vm.snapshot
            if (s == null) {
                Text("Not read yet.")
            } else {
                KeyValue("Mode", vm.currentMode)
                KeyValue("Product", s.product ?: "(not reported)")
                KeyValue("Variant", s.variant ?: "(not reported)")
                KeyValue("Serial", vm.displaySerial(s.serial))
                KeyValue("Bootloader", when (s.unlocked) { true -> "unlocked"; false -> "locked"; null -> "not reported" })
                KeyValue("Active slot", s.currentSlot ?: "(not reported)")
                KeyValue("Slot count", s.slotCount?.toString() ?: "(not reported)")
                KeyValue("Max download size", s.maxDownloadSize?.let { formatBytes(it) } ?: "(not reported)")
                KeyValue("Bootloader version", s.bootloaderVersion ?: "(not reported)")
                if (!s.consistent) Notice("Contradictory answers: ${s.inconsistencyReason}", Tone.BAD)
            }
        }

        SectionCard("Compatibility profile") {
            Text("Destructive actions need a profile whose identity has been independently verified. Choose the profile for the phone you intend to work on.", style = MaterialTheme.typography.bodySmall)
            vm.profiles.forEach { p ->
                Row(
                    Modifier.fillMaxWidth().selectable(selected = vm.selectedProfileId == p.id, onClick = { vm.selectedProfileId = p.id }, role = Role.RadioButton).padding(vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    RadioButton(selected = vm.selectedProfileId == p.id, onClick = null)
                    Column(Modifier.weight(1f)) {
                        Text("${p.marketingName}${p.model?.let { " ($it)" } ?: ""}")
                        Text("expects product: ${p.fastbootProducts.sorted().joinToString(", ")}", style = MaterialTheme.typography.bodySmall)
                    }
                    StatusPill(if (p.isVerified) "VERIFIED PROFILE" else "UNVERIFIED PROFILE", if (p.isVerified) Tone.OK else Tone.WARN)
                }
            }
            if (vm.profiles.isEmpty()) Text("No profiles available.")
            Button(onClick = { vm.verifyIdentity() }, enabled = !vm.running && vm.selectedProfile != null) { Text("Verify identity") }
        }

        val v = vm.verdict
        when (v) {
            is IdentityVerdict.Verified -> SectionCard("Result") {
                StatusPill("IDENTITY VERIFIED", Tone.OK)
                Text("The device matches '${v.identity.profile.marketingName}'. This holds only for this connection: a reconnect, reboot or mode change needs a new verification.")
                v.identity.profile.evidence?.let { Text("Profile evidence: $it", style = MaterialTheme.typography.bodySmall) }
            }
            is IdentityVerdict.NotVerified -> SectionCard("Result") {
                StatusPill("IDENTITY NOT VERIFIED - destructive actions stay disabled", Tone.BAD)
                v.violations.forEach { viol ->
                    Text(viol.message)
                    if (viol.expected != null || viol.detected != null) {
                        KeyValue("Expected", viol.expected ?: "-")
                        KeyValue("Detected", viol.detected ?: "-")
                    }
                }
            }
            null -> Unit
        }

        vm.snapshot?.varAllNote?.let { note ->
            Notice("getvar:all gave no variables: $note", Tone.WARN)
        }

        vm.snapshot?.rawVars?.takeIf { it.isNotEmpty() }?.let { raw ->
            val clipboard = LocalClipboardManager.current
            val sorted = raw.entries.sortedBy { it.key }
            SectionCard(if (vm.snapshot?.varAllNote == null) "All variables (getvar:all): ${sorted.size}" else "Variables asked for one by one: ${sorted.size}") {
                OutlinedButton(onClick = { clipboard.setText(AnnotatedString(sorted.joinToString("\n") { "${it.key}: ${it.value}" })) }) {
                    Text("Copy all ${sorted.size} variables")
                }
                // Every variable is shown: a FastbootD list is several hundred lines and the interesting ones (super
                // sizes, snapshot state) used to be cut off by an arbitrary 120-line limit.
                sorted.forEach { Mono("${it.key}: ${it.value}") }
            }
        }
    }
}

@Composable
private fun AdbSection(vm: AppViewModel) {
    SectionCard("ADB / Recovery connection") {
        KeyValue("Mode", vm.currentMode)
        vm.adbState?.let { Text(it) }
        if (vm.adbProps.isEmpty()) Text("No properties available.")
        vm.adbProps.entries.sortedBy { it.key }.forEach { KeyValue(it.key, it.value) }
        Text(
            "In Android OS mode, ADB properties are information only. For Recovery / ADB Sideload verification and ROM installation, open the 'Recovery / Sideload' screen.",
            style = MaterialTheme.typography.bodySmall,
        )
    }
    SectionCard("Reboot (non-destructive)") {
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            OutlinedButton(onClick = { vm.adbReboot(RebootTarget.NORMAL) }) { Text("Reboot") }
            OutlinedButton(onClick = { vm.adbReboot(RebootTarget.BOOTLOADER) }) { Text("Reboot to bootloader") }
            OutlinedButton(onClick = { vm.adbReboot(RebootTarget.FASTBOOTD) }) { Text("Reboot to FastbootD") }
            OutlinedButton(onClick = { vm.adbReboot(RebootTarget.RECOVERY) }) { Text("Reboot to Recovery") }
            OutlinedButton(onClick = { vm.adbReboot(RebootTarget.SIDELOAD) }) { Text("Reboot to Sideload") }
        }
    }
}
