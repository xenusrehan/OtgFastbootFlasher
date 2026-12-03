package com.example.otgfastbootflasher.core.adb

/** Risk classification for an Android package in the ADB Universal Debloater. */
enum class DebloatSafety(val label: String, val sortRank: Int) {
    RECOMMENDED("Recommended", 0),
    ADVANCED("Advanced", 1),
    EXPERT("Expert", 2),
    UNKNOWN("Unlisted", 3),
    UNSAFE("DANGEROUS", 4),
}

enum class PackageInstallState(val label: String) {
    ENABLED("Installed"),
    DISABLED("Disabled"),
    UNINSTALLED("Removed (User 0)"),
}

data class DebloatAppInfo(
    val packageName: String,
    val appName: String,
    val vendor: String,
    val safety: DebloatSafety,
    val description: String,
)

data class InstalledAppEntry(
    val packageName: String,
    val appName: String,
    val vendor: String,
    val safety: DebloatSafety,
    val description: String,
    val state: PackageInstallState,
    val isSystemApp: Boolean,
)

sealed class AdbPackageOpResult {
    data class Succeeded(val output: String) : AdbPackageOpResult()
    data class Failed(val reason: String) : AdbPackageOpResult()
}

/**
 * Curated Universal Android Debloater catalog with common app names, vendor tags, and safety tiers.
 *
 * Standard `adb shell pm list packages` returns only package IDs, not localized labels; this catalog maps
 * common OEM/Google/third-party/system packages to human-readable names and warns loudly on packages whose
 * removal can break or bootloop Android.
 */
object AdbDebloaterCatalog {
    private val PACKAGE_REGEX = Regex("^[a-zA-Z][a-zA-Z0-9_]*(\\.[a-zA-Z0-9_]+)*$")

    fun isValidPackageName(pkg: String): Boolean =
        pkg.length in 3..160 && PACKAGE_REGEX.matches(pkg)

    fun parsePackageList(output: String): Set<String> =
        output.lineSequence()
            .map { it.trim() }
            .filter { it.startsWith("package:") }
            .map { it.removePrefix("package:").trim() }
            .filter { isValidPackageName(it) }
            .toSet()

    fun lookup(packageName: String): DebloatAppInfo {
        CATALOG[packageName]?.let { return it }
        return DebloatAppInfo(
            packageName = packageName,
            appName = fallbackAppName(packageName),
            vendor = inferVendor(packageName),
            safety = DebloatSafety.UNKNOWN,
            description = "Unlisted package — verify what this app does before removing it. Removal is reversible via Restore.",
        )
    }

    /** Turns `com.vendor.my_cool_app` into a readable fallback label `My Cool App`. */
    fun fallbackAppName(packageName: String): String {
        val parts = packageName.split('.').filter { it.isNotBlank() }
        val generic = setOf("com", "org", "net", "io", "app", "apps", "android", "mobile", "client", "overlay")
        val meaningful = parts.lastOrNull { it.lowercase() !in generic } ?: parts.lastOrNull() ?: packageName
        return meaningful
            .replace(Regex("([a-z])([A-Z])"), "$1 $2")
            .split('_', '-')
            .filter { it.isNotBlank() }
            .joinToString(" ") { w -> w.replaceFirstChar { c -> c.uppercase() } }
    }

    private fun inferVendor(pkg: String): String = when {
        pkg.startsWith("com.oplus.") || pkg.startsWith("com.oneplus.") || pkg.startsWith("com.coloros.") || pkg.startsWith("com.heytap.") || pkg.startsWith("com.oppo.") -> "OnePlus / OPLUS"
        pkg.startsWith("com.google.") -> "Google"
        pkg.startsWith("com.android.") || pkg == "android" -> "Android"
        pkg.startsWith("com.qualcomm.") || pkg.startsWith("com.qti.") -> "Qualcomm"
        pkg.startsWith("com.samsung.") || pkg.startsWith("com.sec.") -> "Samsung"
        pkg.startsWith("com.miui.") || pkg.startsWith("com.xiaomi.") -> "Xiaomi"
        pkg.startsWith("com.facebook.") || pkg.startsWith("com.instagram.") || pkg.startsWith("com.whatsapp") -> "Meta"
        else -> "Other"
    }

