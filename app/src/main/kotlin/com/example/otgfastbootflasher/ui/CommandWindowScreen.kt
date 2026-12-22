@file:OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)

package com.example.otgfastbootflasher.ui

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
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
import com.example.otgfastbootflasher.TerminalImageFile
import com.example.otgfastbootflasher.core.adb.AdbCommandParseResult
import com.example.otgfastbootflasher.core.adb.AdbCommandParser
import com.example.otgfastbootflasher.core.adb.ParsedAdbCommand
import com.example.otgfastbootflasher.core.fastboot.FastbootCommandParseResult
import com.example.otgfastbootflasher.core.fastboot.FastbootCommandParser
import com.example.otgfastbootflasher.core.fastboot.ParsedFastbootCommand
import com.example.otgfastbootflasher.core.fastboot.TerminalFlashGate
import com.example.otgfastbootflasher.core.firmware.VbmetaPatcher
import com.example.otgfastbootflasher.core.operations.OplusLockCheck
import com.example.otgfastbootflasher.core.operations.OplusLockStatus

private val FASTBOOT_QUICK_COMMANDS = listOf(
    "getvar current-slot",
    "getvar all",
    "fastboot flash ",
    "flashing get_unlock_ability",
    "flashing lock",
    "reboot bootloader",
    "reboot fastboot",
    "reboot recovery",
    "reboot",
)

private val ADB_QUICK_COMMANDS = listOf(
    "adb shell getprop ro.build.display.id",
    "adb logcat -b crash -d",
    "adb shell pm list packages -s",
    "adb reboot bootloader",
    "adb reboot fastboot",
    "adb reboot recovery",
    "adb reboot",
)

private sealed class PendingTerminalCommand {
    data class Fastboot(val cmd: ParsedFastbootCommand) : PendingTerminalCommand()
    data class FastbootFlash(val cmd: ParsedFastbootCommand, val image: TerminalImageFile, val overrideReason: String? = null) : PendingTerminalCommand()
    data class Adb(val cmd: ParsedAdbCommand) : PendingTerminalCommand()
}

