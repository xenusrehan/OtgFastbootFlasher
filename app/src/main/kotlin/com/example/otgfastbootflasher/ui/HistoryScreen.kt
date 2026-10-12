package com.example.otgfastbootflasher.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.unit.dp
import com.example.otgfastbootflasher.AppViewModel

@Composable
fun HistoryScreen(vm: AppViewModel) {
    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        ScreenTitle("Operation history")
        Text("Kept only on this tablet, with serial numbers masked. Clear it in Settings.", style = MaterialTheme.typography.bodySmall)
        if (vm.history.isEmpty()) Text("No operations yet.")
        vm.history.asReversed().forEach { e ->
            SectionCard("${e.title}  -  ${formatTime(e.timeMs)}") {
                StatusPill(e.result, when (e.result) { "SUCCEEDED" -> Tone.OK; "BLOCKED", "CANCELLED" -> Tone.WARN; else -> Tone.BAD })
                e.lines.forEach { Text(it, style = MaterialTheme.typography.bodySmall) }
            }
        }
    }
}
