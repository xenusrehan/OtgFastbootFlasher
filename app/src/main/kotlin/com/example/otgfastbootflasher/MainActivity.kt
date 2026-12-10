package com.example.otgfastbootflasher

import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.viewModels
import androidx.compose.runtime.CompositionLocalProvider
import com.example.otgfastbootflasher.ui.AppRoot
import com.example.otgfastbootflasher.ui.LocalFxEnabled
import com.example.otgfastbootflasher.ui.OtgTheme
import com.example.otgfastbootflasher.ui.rememberFxEnabled

class MainActivity : ComponentActivity() {
    private val vm: AppViewModel by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            OtgTheme(dynamicColor = vm.useDynamicColor) {
                CompositionLocalProvider(LocalFxEnabled provides rememberFxEnabled()) {
                    AppRoot(vm)
                }
            }
        }
    }

    // A Fastboot/ADB interface was plugged in while the app was open: Android grants access, we just rescan.
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        vm.refreshUsb()
    }

    override fun onResume() {
        super.onResume()
        vm.refreshUsb()
    }
}
