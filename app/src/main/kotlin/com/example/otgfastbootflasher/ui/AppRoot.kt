package com.example.otgfastbootflasher.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationDrawerItem
import androidx.compose.material3.PermanentDrawerSheet
import androidx.compose.material3.PermanentNavigationDrawer
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.unit.dp
import com.example.otgfastbootflasher.AppViewModel

enum class Screen(val label: String) {
    DASHBOARD("Dashboard"),
    CONNECT("Connect device"),
    DEVICE("Device information"),
    FIRMWARE("Firmware selection"),
    PLAN("Operation plan"),
    SIDELOAD("Recovery / Sideload"),
    CONSOLE("Flashing console"),
    TERMINAL("Command terminal"),
    DEBLOATER("ADB debloater"),
    HISTORY("Operation history"),
    SETTINGS("Settings and diagnostics"),
}

@Composable
fun AppRoot(vm: AppViewModel) {
    var screen by remember { mutableStateOf(Screen.DASHBOARD) }

    // Keep the screen awake while a command sequence runs so the tablet does not sleep mid-operation.
    val view = LocalView.current
    DisposableEffect(vm.running) {
        view.keepScreenOn = vm.running
        onDispose { view.keepScreenOn = false }
    }

    BoxWithConstraints(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background).navigationBarsPadding()) {
        val wide = maxWidth >= 720.dp
        if (wide) {
            PermanentNavigationDrawer(
                drawerContent = {
                    PermanentDrawerSheet(Modifier.width(240.dp)) {
                        Column(Modifier.statusBarsPadding().verticalScroll(rememberScrollState()).padding(8.dp)) {
                            Text("OTG Fastboot Flasher", style = MaterialTheme.typography.titleMedium, modifier = Modifier.padding(12.dp))
                            Screen.entries.forEach { s ->
                                NavigationDrawerItem(label = { Text(s.label) }, selected = s == screen, onClick = { screen = s })
                            }
                        }
                    }
                },
            ) {
                Content(vm, screen) { screen = it }
            }
        } else {
            Column(Modifier.fillMaxSize().statusBarsPadding()) {
                Row(Modifier.horizontalScroll(rememberScrollState()).padding(horizontal = 8.dp, vertical = 4.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Screen.entries.forEach { s -> FilterChip(selected = s == screen, onClick = { screen = s }, label = { Text(s.label) }) }
                }
                Content(vm, screen) { screen = it }
            }
        }
    }
}

@Composable
private fun Content(vm: AppViewModel, screen: Screen, go: (Screen) -> Unit) {
    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        vm.errorMessage?.let { Notice(it, Tone.BAD) { vm.errorMessage = null } }
        vm.statusMessage?.let { Notice(it, Tone.NEUTRAL) }
        if (vm.running && screen != Screen.CONSOLE) Notice("An operation is running. Open the Flashing console to follow it.", Tone.WARN)
        when (screen) {
            Screen.DASHBOARD -> DashboardScreen(vm)
            Screen.CONNECT -> ConnectScreen(vm)
            Screen.DEVICE -> DeviceScreen(vm)
            Screen.FIRMWARE -> FirmwareScreen(vm)
            Screen.PLAN -> PlanScreen(vm) { go(Screen.CONSOLE) }
            Screen.SIDELOAD -> SideloadScreen(vm) { go(Screen.CONSOLE) }
            Screen.CONSOLE -> ConsoleScreen(vm) { go(Screen.PLAN) }
            Screen.TERMINAL -> CommandWindowScreen(vm)
            Screen.DEBLOATER -> DebloaterScreen(vm)
            Screen.HISTORY -> HistoryScreen(vm)
            Screen.SETTINGS -> SettingsScreen(vm)
        }
    }
}
