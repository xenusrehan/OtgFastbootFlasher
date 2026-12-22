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
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.example.otgfastbootflasher.AppViewModel
import com.example.otgfastbootflasher.core.firmware.ChecksumState
import com.example.otgfastbootflasher.core.firmware.CompatibilitySource
import com.example.otgfastbootflasher.core.firmware.Integrity

@Composable
fun FirmwareScreen(vm: AppViewModel) {
    val pickImage = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? -> if (uri != null) vm.importImage(uri) }
    val pickZip = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? -> if (uri != null) vm.importZip(uri) }
    val pickFolder = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri: Uri? -> if (uri != null) vm.importFolder(uri) }

    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        ScreenTitle("Firmware selection")
        Notice("Selecting firmware only inspects it. Nothing is flashed, scripts inside packages are never run, and no package is trusted just because it is a ZIP.", Tone.NEUTRAL)

        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            OutlinedButton(onClick = { pickImage.launch(arrayOf("*/*")) }, enabled = !vm.running && vm.firmwareBusy == null) { Text("Select image (.img)") }
            OutlinedButton(onClick = { pickZip.launch(arrayOf("application/zip", "application/octet-stream", "*/*")) }, enabled = !vm.running && vm.firmwareBusy == null) { Text("Select ZIP") }
            OutlinedButton(onClick = { pickFolder.launch(null) }, enabled = !vm.running && vm.firmwareBusy == null) { Text("Select folder") }
        }

        vm.firmwareBusy?.let { busy ->
            SectionCard("Working...") {
                Text(busy)
                val p = vm.firmwareProgress
                if (p != null && p.second > 0) LinearProgressIndicator(progress = { (p.first.toFloat() / p.second.toFloat()).coerceIn(0f, 1f) }, modifier = Modifier.fillMaxWidth())
                else LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
            }
        }
        vm.firmwareError?.let { Notice(it, Tone.BAD) }

        val pkg = vm.firmware ?: run {
            Text("No firmware selected.")
            return@Column
        }

        SectionCard("Package: ${pkg.label}") {
            KeyValue("Kind", pkg.kind.name.lowercase().replace('_', ' '))
            KeyValue("Images", pkg.images.size.toString())
            KeyValue("SHA-256", pkg.packageSha256 ?: "(not available for folders)")
            when (pkg.compatibility.source) {
                CompatibilitySource.NONE -> Notice("No manifest: you must confirm the target model and partitions yourself when planning a flash.", Tone.WARN)
                else -> {
                    KeyValue("Declares products", pkg.compatibility.declaredProducts.sorted().joinToString(", ").ifEmpty { "(none)" })
                    Text("A manifest is a claim made by whoever built the package. It is trusted only if the package also matches a checksum you obtained independently.", style = MaterialTheme.typography.bodySmall)
                    if (pkg.compatibility.unverifiableRequirements.isNotEmpty()) {
                        Notice("Requirements this app cannot check: ${pkg.compatibility.unverifiableRequirements.joinToString("; ")}", Tone.WARN)
                    }
                }
            }
            if (pkg.scatterFiles.isNotEmpty()) {
                KeyValue("MTK scatter / XML", pkg.scatterFiles.keys.sorted().joinToString(", "))
            }
            if (pkg.optionalRecoveryZips.isNotEmpty()) {
                KeyValue("Optional recovery ZIPs", pkg.optionalRecoveryZips.joinToString(", "))
            }
            if (pkg.ignoredExecutables.isNotEmpty()) Text("Ignored (never executed): ${pkg.ignoredExecutables.joinToString(", ")}", style = MaterialTheme.typography.bodySmall)
        }

        if (pkg.problems.isNotEmpty()) {
            SectionCard("Problems") {
                pkg.problems.forEach { Notice((if (it.blocking) "BLOCKS FLASHING: " else "Note: ") + it.message, if (it.blocking) Tone.BAD else Tone.WARN) }
            }
        }

        SectionCard("Images") {
            pkg.images.forEach { img ->
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Column(Modifier.weight(1f)) {
                        Text(img.name)
                        Mono("${formatBytes(img.size)}  sha256 ${img.sha256?.take(16) ?: "-"}...")
                    }
                    StatusPill(if (img.integrity == Integrity.INTACT) "INTACT" else "CORRUPT / UNVERIFIED", if (img.integrity == Integrity.INTACT) Tone.OK else Tone.BAD)
                }
            }
        }

        SectionCard("Reference checksum (optional)") {
            Text("Paste a SHA-256 you got from the vendor's own site, separately from this download.", style = MaterialTheme.typography.bodySmall)
            OutlinedTextField(
                value = vm.checksumInput,
                onValueChange = { vm.checksumInput = it },
                label = { Text("SHA-256") },
                isError = vm.checksumInputInvalid,
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
            when (vm.checksumState) {
                ChecksumState.MATCHED -> StatusPill("MATCHES the reference you supplied", Tone.OK)
                ChecksumState.MISMATCH -> StatusPill("DOES NOT MATCH - flashing is blocked", Tone.BAD)
                ChecksumState.NOT_PROVIDED -> StatusPill(if (vm.checksumInput.isBlank()) "NO REFERENCE PROVIDED" else if (pkg.packageSha256 == null) "NOTHING TO COMPARE (folder)" else "NOT A VALID SHA-256", Tone.WARN)
            }
            Text("A match shows the file is the one the reference describes. It proves authenticity only if the reference itself came from a source you trust.", style = MaterialTheme.typography.bodySmall)
        }

        OutlinedButton(onClick = { vm.clearFirmware() }, enabled = !vm.running) { Text("Remove firmware and temporary files") }
    }
}
