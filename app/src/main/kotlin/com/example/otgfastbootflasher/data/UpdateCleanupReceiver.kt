package com.example.otgfastbootflasher.data

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import java.io.File

/**
 * Deletes any cached update APK immediately after Android finishes installing a newer build over this app.
 */
class UpdateCleanupReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        if (intent?.action == Intent.ACTION_MY_PACKAGE_REPLACED) {
            cleanupCachedUpdates(context)
        }
    }

    companion object {
        const val UPDATES_DIR = "updates"

        fun updatesDir(context: Context): File = File(context.cacheDir, UPDATES_DIR)

        fun cleanupCachedUpdates(context: Context) {
            val dir = updatesDir(context)
            if (!dir.exists()) return
            dir.listFiles()?.forEach { file ->
                try {
                    file.delete()
                } catch (_: Exception) {
                }
            }
        }

        fun cleanupPartialUpdates(context: Context) {
            val dir = updatesDir(context)
            if (!dir.exists()) return
            dir.listFiles()?.forEach { file ->
                if (file.name.endsWith(".part")) {
                    try {
                        file.delete()
                    } catch (_: Exception) {
                    }
                }
            }
        }
    }
}
