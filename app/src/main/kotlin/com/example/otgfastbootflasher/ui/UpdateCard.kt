package com.example.otgfastbootflasher.ui

import android.content.ActivityNotFoundException
import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.example.otgfastbootflasher.AppViewModel
import com.example.otgfastbootflasher.BuildConfig
import com.example.otgfastbootflasher.core.update.UpdateStatus

/** Shown at the top of the Dashboard only when a newer build has been published. */
@Composable
fun UpdateBanner(vm: AppViewModel) {
    val st = vm.updateStatus
    if (st is UpdateStatus.Available && st.comparable) {
        Notice("Update available: build ${st.build}${st.versionName?.let { " ($it)" } ?: ""}. Open Settings and diagnostics, then App updates.", Tone.WARN)
    }
}

@Composable
fun UpdateCard(vm: AppViewModel) {
    val context = LocalContext.current
    fun open(url: String) {
        try {
            context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
        } catch (e: ActivityNotFoundException) {
            vm.errorMessage = "No app on this tablet can open $url"
        }
    }

    SectionCard("App updates") {
        KeyValue("Installed", BuildConfig.VERSION_NAME)
        if (!vm.updatesConfigured) {
            Notice("Update checks are off for this build: it was not built by GitHub Actions, so it does not know which repository to ask.", Tone.NEUTRAL)
        } else {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Switch(checked = vm.autoCheckUpdates, onCheckedChange = { vm.updateAutoCheck(it) })
                Text("Check for a new version when the app starts")
            }
            OutlinedButton(onClick = { vm.checkForUpdates(manual = true) }, enabled = !vm.updateChecking) {
                Text(if (vm.updateChecking) "Checking..." else "Check for updates now")
            }
            vm.updateMessage?.let { Notice(it, Tone.BAD) }
            when (val st = vm.updateStatus) {
                null -> Unit
                UpdateStatus.UpToDate -> StatusPill("UP TO DATE", Tone.OK)
                is UpdateStatus.Problem -> Notice(st.message, Tone.BAD)
                is UpdateStatus.Available -> {
                    StatusPill("NEW BUILD AVAILABLE", Tone.WARN)
                    KeyValue("Build", "${st.build}${st.versionName?.let { " ($it)" } ?: ""}")
                    st.commit?.let { KeyValue("Commit", it) }
                    KeyValue("File", st.asset.name)
                    if (st.asset.size > 0L) KeyValue("Size", formatBytes(st.asset.size))
                    st.sha256?.let { Text("SHA-256: $it", style = MaterialTheme.typography.bodySmall) }
                    if (!st.comparable) Notice("This build has no build number (it was not made by GitHub), so the app cannot tell whether the published one is newer.", Tone.WARN)
                    if (st.notes.isNotBlank()) Text(st.notes, style = MaterialTheme.typography.bodySmall)
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(onClick = { open(st.asset.url) }) { Text("Download") }
                        st.pageUrl?.let { page -> OutlinedButton(onClick = { open(page) }) { Text("Release page") } }
                    }
                    Text("The download opens in your browser. Android installs it only if it is signed with the same key as this app, then asks you to confirm.", style = MaterialTheme.typography.bodySmall)
                }
            }
        }
        Text("This is the only thing in the app that uses the network: one request to GitHub that sends no device, firmware or log data.", style = MaterialTheme.typography.bodySmall)
    }
}
