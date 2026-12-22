package com.example.otgfastbootflasher.ui

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Box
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
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.otgfastbootflasher.AppViewModel
import com.example.otgfastbootflasher.LinkKind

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

    // The Surface also sets the default text colour (onBackground). Without it, text outside a card falls back to
    // Compose's default of black, which is unreadable on the dark background.
    Surface(modifier = Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background, contentColor = MaterialTheme.colorScheme.onBackground) {
        Box(Modifier.fillMaxSize()) {
            AuroraLayer()
            BoxWithConstraints(Modifier.fillMaxSize().navigationBarsPadding()) {
                val wide = maxWidth >= 720.dp
                if (wide) {
                    PermanentNavigationDrawer(
                        drawerContent = {
                            PermanentDrawerSheet(Modifier.width(240.dp)) {
                                Column(Modifier.statusBarsPadding().verticalScroll(rememberScrollState()).padding(8.dp)) {
                                    Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                        Text("OTG Fastboot Flasher", style = MaterialTheme.typography.titleMedium)
                                        LinkIndicator(vm)
                                    }
                                    Screen.entries.forEach { s ->
                                        NavigationDrawerItem(label = { Text(s.label) }, selected = s == screen, onClick = { screen = s })
                                    }
                                }
                            }
                        },
                    ) {
                        // The drawer already keeps clear of the status bar; the content must too, or the screen title
                        // sits in the same band as the clock and status icons (seen on the tablet in 1.7.0).
                        Box(Modifier.fillMaxSize().statusBarsPadding()) {
                            Content(vm, screen) { screen = it }
                        }
                    }
                } else {
                    Column(Modifier.fillMaxSize().statusBarsPadding()) {
                        Row(
                            Modifier.horizontalScroll(rememberScrollState()).padding(horizontal = 8.dp, vertical = 4.dp),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            LinkIndicator(vm)
                            Screen.entries.forEach { s -> FilterChip(selected = s == screen, onClick = { screen = s }, label = { Text(s.label) }) }
                        }
                        Content(vm, screen) { screen = it }
                    }
                }
            }
        }
    }
}

/** Small status light and word: the word says it, the light only repeats it. */
@Composable
private fun LinkIndicator(vm: AppViewModel) {
    val (tone, label) = when {
        vm.running -> Tone.WARN to "RUNNING"
        vm.linkKind != LinkKind.NONE -> Tone.OK to "LINKED"
        else -> Tone.NEUTRAL to "NO LINK"
    }
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        StatusLed(tone, active = tone != Tone.NEUTRAL)
        Text(label, style = MaterialTheme.typography.labelMedium, fontFamily = FontFamily.Monospace, letterSpacing = 1.sp)
    }
}

@Composable
private fun Content(vm: AppViewModel, screen: Screen, go: (Screen) -> Unit) {
    var lastError by remember { mutableStateOf("") }
    vm.errorMessage?.let { lastError = it }
    var lastStatus by remember { mutableStateOf("") }
    vm.statusMessage?.let { lastStatus = it }

    val bannerEnter = expandVertically(
        animationSpec = spring(
            dampingRatio = Spring.DampingRatioNoBouncy,
            stiffness = Spring.StiffnessMediumLow,
        ),
    ) + fadeIn(tween(200))
    val bannerExit = shrinkVertically(
        animationSpec = spring(
            dampingRatio = Spring.DampingRatioNoBouncy,
            stiffness = Spring.StiffnessMediumLow,
        ),
    ) + fadeOut(tween(150))

    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        AnimatedVisibility(visible = vm.errorMessage != null, enter = bannerEnter, exit = bannerExit) {
            Notice(lastError, Tone.BAD) { vm.errorMessage = null }
        }
        AnimatedVisibility(visible = vm.statusMessage != null, enter = bannerEnter, exit = bannerExit) {
            Notice(lastStatus, Tone.NEUTRAL)
        }
        AnimatedVisibility(visible = vm.running && screen != Screen.CONSOLE, enter = bannerEnter, exit = bannerExit) {
            Notice("An operation is running. Open the Flashing console to follow it.", Tone.WARN)
        }
        AnimatedContent(
            targetState = screen,
            transitionSpec = {
                val forward = targetState.ordinal >= initialState.ordinal
                val enterOffset: (Int) -> Int = { full -> if (forward) full / 10 else -full / 10 }
                val exitOffset: (Int) -> Int = { full -> if (forward) -full / 14 else full / 14 }
                // Fade-through: the old screen is gone after 90 ms, then the new one comes in. Before (1.7.0) both were
                // half-visible on top of each other for ~150 ms and their text overlapped.
                (fadeIn(tween(200, delayMillis = 90, easing = FastOutSlowInEasing)) +
                    slideInHorizontally(tween(240, delayMillis = 90, easing = FastOutSlowInEasing), initialOffsetX = enterOffset) +
                    scaleIn(tween(240, delayMillis = 90, easing = FastOutSlowInEasing), initialScale = 0.985f)) togetherWith
                    (fadeOut(tween(90)) + slideOutHorizontally(tween(90), targetOffsetX = exitOffset))
            },
            label = "screenTransition",
        ) { active ->
            when (active) {
                Screen.DASHBOARD -> DashboardScreen(vm)
                Screen.CONNECT -> ConnectScreen(vm)
                Screen.DEVICE -> DeviceScreen(vm)
                Screen.FIRMWARE -> FirmwareScreen(vm)
                Screen.PLAN -> PlanScreen(vm, onOpenConsole = { go(Screen.CONSOLE) }, onOpenSideload = { go(Screen.SIDELOAD) })
                Screen.SIDELOAD -> SideloadScreen(vm) { go(Screen.CONSOLE) }
                Screen.CONSOLE -> ConsoleScreen(vm) { go(Screen.PLAN) }
                Screen.TERMINAL -> CommandWindowScreen(vm)
                Screen.DEBLOATER -> DebloaterScreen(vm)
                Screen.HISTORY -> HistoryScreen(vm)
                Screen.SETTINGS -> SettingsScreen(vm)
            }
        }
    }
}
