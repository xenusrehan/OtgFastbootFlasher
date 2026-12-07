@file:OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)

package com.example.otgfastbootflasher.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Button
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.example.otgfastbootflasher.AppViewModel
import com.example.otgfastbootflasher.R
import com.example.otgfastbootflasher.LinkKind

@Composable
fun ConnectScreen(vm: AppViewModel) {
    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        ScreenTitle("Connect device")

        SectionCard("How to connect") {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                AppLottie(
                    resId = if (vm.linkKind != LinkKind.NONE) R.raw.lottie_usb_connected else R.raw.lottie_usb_connect,
                    modifier = Modifier.size(72.dp),
                )
                StatusPill(
                    if (vm.linkKind != LinkKind.NONE) "USB OTG LINK ACTIVE" else "WAITING FOR USB OTG",
                    if (vm.linkKind != LinkKind.NONE) Tone.OK else Tone.NEUTRAL,
                    live = vm.linkKind != LinkKind.NONE,
                )
            }
            Text("1. Connect the phone to this tablet with a USB OTG cable (a data cable, not charge-only).")
            Text("2. Put the phone into its bootloader / Fastboot mode. The key combination depends on the phone model.")
            Text("3. Press Refresh, then Connect. Android asks you to allow USB access for this app.")
            Text("For ADB (read-only information and reboot), enable USB debugging on the phone; it will ask you to approve this tablet.")
        }

        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            OutlinedButton(onClick = { vm.refreshUsb() }) { Text("Refresh") }
            if (vm.linkKind != LinkKind.NONE) OutlinedButton(onClick = { vm.disconnect() }, enabled = !vm.running) { Text("Disconnect") }
        }

        val scan = vm.usbScan
        if (scan.candidates.isEmpty()) {
            Notice("No Fastboot or ADB interface found. Check the cable, the OTG adapter and that the phone is in Fastboot mode.", Tone.NEUTRAL)
        }
        scan.candidates.forEach { c ->
            SectionCard(c.label) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    StatusPill(if (vm.linkKind != LinkKind.NONE && vm.linkLabel == c.label) "CONNECTED" else "AVAILABLE", if (vm.linkKind != LinkKind.NONE && vm.linkLabel == c.label) Tone.OK else Tone.NEUTRAL)
                    Button(onClick = { vm.connect(c) }, enabled = !vm.running) { Text("Connect") }
                }
            }
        }
        if (scan.notes.isNotEmpty()) {
            SectionCard("Skipped interfaces") { scan.notes.forEach { Text(it) } }
        }
    }
}
