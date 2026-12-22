package com.example.otgfastbootflasher.data

import android.app.Application
import com.example.otgfastbootflasher.core.device.DeviceProfile
import com.example.otgfastbootflasher.core.device.DeviceProfileParser
import com.example.otgfastbootflasher.core.device.ProfileFormatException
import java.io.File

class ProfileLoadResult(val profiles: List<DeviceProfile>, val errors: List<String>)

/**
 * Loads device profiles from the APK's assets (bundled, reviewed — OnePlus Nord 4 and Lenovo Idea Tab Pro /
 * Xiaoxin Pad Pro 2025 / Moto Pad 60 Pro are recognised out of the box with nothing to import) and from the app's
 * private `profiles/` folder (imported by the user). A profile that fails
 * strict parsing is rejected as a whole and reported.
 */
class ProfileStore(private val app: Application) {
    private val importDir: File get() = File(app.filesDir, "profiles").also { it.mkdirs() }

    fun load(): ProfileLoadResult {
        val profiles = ArrayList<DeviceProfile>()
        val errors = ArrayList<String>()
        val seen = HashSet<String>()
        fun add(name: String, text: String) {
            try {
                val p = DeviceProfileParser.parse(text)
                if (!seen.add(p.id)) errors += "$name: duplicate profile id '${p.id}' ignored"
                else profiles += p
            } catch (e: ProfileFormatException) {
                errors += "$name: ${e.message}"
            }
        }
        val names = app.assets.list("")?.filter { it.endsWith(".profile") }?.sorted().orEmpty()
        for (n in names) add(n, app.assets.open(n).bufferedReader().use { it.readText() })
        (importDir.listFiles { f -> f.isFile && f.name.endsWith(".profile") } ?: emptyArray()).sortedBy { it.name }.forEach { add("imported/${it.name}", it.readText()) }
        return ProfileLoadResult(profiles, errors)
    }

    /** Validates [text] and stores it under its own id. Returns the parsed profile, or throws [ProfileFormatException]. */
    fun import(text: String): DeviceProfile {
        if (text.length > 64 * 1024) throw ProfileFormatException("Profile file is too large")
        val p = DeviceProfileParser.parse(text)
        File(importDir, "${p.id}.profile").writeText(text)
        return p
    }

    fun removeImported(id: String) {
        File(importDir, "$id.profile").delete()
    }

    fun isImported(id: String): Boolean = File(importDir, "$id.profile").exists()
}