    private fun e(pkg: String, name: String, vendor: String, safety: DebloatSafety, desc: String) =
        pkg to DebloatAppInfo(pkg, name, vendor, safety, desc)

    private val CATALOG: Map<String, DebloatAppInfo> = mapOf(
        // ---------------- OnePlus / OPLUS / HeyTap / ColorOS — Recommended bloatware
        e("com.heytap.market", "HeyTap App Market", "OnePlus / OPLUS", DebloatSafety.RECOMMENDED, "OEM app store duplicate of Play Store; safe to remove."),
        e("com.heytap.browser", "HeyTap Browser", "OnePlus / OPLUS", DebloatSafety.RECOMMENDED, "Preinstalled OEM browser; safe to remove if you use Chrome/Firefox."),
        e("com.heytap.cloud", "HeyTap Cloud", "OnePlus / OPLUS", DebloatSafety.RECOMMENDED, "OPLUS cloud backup service; safe to remove if you use Google backup."),
        e("com.heytap.mcs", "HeyTap Push Service (MCS)", "OnePlus / OPLUS", DebloatSafety.RECOMMENDED, "HeyTap marketing & push messaging service; safe to remove."),
        e("com.heytap.music", "HeyTap Music", "OnePlus / OPLUS", DebloatSafety.RECOMMENDED, "Preinstalled OEM music app; safe to remove."),
        e("com.heytap.openid", "HeyTap OpenID (Ad Tracking)", "OnePlus / OPLUS", DebloatSafety.RECOMMENDED, "Advertising identifier service for HeyTap/OPLUS apps; safe to remove."),
        e("com.heytap.pictorial", "Lockscreen Magazine (Pictorial)", "OnePlus / OPLUS", DebloatSafety.RECOMMENDED, "Rotating lockscreen wallpaper ads/stories; safe to remove."),
        e("com.heytap.usercenter", "HeyTap Account / User Center", "OnePlus / OPLUS", DebloatSafety.ADVANCED, "OPLUS/OnePlus cloud account sign-in; removing disables OnePlus account login."),
        e("com.oplus.games", "OnePlus Games", "OnePlus / OPLUS", DebloatSafety.RECOMMENDED, "Gaming hub overlay & promos; safe to remove if unused."),
        e("com.oplus.appdetail", "OPLUS App Installer Details", "OnePlus / OPLUS", DebloatSafety.RECOMMENDED, "Ad/recommendation screen shown when installing APKs; safe to remove."),
        e("com.oplus.crashbox", "OPLUS CrashBox Telemetry", "OnePlus / OPLUS", DebloatSafety.RECOMMENDED, "Crash log telemetry uploader; safe to remove."),
        e("com.oplus.logkit", "OPLUS Feedback LogKit", "OnePlus / OPLUS", DebloatSafety.RECOMMENDED, "OEM diagnostic log collector (*#800#); safe to remove if unused."),
        e("com.oplus.olc", "OPLUS Online Log Collection", "OnePlus / OPLUS", DebloatSafety.RECOMMENDED, "Background OEM log collector; safe to remove."),
        e("com.oplus.onetrace", "OPLUS OneTrace Telemetry", "OnePlus / OPLUS", DebloatSafety.RECOMMENDED, "Background performance tracing telemetry; safe to remove."),
        e("com.oplus.statistics.rom", "OPLUS ROM Usage Statistics", "OnePlus / OPLUS", DebloatSafety.RECOMMENDED, "Device usage analytics uploader; safe to remove."),
        e("com.oplus.synergy", "OPLUS Multi-Screen Connect", "OnePlus / OPLUS", DebloatSafety.ADVANCED, "PC/tablet screen-mirroring service; safe if you don't use Multi-Screen Connect."),
        e("com.oneplus.membership", "Red Cable Club", "OnePlus / OPLUS", DebloatSafety.RECOMMENDED, "OnePlus membership/promos app; safe to remove."),
        e("com.oneplus.brickmode", "Zen Space", "OnePlus / OPLUS", DebloatSafety.RECOMMENDED, "Focus/screen-lock timer app; safe to remove if unused."),
        e("com.oneplus.backuprestore", "Clone Phone", "OnePlus / OPLUS", DebloatSafety.RECOMMENDED, "OnePlus phone-migration tool; safe to remove after setup."),
        e("com.coloros.weather2", "OnePlus Weather", "OnePlus / OPLUS", DebloatSafety.RECOMMENDED, "Preinstalled weather app; safe to remove if you use another."),
        e("com.coloros.compass2", "Compass", "OnePlus / OPLUS", DebloatSafety.RECOMMENDED, "Preinstalled compass utility; safe to remove."),
        e("com.coloros.phonemanager", "Phone Manager", "OnePlus / OPLUS", DebloatSafety.ADVANCED, "OEM cleaner & security scanner; removing hides Storage cleanup shortcut."),
        e("com.finshell.wallet", "FinShell Pay", "OnePlus / OPLUS", DebloatSafety.RECOMMENDED, "Preinstalled third-party wallet/loan promo app; safe to remove."),
        e("com.redteamobile.roaming", "ORoaming", "OnePlus / OPLUS", DebloatSafety.RECOMMENDED, "Paid travel eSIM/roaming app; safe to remove."),
        e("com.oplus.globalagent", "Global Search / Shelf Suggestions", "OnePlus / OPLUS", DebloatSafety.RECOMMENDED, "Global search recommendations; safe to remove."),

        // ---------------- Third-Party Preinstalled Bloat — Recommended
        e("com.facebook.katana", "Facebook", "Meta", DebloatSafety.RECOMMENDED, "Preinstalled Facebook app; safe to remove."),
        e("com.facebook.system", "Meta App Installer", "Meta", DebloatSafety.RECOMMENDED, "Background Facebook/Meta installer stub; safe to remove."),
        e("com.facebook.appmanager", "Meta App Manager", "Meta", DebloatSafety.RECOMMENDED, "Background Facebook/Meta updater stub; safe to remove."),
        e("com.facebook.services", "Meta Services", "Meta", DebloatSafety.RECOMMENDED, "Background Facebook telemetry/services stub; safe to remove."),
        e("com.netflix.mediaclient", "Netflix", "Third-Party", DebloatSafety.RECOMMENDED, "Preinstalled Netflix app; safe to remove."),
        e("com.netflix.partner.activation", "Netflix Partner Activation", "Third-Party", DebloatSafety.RECOMMENDED, "Preinstalled Netflix promo stub; safe to remove."),
        e("com.amazon.appmanager", "Amazon App Manager", "Third-Party", DebloatSafety.RECOMMENDED, "Preinstalled Amazon promo stub; safe to remove."),
        e("com.linkedin.android", "LinkedIn", "Third-Party", DebloatSafety.RECOMMENDED, "Preinstalled LinkedIn app; safe to remove."),
        e("com.spotify.music", "Spotify", "Third-Party", DebloatSafety.RECOMMENDED, "Preinstalled Spotify app; safe to remove."),
        e("com.zhiliaoapp.musically", "TikTok", "Third-Party", DebloatSafety.RECOMMENDED, "Preinstalled TikTok app; safe to remove."),
        e("com.microsoft.appmanager", "Link to Windows", "Third-Party", DebloatSafety.RECOMMENDED, "Windows PC link service; safe to remove if unused."),

        // ---------------- Google Apps — Recommended / Advanced / Expert
        e("com.google.android.apps.tachyon", "Google Meet", "Google", DebloatSafety.RECOMMENDED, "Video calling app; safe to remove if unused."),
        e("com.google.android.apps.youtube.music", "YouTube Music", "Google", DebloatSafety.RECOMMENDED, "Music streaming app; safe to remove if unused."),
        e("com.google.android.youtube", "YouTube", "Google", DebloatSafety.RECOMMENDED, "YouTube app; safe to remove if unused."),
        e("com.google.android.videos", "Google TV", "Google", DebloatSafety.RECOMMENDED, "Movies & TV storefront; safe to remove."),
        e("com.google.android.apps.magazines", "Google News", "Google", DebloatSafety.RECOMMENDED, "News aggregator; safe to remove."),
        e("com.google.android.apps.subscriptions.red", "Google One", "Google", DebloatSafety.RECOMMENDED, "Google cloud subscription app; safe to remove."),
        e("com.google.android.apps.docs", "Google Drive", "Google", DebloatSafety.RECOMMENDED, "Cloud storage app; safe to remove if unused."),
        e("com.google.android.apps.photos", "Google Photos", "Google", DebloatSafety.RECOMMENDED, "Photo gallery & backup; safe to remove if you use another gallery."),
        e("com.google.android.apps.wellbeing", "Digital Wellbeing", "Google", DebloatSafety.RECOMMENDED, "Screen-time tracker; safe to remove."),
        e("com.google.android.feedback", "Google Market Feedback Agent", "Google", DebloatSafety.RECOMMENDED, "Crash feedback reporter for Play Store; safe to remove."),
        e("com.google.android.projection.gearhead", "Android Auto", "Google", DebloatSafety.RECOMMENDED, "Car display projection; safe to remove if you don't use Android Auto."),
        e("com.google.android.apps.googleassistant", "Google Assistant", "Google", DebloatSafety.RECOMMENDED, "Voice assistant shortcut; safe to remove."),
        e("com.google.android.googlequicksearchbox", "Google App", "Google", DebloatSafety.ADVANCED, "Google Search, Discover feed & Assistant; removing disables voice search/Lens."),
        e("com.android.chrome", "Google Chrome", "Google", DebloatSafety.ADVANCED, "Chrome browser; safe only if another browser is installed."),
        e("com.google.android.gm", "Gmail", "Google", DebloatSafety.RECOMMENDED, "Gmail email client; safe to remove if unused."),
        e("com.google.android.apps.maps", "Google Maps", "Google", DebloatSafety.RECOMMENDED, "Navigation app; safe to remove if unused."),
        e("com.google.android.calendar", "Google Calendar", "Google", DebloatSafety.RECOMMENDED, "Calendar app; safe to remove if unused."),
        e("com.google.android.keep", "Google Keep", "Google", DebloatSafety.RECOMMENDED, "Notes app; safe to remove if unused."),
        e("com.google.android.apps.walletnfcrel", "Google Wallet", "Google", DebloatSafety.RECOMMENDED, "NFC tap-to-pay wallet; safe to remove if unused."),
        e("com.google.android.marvin.talkback", "Android Accessibility Suite", "Google", DebloatSafety.ADVANCED, "Screen reader & accessibility tools; keep if you use accessibility features."),
        e("com.google.android.tts", "Speech Recognition & Synthesis", "Google", DebloatSafety.ADVANCED, "Text-to-speech engine used by Maps & navigation voice."),
        e("com.android.vending", "Google Play Store", "Google", DebloatSafety.EXPERT, "App store & license verification; removing breaks Play Store updates and paid/banking app checks."),

        // ---------------- Xiaomi / Samsung Common Bloat — Recommended
        e("com.miui.analytics", "MIUI Analytics", "Xiaomi", DebloatSafety.RECOMMENDED, "Xiaomi telemetry & ad analytics; safe to remove."),
        e("com.miui.msa.global", "MIUI System Ads (MSA)", "Xiaomi", DebloatSafety.RECOMMENDED, "Xiaomi system ad daemon; safe to remove."),
        e("com.miui.daemon", "MIUI Daemon", "Xiaomi", DebloatSafety.RECOMMENDED, "Xiaomi background telemetry; safe to remove."),
        e("com.xiaomi.mipicks", "GetApps", "Xiaomi", DebloatSafety.RECOMMENDED, "Xiaomi duplicate app store; safe to remove."),
        e("com.samsung.android.bixby.agent", "Bixby Voice", "Samsung", DebloatSafety.RECOMMENDED, "Samsung voice assistant; safe to remove."),
        e("com.samsung.android.game.gametools", "Samsung Game Booster", "Samsung", DebloatSafety.RECOMMENDED, "Samsung gaming overlay; safe to remove."),
        e("com.sec.android.app.samsungapps", "Galaxy Store", "Samsung", DebloatSafety.ADVANCED, "Samsung app store; removing stops Samsung system app updates."),
        e("com.samsung.android.app.spage", "Samsung Free", "Samsung", DebloatSafety.RECOMMENDED, "Left-homescreen news/promo feed; safe to remove."),

        // ---------------- Expert / Caution OEM & System Components
        e("com.oplus.ota", "OxygenOS Software Update", "OnePlus / OPLUS", DebloatSafety.EXPERT, "Official OTA & Local Install updater; removing blocks OS and security updates."),
        e("com.oplus.romupdate", "OPLUS ROM Config Updater", "OnePlus / OPLUS", DebloatSafety.EXPERT, "Delivers SOTA system configuration updates; removing may break OEM feature fixes."),
        e("com.oplus.camera", "OnePlus Camera", "OnePlus / OPLUS", DebloatSafety.EXPERT, "Stock camera app; only remove if you have another camera app installed."),
        e("com.oplus.wirelesssettings", "OPLUS Wireless Settings", "OnePlus / OPLUS", DebloatSafety.EXPERT, "Wi-Fi & Bluetooth settings pages; removing breaks Settings -> Wi-Fi/Bluetooth."),
        e("com.android.nfc", "NFC Service", "Android", DebloatSafety.EXPERT, "Controls NFC hardware & tap-to-pay."),

        // ---------------- DANGEROUS / UNSAFE — Critical Core System Packages
        e("android", "Android System Framework", "Android", DebloatSafety.UNSAFE, "DANGEROUS: Core Android OS framework. Removing this WILL bootloop the device."),
        e("com.android.systemui", "System UI", "Android", DebloatSafety.UNSAFE, "DANGEROUS: Status bar, lockscreen, notifications & navigation. Removing renders the phone unusable / bootloop."),
        e("com.android.settings", "Android Settings", "Android", DebloatSafety.UNSAFE, "DANGEROUS: Main Settings app. Removing locks you out of device configuration."),
        e("com.android.phone", "Phone Services (Telephony)", "Android", DebloatSafety.UNSAFE, "DANGEROUS: Core cellular, SIM, and calling service. Removing breaks calls, SMS, and mobile data."),
        e("com.android.providers.telephony", "Telephony Provider", "Android", DebloatSafety.UNSAFE, "DANGEROUS: Stores APN, SMS, and SIM database. Removing breaks mobile network and messaging."),
        e("com.android.providers.settings", "Settings Storage", "Android", DebloatSafety.UNSAFE, "DANGEROUS: Core system settings database. Removing WILL bootloop the device."),
        e("com.android.providers.media", "Media Storage", "Android", DebloatSafety.UNSAFE, "DANGEROUS: Core storage/media indexing. Removing breaks gallery, downloads, and file pickers."),
        e("com.android.providers.media.module", "Media Provider Module", "Android", DebloatSafety.UNSAFE, "DANGEROUS: Android scoped-storage media provider. Removing breaks file access across apps."),
        e("com.android.packageinstaller", "Package Installer", "Android", DebloatSafety.UNSAFE, "DANGEROUS: Installs/uninstalls APKs. Removing prevents installing any apps."),
        e("com.google.android.packageinstaller", "Google Package Installer", "Google", DebloatSafety.UNSAFE, "DANGEROUS: Installs/uninstalls APKs. Removing prevents installing any apps."),
        e("com.android.permissioncontroller", "Permission Controller", "Android", DebloatSafety.UNSAFE, "DANGEROUS: Manages runtime permissions. Removing causes constant crashes and bootloops."),
        e("com.google.android.permissioncontroller", "Google Permission Controller", "Google", DebloatSafety.UNSAFE, "DANGEROUS: Manages runtime permissions. Removing causes constant crashes and bootloops."),
        e("com.android.keychain", "Key Chain", "Android", DebloatSafety.UNSAFE, "DANGEROUS: System certificate & credential storage. Removing breaks TLS, VPNs, and banking apps."),
        e("com.android.externalstorage", "External Storage", "Android", DebloatSafety.UNSAFE, "DANGEROUS: Manages internal/USB storage access. Removing breaks file managers and SAF."),
        e("com.android.documentsui", "Files (DocumentsUI)", "Android", DebloatSafety.UNSAFE, "DANGEROUS: System file picker used by all apps. Removing breaks uploading/selecting files."),
        e("com.android.bluetooth", "Bluetooth Stack", "Android", DebloatSafety.UNSAFE, "DANGEROUS: Core Android Bluetooth service. Removing permanently breaks Bluetooth."),
        e("com.android.networkstack", "Network Stack", "Android", DebloatSafety.UNSAFE, "DANGEROUS: Core DHCP/Wi-Fi/IP networking. Removing breaks all internet connectivity."),
        e("com.google.android.networkstack", "Google Network Stack", "Google", DebloatSafety.UNSAFE, "DANGEROUS: Core DHCP/Wi-Fi/IP networking. Removing breaks all internet connectivity."),
        e("com.android.se", "Secure Element", "Android", DebloatSafety.UNSAFE, "DANGEROUS: Hardware Secure Element service for SIM/NFC/eSE."),
        e("com.android.shell", "ADB Shell", "Android", DebloatSafety.UNSAFE, "DANGEROUS: Core ADB shell service. Removing breaks USB Debugging and ADB restore!"),
        e("com.google.android.webview", "Android System WebView", "Google", DebloatSafety.UNSAFE, "DANGEROUS: Renders web views inside banking, login, and system apps. Removing causes widespread crashes."),
        e("com.android.webview", "Android System WebView", "Android", DebloatSafety.UNSAFE, "DANGEROUS: Renders web views inside apps. Removing causes widespread crashes."),
        e("com.google.android.gms", "Google Play Services", "Google", DebloatSafety.UNSAFE, "DANGEROUS: Core Google services, push notifications, Play Integrity & banking APIs. Removing breaks most apps."),
        e("com.google.android.gsf", "Google Services Framework", "Google", DebloatSafety.UNSAFE, "DANGEROUS: Core Google account & Play Services framework. Removing breaks Play Store and Google sign-in."),
        e("com.oplus.launcher", "OnePlus System Launcher", "OnePlus / OPLUS", DebloatSafety.UNSAFE, "DANGEROUS: Home screen & recent-apps gesture navigation on OxygenOS. Removing breaks home screen & recents unless another launcher is set."),
        e("com.android.launcher3", "System Launcher", "Android", DebloatSafety.UNSAFE, "DANGEROUS: System home screen & recent-apps provider. Removing breaks navigation if no other launcher is default."),
        e("com.qualcomm.qti.telephonyservice", "Qualcomm Telephony Service", "Qualcomm", DebloatSafety.UNSAFE, "DANGEROUS: Modem/RIL bridge on Snapdragon phones. Removing breaks SIM, 5G/LTE, and calls."),
    )
}