@Composable
fun CommandWindowScreen(vm: AppViewModel) {
    var input by remember { mutableStateOf("") }
    var parseError by remember { mutableStateOf<String?>(null) }
    var pendingConfirm by remember { mutableStateOf<PendingTerminalCommand?>(null) }
    var pendingFlashAfterPick by remember { mutableStateOf<ParsedFastbootCommand?>(null) }
    var lockRegionChecked by remember { mutableStateOf(false) }
    var lockOplusChecked by remember { mutableStateOf(false) }
    var flashOverrideChecked by remember { mutableStateOf(false) }

    val pickTerminalImage = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
        val queued = pendingFlashAfterPick
        pendingFlashAfterPick = null
        if (uri != null) {
            vm.selectTerminalImage(uri) { img ->
                if (queued != null) {
                    val part = queued.flashPartition
                    if (part != null) {
                        when (val gate = FastbootCommandParser.evaluateTerminalFlash(part, vm.selectedProfile, vm.snapshot)) {
                            is TerminalFlashGate.Refused -> parseError = gate.reason
                            is TerminalFlashGate.AllowedByProfile -> {
                                flashOverrideChecked = false
                                pendingConfirm = PendingTerminalCommand.FastbootFlash(queued, img, overrideReason = null)
                            }
                            is TerminalFlashGate.RequiresOverride -> {
                                flashOverrideChecked = false
                                pendingConfirm = PendingTerminalCommand.FastbootFlash(queued, img, overrideReason = gate.reason)
                            }
                        }
                    }
                }
            }
        }
    }

    val connected = vm.linkKind == LinkKind.FASTBOOT || vm.linkKind == LinkKind.ADB

    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        ScreenTitle("ADB & Fastboot terminal")

        SectionCard("Command terminal") {
            Notice(
                "Runs direct ADB or Fastboot commands (including single-image 'fastboot flash <partition>') over USB OTG outside SafetyPolicy. Read-only queries run immediately; destructive commands ask for confirmation first.",
                Tone.WARN,
            )
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Switch(checked = vm.commandWindowEnabled, onCheckedChange = { vm.commandWindowEnabled = it })
                Text("Enable ADB & Fastboot command terminal")
            }
            when (vm.linkKind) {
                LinkKind.FASTBOOT -> {
                    val mode = vm.snapshot?.mode?.name ?: "connected"
                    val prod = vm.snapshot?.product ?: "unknown"
                    StatusPill("Fastboot mode: $mode ($prod)", Tone.OK, live = true)
                }
                LinkKind.ADB -> {
                    StatusPill("ADB mode: ${vm.adbConnectionState.name.lowercase()}", Tone.OK, live = true)
                }
                LinkKind.NONE -> {
                    Text("Connect a phone in ADB (USB Debugging), Fastboot, or FastbootD mode.", style = MaterialTheme.typography.bodySmall)
                }
            }
        }

        AnimatedVisibility(
            visible = vm.commandWindowEnabled,
            enter = expandVertically(
                animationSpec = spring(
                    dampingRatio = Spring.DampingRatioNoBouncy,
                    stiffness = Spring.StiffnessMediumLow,
                ),
            ) + fadeIn(tween(220)),
            exit = shrinkVertically(
                animationSpec = spring(
                    dampingRatio = Spring.DampingRatioNoBouncy,
                    stiffness = Spring.StiffnessMediumLow,
                ),
            ) + fadeOut(tween(160)),
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                SectionCard(if (vm.linkKind == LinkKind.ADB) "ADB command" else "Fastboot command") {
                    val hint = if (vm.linkKind == LinkKind.ADB) {
                        "e.g. adb shell getprop ro.build.display.id, adb logcat -b crash -d, adb reboot bootloader"
                    } else {
                        "e.g. fastboot flash my_preload_a, resize-logical-partition my_preload_a 469762048, getvar current-slot"
                    }
                    OutlinedTextField(
                        value = input,
                        onValueChange = { input = it; parseError = null },
                        label = { Text(if (vm.linkKind == LinkKind.ADB) "ADB command" else "Fastboot command") },
                        placeholder = { Text(hint) },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    parseError?.let { Notice(it, Tone.BAD) }
                    if (vm.linkKind != LinkKind.ADB) {
                        val img = vm.terminalImage
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                            OutlinedButton(
                                enabled = !vm.running && !vm.commandRunning,
                                onClick = {
                                    pendingFlashAfterPick = null
                                    pickTerminalImage.launch(arrayOf("*/*"))
                                },
                            ) { Text(if (img == null) "Pick .img file" else "Change .img") }
                            if (img != null) {
                                OutlinedButton(
                                    enabled = !vm.commandRunning,
                                    onClick = { vm.clearTerminalImage() },
                                ) { Text("Clear .img") }
                            }
                        }
                        if (img != null) {
                            val rawInfo = if (img.sparseRawBytes != null) {
                                "SPARSE · ${formatBytes(img.sizeBytes)} on disk · raw ${img.sparseRawBytes} bytes"
                            } else {
                                "RAW · ${formatBytes(img.sizeBytes)} (${img.sizeBytes} bytes)"
                            }
                            Notice("Selected image: ${img.name}\n$rawInfo", Tone.NEUTRAL)
                        }
                    }
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Button(
                            enabled = connected && !vm.running && !vm.commandRunning && input.isNotBlank(),
                            onClick = {
                                if (vm.linkKind == LinkKind.ADB) {
                                    when (val r = AdbCommandParser.parse(input)) {
                                        is AdbCommandParseResult.Invalid -> parseError = r.reason
                                        is AdbCommandParseResult.Valid -> {
                                            parseError = null
                                            if (r.command.isDestructive) pendingConfirm = PendingTerminalCommand.Adb(r.command)
                                            else vm.runAdbTerminalCommand(r.command)
                                        }
                                    }
                                } else {
                                    when (val r = FastbootCommandParser.parse(input)) {
                                        is FastbootCommandParseResult.Invalid -> parseError = r.reason
                                        is FastbootCommandParseResult.Valid -> {
                                            parseError = null
                                            val cmd = r.command
                                            val flashPart = cmd.flashPartition
                                            if (flashPart != null) {
                                                when (val gate = FastbootCommandParser.evaluateTerminalFlash(flashPart, vm.selectedProfile, vm.snapshot)) {
                                                    is TerminalFlashGate.Refused -> parseError = gate.reason
                                                    is TerminalFlashGate.AllowedByProfile, is TerminalFlashGate.RequiresOverride -> {
                                                        val chosen = vm.terminalImage
                                                        if (chosen != null) {
                                                            flashOverrideChecked = false
                                                            val ov = (gate as? TerminalFlashGate.RequiresOverride)?.reason
                                                            pendingConfirm = PendingTerminalCommand.FastbootFlash(cmd, chosen, overrideReason = ov)
                                                        } else {
                                                            pendingFlashAfterPick = cmd
                                                            pickTerminalImage.launch(arrayOf("*/*"))
                                                        }
                                                    }
                                                }
                                            } else if (cmd.isDestructive) {
                                                lockRegionChecked = false
                                                lockOplusChecked = false
                                                pendingConfirm = PendingTerminalCommand.Fastboot(cmd)
                                            } else {
                                                vm.runFastbootTerminalCommand(cmd)
                                            }
                                        }
                                    }
                                }
                            },
                        ) { Text(if (vm.commandRunning) "Running..." else "Run") }
                        if (vm.commandRunning && vm.commandCancellable) {
                            OutlinedButton(onClick = { vm.cancelTerminalFlash() }) { Text("Cancel") }
                        }
                        OutlinedButton(onClick = { input = ""; parseError = null }, enabled = input.isNotEmpty() && !vm.commandRunning) { Text("Clear input") }
                    }
                    if (vm.commandRunning) {
                        val prog = vm.commandTransferProgress
                        if (prog != null && prog.second > 0L) {
                            val frac = (prog.first.toDouble() / prog.second.toDouble()).toFloat().coerceIn(0f, 1f)
                            SmoothProgressBar(frac)
                            Text(
                                "Transferring: ${formatBytes(prog.first)} / ${formatBytes(prog.second)} (${(frac * 100).toInt()}%)",
                                style = MaterialTheme.typography.bodySmall,
                            )
                        } else {
                            SmoothProgressBar(null)
                        }
                    }

                    val quickList = if (vm.linkKind == LinkKind.ADB) ADB_QUICK_COMMANDS else FASTBOOT_QUICK_COMMANDS
                    Text("Quick fill (tap to insert, then press Run):", style = MaterialTheme.typography.bodySmall)
                    Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        quickList.forEach { q ->
                            AssistChip(onClick = { input = q; parseError = null }, label = { Text(q) })
                        }
                    }
                    if (vm.commandHistory.isNotEmpty()) {
                        Text("Recent:", style = MaterialTheme.typography.bodySmall)
                        Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            vm.commandHistory.forEach { h ->
                                AssistChip(onClick = { input = h; parseError = null }, label = { Text(h) })
                            }
                        }
                    }
                }

                SectionCard("Output") {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(onClick = { vm.clearCommandOutput() }, enabled = vm.commandOutput.isNotEmpty() && !vm.commandRunning) {
                            Text("Clear output")
                        }
                    }
                    if (vm.commandOutput.isEmpty()) {
                        Text("No commands run yet.")
                    } else {
                        vm.commandOutput.takeLast(300).forEach { Mono(it) }
                    }
                }
            }
        }
    }

    pendingConfirm?.let { pending ->
        val wireText = when (pending) {
            is PendingTerminalCommand.Fastboot -> pending.cmd.wireCommand
            is PendingTerminalCommand.FastbootFlash -> "flash:${pending.cmd.flashPartition} <- ${pending.image.name}"
            is PendingTerminalCommand.Adb -> pending.cmd.displayCommand
        }
        val warnText = when (pending) {
            is PendingTerminalCommand.Fastboot -> pending.cmd.warning
            is PendingTerminalCommand.FastbootFlash -> pending.cmd.warning
            is PendingTerminalCommand.Adb -> pending.cmd.warning
        }
        val isLock = pending is PendingTerminalCommand.Fastboot && pending.cmd.isBootloaderLock
        val isFlash = pending is PendingTerminalCommand.FastbootFlash
        val flashNeedsOverride = pending is PendingTerminalCommand.FastbootFlash && pending.overrideReason != null
        val lockStatus = if (isLock) OplusLockCheck.status(vm.lastOplusScan, vm.snapshot?.serial) else OplusLockStatus.Clean
        val lockNeedsOplusConfirm = isLock && lockStatus !is OplusLockStatus.Clean
        val detectedVariant = vm.snapshot?.variant?.takeIf { it.isNotBlank() && !it.equals("NA", ignoreCase = true) }
        val detectedProfile = vm.selectedProfile?.let { "${it.marketingName} (${it.model})" }
        AlertDialog(
            onDismissRequest = { pendingConfirm = null },
            title = {
                Text(
                    when {
                        isLock -> "REGION CHECK: Lock Bootloader?"
                        isFlash -> "Confirm custom image flash"
                        else -> "Confirm destructive command"
                    },
                )
            },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (isLock) {
                        Notice(
                            "Check your phone's exact region before locking!\n" +
                                "• India: CPH2661 (avalon) → must run official India (IN) OxygenOS\n" +
                                "• Global / EU (EEA): CPH2663 → must run official Global or EU OxygenOS\n" +
                                "Locking on a cross-region ROM or custom ROM can permanently brick the device.",
                            Tone.BAD,
                        )
                        if (detectedProfile != null || detectedVariant != null) {
                            Text(
                                "Detected: ${detectedProfile ?: "Unknown profile"}" +
                                    (if (detectedVariant != null) " · variant=$detectedVariant" else ""),
                                style = MaterialTheme.typography.bodySmall,
                            )
                        }
                        Text("Command to send:", style = MaterialTheme.typography.bodySmall)
                        Mono(wireText)
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Checkbox(checked = lockRegionChecked, onCheckedChange = { lockRegionChecked = it })
                            Text(
                                "I confirmed my phone's region (India CPH2661 vs. Global/EU CPH2663) matches the installed official stock ROM, and I have a backup (locking wipes all data).",
                                style = MaterialTheme.typography.bodySmall,
                            )
                        }
                        if (lockStatus is OplusLockStatus.Missing) {
                            Notice(
                                "Missing or placeholder factory partition(s) found in the last FastbootD scan of this phone: ${lockStatus.partitions.joinToString()}. " +
                                    "Locking without genuine factory images can break stock Camera and Play Store certification.",
                                Tone.BAD,
                            )
                        } else if (lockStatus is OplusLockStatus.StubInstalled) {
                            Notice(
                                "The built-in my_preload stub is installed on this phone. It comes from another OnePlus model and has " +
                                    "NOT been tested with a locked bootloader. If this phone's verified boot rejects it, locking can leave " +
                                    "the phone unable to boot. For a model-exact match, flash your own model's genuine my_company and " +
                                    "my_preload first (Terminal tab), or keep the bootloader unlocked.",
                                Tone.BAD,
                            )
                        } else if (lockStatus is OplusLockStatus.NotScanned) {
                            Notice(
                                "No FastbootD scan of this phone in this app session, so my_company and my_preload were NOT checked " +
                                    "(Bootloader mode cannot inspect 'super' logical partitions). If you came from a custom ROM, boot to FastbootD, " +
                                    "refresh device info and confirm genuine my_company and my_preload are installed before locking.",
                                Tone.BAD,
                            )
                        }
                        if (lockNeedsOplusConfirm) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Checkbox(checked = lockOplusChecked, onCheckedChange = { lockOplusChecked = it })
                                Text(
                                    "I understand my_company / my_preload are not confirmed genuine for this model and still want to lock.",
                                    style = MaterialTheme.typography.bodySmall,
                                )
                            }
                        }
                    } else if (pending is PendingTerminalCommand.FastbootFlash) {
                        Text("Flash this image directly to the device?")
                        Mono(wireText)
                        val sizeLine = if (pending.image.sparseRawBytes != null) {
                            "File: ${pending.image.name} (${formatBytes(pending.image.sizeBytes)} sparse -> ${pending.image.sparseRawBytes} bytes raw)"
                        } else {
                            "File: ${pending.image.name} (${formatBytes(pending.image.sizeBytes)} / ${pending.image.sizeBytes} bytes raw)"
                        }
                        Text(sizeLine, style = MaterialTheme.typography.bodySmall)
                        val avbFlags = VbmetaPatcher.formatFlags(pending.cmd.disableVerity, pending.cmd.disableVerification)
                        if (avbFlags.isNotEmpty()) {
                            Notice("AVB flags enabled: $avbFlags (header patched in memory before flashing; original file untouched).", Tone.WARN)
                        }
                        if (pending.overrideReason != null) {
                            Notice(pending.overrideReason, Tone.BAD)
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Checkbox(checked = flashOverrideChecked, onCheckedChange = { flashOverrideChecked = it })
                                Text(
                                    "I confirmed this partition and image match my device and want to override.",
                                    style = MaterialTheme.typography.bodySmall,
                                )
                            }
                        }
                        warnText?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
                    } else {
                        Text("Send this command directly to the device?")
                        Mono(wireText)
                        warnText?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
                    }
                }
            },
            confirmButton = {
                TextButton(
                    enabled = (!isLock || (lockRegionChecked && (!lockNeedsOplusConfirm || lockOplusChecked))) &&
                        (!flashNeedsOverride || flashOverrideChecked),
                    onClick = {
                        pendingConfirm = null
                        when (pending) {
                            is PendingTerminalCommand.Fastboot -> vm.runFastbootTerminalCommand(pending.cmd)
                            is PendingTerminalCommand.FastbootFlash -> vm.runFastbootTerminalFlash(
                                pending.cmd,
                                pending.image,
                                overrideConfirmed = pending.overrideReason != null && flashOverrideChecked,
                            )
                            is PendingTerminalCommand.Adb -> vm.runAdbTerminalCommand(pending.cmd)
                        }
                    },
                ) {
                    Text(
                        when {
                            isLock -> "Lock bootloader"
                            isFlash -> "Flash image"
                            else -> "Send command"
                        },
                    )
                }
            },
            dismissButton = {
                TextButton(onClick = { pendingConfirm = null }) { Text("Cancel") }
            },
        )
    }
}
