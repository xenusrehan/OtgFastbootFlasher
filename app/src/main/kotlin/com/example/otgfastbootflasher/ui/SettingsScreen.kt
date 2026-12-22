@file:OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)

package com.example.otgfastbootflasher.ui

import android.net.Uri
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.example.otgfastbootflasher.BuildConfig
import com.example.otgfastbootflasher.AppViewModel

@Composable
fun SettingsScreen(vm: AppViewModel) {
    val context = LocalContext.current
    var tempBytes by remember { mutableStateOf(vm.temporaryBytes()) }

    val exportLauncher = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("text/plain")) { uri: Uri? ->
        if (uri != null) {
            try {
                context.contentResolver.openOutputStream(uri)?.use { it.write(vm.exportText().toByteArray(Charsets.UTF_8)) }
            } catch (e: Exception) {
                vm.errorMessage = "Could not save the log: ${e.message}"
            }
        }
    }
    val importProfileLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? -> if (uri != null) vm.importProfile(uri) }

    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        ScreenTitle("Settings and diagnostics")

        SectionCard("Appearance") {
            val dynamicSupported = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Switch(
                    checked = vm.useDynamicColor && dynamicSupported,
                    onCheckedChange = { vm.updateUseDynamicColor(it) },
                    enabled = dynamicSupported,
                )
                Text("Use wallpaper colours (Material You)")
            }
            Text(
                if (dynamicSupported) {
                    "The app colours follow your wallpaper, and light or dark follows Android. Status colours (green, amber, red) stay fixed so a warning never looks like a success."
                } else {
                    "Wallpaper colours need Android 12 or newer. This device uses the built-in blue palette."
                },
                style = MaterialTheme.typography.bodySmall,
            )
        }

        SectionCard("Safety") {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Switch(checked = vm.requireChecksum, onCheckedChange = { vm.updateRequireChecksum(it) })
                Text("Require a matching reference checksum before flashing or sideloading")
            }
            if (!vm.requireChecksum) Notice("Checksum not required: a corrupted or tampered download is then caught only by the archive's own integrity data. A checksum you DO supply that does not match still blocks flashing and sideloading.", Tone.WARN)
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Switch(checked = vm.requireDeclaredSideloadDevice, onCheckedChange = { vm.updateRequireDeclaredSideloadDevice(it) })
                Text("Require ROM ZIP metadata to declare the target device before sideloading")
            }
            Text("Identity checks, partition allowlists, sideload permits, plan confirmation and the other safety rules cannot be switched off.", style = MaterialTheme.typography.bodySmall)
        }

        SectionCard("Privacy") {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Switch(checked = vm.revealSerial, onCheckedChange = { vm.revealSerial = it })
                Text("Show full serial numbers on screen")
            }
            Text("The app uses the network only to check for, and download, updates from GitHub (see App updates). Device identifiers, firmware and logs never leave this tablet unless you save a file yourself.", style = MaterialTheme.typography.bodySmall)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                OutlinedButton(onClick = { exportLauncher.launch("otg-flasher-log.txt") }) { Text("Save redacted log as file") }
                OutlinedButton(onClick = { vm.clearConsole() }) { Text("Clear log") }
                OutlinedButton(onClick = { vm.clearHistory() }) { Text("Clear history") }
            }
        }

        SectionCard("Device profiles") {
            vm.profiles.forEach { p ->
                Column {
                    Text("${p.marketingName}${p.model?.let { " — $it" } ?: " (${p.id})"}")
                    Text("Verification: ${if (p.isVerified) "VERIFIED" else "unverified"}; products: ${p.fastbootProducts.sorted().joinToString(", ")}", style = MaterialTheme.typography.bodySmall)
                    Text("Flash: ${p.flashAllowlist.sorted().joinToString(", ").ifEmpty { "none" }}; erase: ${p.eraseAllowlist.sorted().joinToString(", ").ifEmpty { "none" }}; unlock: ${p.allowUnlock}; slot change: ${p.allowSlotChange}; sideload: ${p.allowSideload}", style = MaterialTheme.typography.bodySmall)
                    p.evidence?.let { Text("Evidence: $it", style = MaterialTheme.typography.bodySmall) }
                    p.notes?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
                    if (vm.isImportedProfile(p.id)) OutlinedButton(onClick = { vm.removeImportedProfile(p.id) }) { Text("Remove imported profile") }
                }
            }
            vm.profileErrors.forEach { Notice(it, Tone.BAD) }
            OutlinedButton(onClick = { importProfileLauncher.launch(arrayOf("*/*")) }) { Text("Import a profile file") }
            Text("A profile marked 'verified' enables the actions it lists. This app cannot check that its evidence is true: only import profiles you have verified yourself against the phone's documentation.", style = MaterialTheme.typography.bodySmall)
        }

        UpdateCard(vm)

        SectionCard("Storage") {
            Text("Temporary firmware copies: ${formatBytes(tempBytes)}")
            OutlinedButton(onClick = { vm.clearTemporaryFiles(); tempBytes = vm.temporaryBytes() }) { Text("Clear temporary files") }
        }

        SectionCard("About") {
            KeyValue("Application id", context.packageName)
            KeyValue("Version", "${BuildConfig.VERSION_NAME} (CPH2661 restore & terminal hardware-tested)")
            Text("See THIRD_PARTY_NOTICES.md and KNOWN_LIMITATIONS.md in the source project. Built-in verified profiles are included for OnePlus Nord 4 (CPH2661/CPH2663) and Lenovo Idea Tab Pro / Xiaoxin Pad Pro 2025 / Moto Pad 60 Pro (TB373FU/TB375FC/XT2571-1); other devices can use an imported profile.", style = MaterialTheme.typography.bodySmall)
        }
    }
}
