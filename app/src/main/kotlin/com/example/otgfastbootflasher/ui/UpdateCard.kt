@file:OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)

package com.example.otgfastbootflasher.ui

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Button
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
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.core.content.FileProvider
import com.example.otgfastbootflasher.AppViewModel
import com.example.otgfastbootflasher.R
import com.example.otgfastbootflasher.BuildConfig
import com.example.otgfastbootflasher.UpdateDownloadState
import com.example.otgfastbootflasher.core.update.UpdateStatus
import java.io.File

/** Shown at the top of the Dashboard only when a newer build has been published. */
@Composable
fun UpdateBanner(vm: AppViewModel) {
    val st = vm.updateStatus
    if (st is UpdateStatus.Available && st.comparable) {
        Notice("Update available: build ${st.build}${st.versionName?.let { " ($it)" } ?: ""}. Open Settings and diagnostics, then App updates.", Tone.WARN)
    }
}

private fun launchApkInstall(
    context: Context,
    apkFile: File,
    onNeedInstallPermission: () -> Unit,
    onError: (String) -> Unit,
) {
    if (!apkFile.isFile) {
        onError("The downloaded APK is no longer available. Please download it again.")
        return
    }
    if (!context.packageManager.canRequestPackageInstalls()) {
        try {
            val intent = Intent(
                Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                Uri.parse("package:${context.packageName}"),
            ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(intent)
            onNeedInstallPermission()
        } catch (_: ActivityNotFoundException) {
            onError("Enable 'Install unknown apps' for OTG Fastboot Flasher in Android Settings, then tap Install update again.")
        }
        return
    }
    try {
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.updateprovider", apkFile)
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "application/vnd.android.package-archive")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        context.startActivity(intent)
    } catch (e: Exception) {
        onError("Could not launch installer: ${e.message ?: e.javaClass.simpleName}")
    }
}

@Composable
fun UpdateCard(vm: AppViewModel) {
    val context = LocalContext.current
    var installHint by remember { mutableStateOf<String?>(null) }

    fun open(url: String) {
        try {
            context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
        } catch (_: ActivityNotFoundException) {
            vm.errorMessage = "No app on this device can open $url"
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
            OutlinedButton(
                onClick = { installHint = null; vm.checkForUpdates(manual = true) },
                enabled = !vm.updateChecking && vm.updateDownloadState !is UpdateDownloadState.Downloading,
            ) {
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

                    AnimatedContent(
                        targetState = vm.updateDownloadState,
                        transitionSpec = {
                            (fadeIn(tween(200, easing = FastOutSlowInEasing)) +
                                slideInVertically(tween(220, easing = FastOutSlowInEasing)) { it / 10 }) togetherWith
                                fadeOut(tween(140))
                        },
                        contentKey = { it::class },
                        label = "updateDownloadState",
                    ) { dlState ->
                        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            when (dlState) {
                                UpdateDownloadState.Idle -> {
                                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                        Button(onClick = { installHint = null; vm.downloadUpdate(st) }) {
                                            Text("Download update")
                                        }
                                        st.pageUrl?.let { page ->
                                            OutlinedButton(onClick = { open(page) }) { Text("Release page") }
                                        }
                                    }
                                }
                                is UpdateDownloadState.Downloading -> {
                                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                                        AppLottie(resId = R.raw.lottie_update_download, modifier = Modifier.size(48.dp))
                                        StatusPill("DOWNLOADING", Tone.WARN, live = true)
                                    }
                                    val frac = if (dlState.totalBytes > 0L) {
                                        (dlState.downloadedBytes.toDouble() / dlState.totalBytes.toDouble()).toFloat().coerceIn(0f, 1f)
                                    } else null
                                    SmoothProgressBar(frac)
                                    val progressLabel = if (dlState.totalBytes > 0L) {
                                        "${formatBytes(dlState.downloadedBytes)} / ${formatBytes(dlState.totalBytes)} (${((frac ?: 0f) * 100).toInt()}%)"
                                    } else {
                                        "${formatBytes(dlState.downloadedBytes)} downloaded..."
                                    }
                                    Text(progressLabel, style = MaterialTheme.typography.bodySmall)
                                    OutlinedButton(onClick = { vm.cancelUpdateDownload() }) { Text("Cancel") }
                                }
                                is UpdateDownloadState.ReadyToInstall -> {
                                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                                        if (dlState.verified) {
                                            AppLottie(resId = R.raw.lottie_flash_success, modifier = Modifier.size(48.dp), iterations = 1)
                                        }
                                        StatusPill(if (dlState.verified) "READY TO INSTALL" else "READY, NOT VERIFIED", if (dlState.verified) Tone.OK else Tone.WARN)
                                    }
                                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                        Button(
                                            onClick = {
                                                installHint = null
                                                launchApkInstall(
                                                    context = context,
                                                    apkFile = dlState.file,
                                                    onNeedInstallPermission = {
                                                        installHint = "Allow 'Install unknown apps' for OTG Fastboot Flasher, then return here and tap Install update again."
                                                    },
                                                    onError = { msg -> vm.errorMessage = msg },
                                                )
                                            },
                                        ) {
                                            Text("Install update")
                                        }
                                        OutlinedButton(onClick = { installHint = null; vm.downloadUpdate(st) }) {
                                            Text("Re-download")
                                        }
                                    }
                                    if (dlState.verified) {
                                        Text(
                                            "The file matches the SHA-256 published in the release notes. The downloaded APK is deleted automatically once installation completes.",
                                            style = MaterialTheme.typography.bodySmall,
                                        )
                                    } else {
                                        Notice("Not verified: this release published no SHA-256, so the file could not be checked. Android will still refuse an update that is not signed with the same key as the installed app.", Tone.WARN)
                                        Text("The downloaded APK is deleted automatically once installation completes.", style = MaterialTheme.typography.bodySmall)
                                    }
                                }
                                is UpdateDownloadState.Failed -> {
                                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                                        AppLottie(resId = R.raw.lottie_flash_error, modifier = Modifier.size(44.dp), iterations = 1)
                                        Notice(dlState.message, Tone.BAD, modifier = Modifier.weight(1f))
                                    }
                                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                        Button(onClick = { installHint = null; vm.downloadUpdate(st) }) {
                                            Text("Retry download")
                                        }
                                        st.pageUrl?.let { page ->
                                            OutlinedButton(onClick = { open(page) }) { Text("Release page") }
                                        }
                                    }
                                }
                            }
                        }
                    }

                    installHint?.let { Notice(it, Tone.WARN) { installHint = null } }
                    Text(
                        "Updates are downloaded directly from GitHub Releases, checked against the SHA-256 in the release notes when there is one, and installed via Android's package installer, which only accepts an update signed with the same key.",
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
            }
        }
        Text("This is the only thing in the app that uses the network: checking and downloading signed releases from GitHub with no device, firmware or log data sent.", style = MaterialTheme.typography.bodySmall)
    }
}
