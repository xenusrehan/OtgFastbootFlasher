package com.example.otgfastbootflasher.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.example.otgfastbootflasher.AppViewModel
import com.example.otgfastbootflasher.LinkKind
import com.example.otgfastbootflasher.core.device.TransitionPhase
import com.example.otgfastbootflasher.core.safety.IdentityVerdict
import com.example.otgfastbootflasher.core.safety.RecoveryIdentityVerdict

@Composable
fun DashboardScreen(vm: AppViewModel) {
    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        ScreenTitle("Dashboard")
        UpdateBanner(vm)

        SectionCard("USB connection") {
            val connected = vm.linkKind != LinkKind.NONE
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                StatusPill(if (connected) "CONNECTED" else "NOT CONNECTED", if (connected) Tone.OK else Tone.NEUTRAL)
                Text(if (connected) vm.linkLabel else "${vm.usbScan.candidates.size} Fastboot/ADB interface(s) visible")
            }
            KeyValue("Mode", vm.currentMode)
            if (vm.transitionStatus.phase != TransitionPhase.IDLE) {
                KeyValue("Mode transition", vm.transitionStatus.message)
                vm.transitionStatus.warning?.let { Notice(it, Tone.BAD) }
            }
        }

        SectionCard("Target device") {
            val snap = vm.snapshot
            val recSnap = vm.recoverySnapshot
            val verdict = vm.verdict
            val recVerdict = vm.recoveryVerdict
            when {
                vm.linkKind == LinkKind.NONE -> StatusPill("NO DEVICE", Tone.NEUTRAL)
                verdict is IdentityVerdict.Verified -> StatusPill("IDENTITY VERIFIED (FASTBOOT)", Tone.OK)
                recVerdict is RecoveryIdentityVerdict.Verified -> StatusPill("IDENTITY VERIFIED (SIDELOAD)", Tone.OK)
                verdict is IdentityVerdict.NotVerified || recVerdict is RecoveryIdentityVerdict.NotVerified ->
                    StatusPill("IDENTITY NOT VERIFIED", Tone.BAD)
                else -> StatusPill("NOT CHECKED - connected is not verified", Tone.WARN)
            }
            if (verdict is IdentityVerdict.Verified) KeyValue("Profile", verdict.identity.profile.marketingName)
            if (recVerdict is RecoveryIdentityVerdict.Verified) KeyValue("Profile", recVerdict.identity.profile.marketingName)
            if (verdict is IdentityVerdict.NotVerified) verdict.violations.take(3).forEach { Text(it.message, style = MaterialTheme.typography.bodySmall) }
            if (recVerdict is RecoveryIdentityVerdict.NotVerified) recVerdict.violations.take(3).forEach { Text(it.message, style = MaterialTheme.typography.bodySmall) }
            KeyValue("Product / Device (as reported)", snap?.product ?: recSnap?.effectiveTargetDevice ?: "-")
            KeyValue("Variant / Model", snap?.variant ?: recSnap?.model ?: "-")
            KeyValue("Bootloader", when (snap?.unlocked) { true -> "unlocked"; false -> "locked"; null -> "not reported" })
            KeyValue("Active slot", snap?.currentSlot ?: recSnap?.currentSlot ?: "-")
            KeyValue("Serial", if (snap != null) vm.displaySerial(snap.serial) else if (recSnap != null) vm.displaySerial(recSnap.serial) else "-")
        }

        SectionCard("Current operation") {
            if (vm.running) {
                Text(vm.runTitle)
                Text(vm.phase)
                val p = vm.progress
                if (p != null && p.second > 0) LinearProgressIndicator(progress = { p.first.toFloat() / p.second.toFloat() }, modifier = Modifier.fillMaxWidth())
                else LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
            } else {
                Text("Idle")
            }
        }

        SectionCard("Recent log") {
            val last = vm.consoleLines.takeLast(8)
            if (last.isEmpty()) Text("Nothing yet.") else last.forEach { Mono(it) }
        }
    }
}
