package com.example.otgfastbootflasher

import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.viewModels
import com.example.otgfastbootflasher.ui.AppRoot
import com.example.otgfastbootflasher.ui.OtgTheme

class MainActivity : ComponentActivity() {
    private val vm: AppViewModel by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            OtgTheme(dynamicColor = vm.useDynamicColor) {
                AppRoot(vm)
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
