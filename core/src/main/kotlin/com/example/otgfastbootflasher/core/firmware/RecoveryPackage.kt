package com.example.otgfastbootflasher.core.firmware

import java.io.File
import java.io.IOException
import java.util.zip.ZipFile

/** Structural classification of a ZIP selected for Recovery / ADB Sideload. */
enum class RecoveryPackageFormat {
    /** Standard A/B seamless OTA package containing `payload.bin` (and typically `META-INF/com/android/metadata`). */
    AB_PAYLOAD_OTA,
    /** Recovery installer package containing `META-INF/com/google/android/updater-script` or `update-binary`. */
    UPDATER_SCRIPT_ROM,
    /** Archive of `.img` partition images meant for Fastboot, NOT a recovery-flashable ROM ZIP. */
    FASTBOOT_IMAGE_ARCHIVE,
    /** Archive that lacks any recognisable recovery installer structure. */
    UNRECOGNIZED_ARCHIVE,
}

enum class RecoveryCompatibilitySource {
    NONE,
    ANDROID_OTA_METADATA,
    UPDATER_SCRIPT_ASSERT,
    OTG_MANIFEST,
    ANDROID_INFO,
}

/**
 * Compatibility metadata extracted from a recovery-flashable ROM ZIP (`META-INF/com/android/metadata`,
 * `META-INF/com/google/android/updater-script`, `otg-manifest.txt`, or `android-info.txt`).
 */
data class RecoveryCompatibility(
    val source: RecoveryCompatibilitySource,
    val declaredDevices: Set<String>,
    val otaType: String? = null,
    val postBuild: String? = null,
    val postTimestamp: String? = null,
    val postSdkLevel: String? = null,
    val postSecurityPatchLevel: String? = null,
    val preBuild: String? = null,
    val preBuildIncremental: String? = null,
    val isIncrementalOta: Boolean = false,
    val hasOtaCert: Boolean = false,
    val unverifiableRequirements: List<String> = emptyList(),
    val rawMetadata: Map<String, String> = emptyMap(),
) {
    companion object {
        val NONE = RecoveryCompatibility(RecoveryCompatibilitySource.NONE, emptySet())
    }
}

/**
 * Inspected recovery-flashable ROM ZIP with its calculated SHA-256 and compatibility metadata.
 */
data class RecoveryPackage(
    val label: String,
    val file: File,
    val size: Long,
    /** Full archive SHA-256 computed by streaming the ZIP file; null if the file could not be read cleanly. */
    val sha256: String?,
    val format: RecoveryPackageFormat,
    val compatibility: RecoveryCompatibility,
    val problems: List<PackageProblem>,
    val entryNames: List<String>,
) {
    val hasBlockingProblems: Boolean get() = problems.any { it.blocking }
    val isSideloadableFormat: Boolean
        get() = format == RecoveryPackageFormat.AB_PAYLOAD_OTA || format == RecoveryPackageFormat.UPDATER_SCRIPT_ROM
}

/**
 * Inspects a user-selected ROM ZIP for ADB Sideload, verifies its structure and metadata entries without executing
 * anything, and calculates its full SHA-256.
 */
object RecoveryZipLoader {
    private const val METADATA_PATH = "meta-inf/com/android/metadata"
    private const val UPDATER_SCRIPT_PATH = "meta-inf/com/google/android/updater-script"
    private const val UPDATE_BINARY_PATH = "meta-inf/com/google/android/update-binary"
    private const val OTACERT_PATH = "meta-inf/com/android/otacert"
    private const val PAYLOAD_PROPERTIES_PATH = "payload_properties.txt"

    fun load(file: File, label: String = file.name, progress: LoadProgress = { _, _, _ -> }): RecoveryPackage {
        val problems = ArrayList<PackageProblem>()
        if (!file.isFile || file.length() <= 0L) {
            problems += PackageProblem("The selected ROM ZIP is missing or empty", blocking = true)
            return RecoveryPackage(label, file, 0L, null, RecoveryPackageFormat.UNRECOGNIZED_ARCHIVE, RecoveryCompatibility.NONE, problems, emptyList())
        }

        val inspection = ZipInspector.inspect(file)
        inspection.problems.forEach {
            problems += PackageProblem(it.message, blocking = true, entryName = it.entryName)
        }
        if (inspection.entries.isEmpty()) {
            if (problems.none { it.blocking }) {
                problems += PackageProblem("The archive contains no entries", blocking = true)
            }
            return RecoveryPackage(label, file, file.length(), null, RecoveryPackageFormat.UNRECOGNIZED_ARCHIVE, RecoveryCompatibility.NONE, problems, emptyList())
        }

        val byLowerName = inspection.entries.associateBy { it.name.lowercase() }
        val payloadEntries = inspection.entries.filter { it.name.substringAfterLast('/').lowercase() == "payload.bin" }
        val hasMetadata = METADATA_PATH in byLowerName
        val hasUpdaterScript = UPDATER_SCRIPT_PATH in byLowerName
        val hasUpdateBinary = UPDATE_BINARY_PATH in byLowerName
        val hasOtaCert = OTACERT_PATH in byLowerName || inspection.entries.any {
            val l = it.name.lowercase()
            l.startsWith("meta-inf/") && (l.endsWith(".rsa") || l.endsWith(".dsa") || l.endsWith(".ec"))
        }
        val hasImages = inspection.entries.any { it.kind == EntryKind.IMAGE }

        val format = when {
            payloadEntries.size == 1 && payloadEntries.single().name.lowercase() == "payload.bin" ->
                RecoveryPackageFormat.AB_PAYLOAD_OTA
            hasUpdaterScript || hasUpdateBinary ->
                RecoveryPackageFormat.UPDATER_SCRIPT_ROM
            hasImages ->
                RecoveryPackageFormat.FASTBOOT_IMAGE_ARCHIVE
            else ->
                RecoveryPackageFormat.UNRECOGNIZED_ARCHIVE
        }

        if (payloadEntries.size > 1) {
            problems += PackageProblem("Archive contains multiple payload.bin entries; refusing ambiguous package", blocking = true)
        } else if (payloadEntries.size == 1 && payloadEntries.single().name != "payload.bin") {
            problems += PackageProblem("payload.bin must be at the root of a recovery OTA archive (found '${payloadEntries.single().name}')", blocking = true)
        }

        when (format) {
            RecoveryPackageFormat.FASTBOOT_IMAGE_ARCHIVE ->
                problems += PackageProblem(
                    "This ZIP contains Fastboot partition .img files, not a recovery-flashable ROM package. Use Fastboot flashing for .img archives.",
                    blocking = true,
                )
            RecoveryPackageFormat.UNRECOGNIZED_ARCHIVE ->
                problems += PackageProblem(
                    "This ZIP is not a recognisable recovery-flashable ROM (missing payload.bin, META-INF/com/android/metadata, and updater-script).",
                    blocking = true,
                )
            RecoveryPackageFormat.AB_PAYLOAD_OTA -> {
                val payloadEntry = payloadEntries.single()
                if (payloadEntry.size < 24) {
                    problems += PackageProblem("payload.bin inside the ROM ZIP is too small (${payloadEntry.size} bytes)", blocking = true, entryName = payloadEntry.name)
                } else {
                    verifyPayloadHeaderInZip(file, payloadEntry, problems)
                }
            }
            RecoveryPackageFormat.UPDATER_SCRIPT_ROM -> {
                if (!hasUpdateBinary) {
                    problems += PackageProblem("Recovery ZIP has updater-script but is missing META-INF/com/google/android/update-binary", blocking = true)
                }
            }
        }

        // Verify CRC-32 and read small text metadata entries.
        val verifiedTexts = HashMap<String, String>()
        val textTargets = listOf(METADATA_PATH, UPDATER_SCRIPT_PATH, PAYLOAD_PROPERTIES_PATH, "otg-manifest.txt", "android-info.txt")
        for (targetKey in textTargets) {
            val entry = byLowerName[targetKey] ?: inspection.entries.firstOrNull { it.name.substringAfterLast('/').lowercase() == targetKey }
            if (entry != null) {
                val ver = ZipInspector.verifyEntry(file, entry)
                if (ver.problem != null) {
                    problems += PackageProblem("${entry.name}: ${ver.problem.message}", blocking = true, entryName = entry.name)
                } else {
                    ZipInspector.readSmallText(file, entry, maxBytes = 128 * 1024)?.let {
                        verifiedTexts[targetKey] = it
                    }
                }
            }
        }

        val compatibility = extractCompatibility(verifiedTexts, hasOtaCert, problems)
        if (format == RecoveryPackageFormat.AB_PAYLOAD_OTA || format == RecoveryPackageFormat.UPDATER_SCRIPT_ROM) {
            if (compatibility.declaredDevices.isEmpty()) {
                problems += PackageProblem(
                    "Package metadata does not declare a target device (missing pre-device in META-INF/com/android/metadata or device assert in updater-script).",
                    blocking = false,
                )
            }
            if (!hasOtaCert) {
                problems += PackageProblem("Package does not contain an OTA certificate in META-INF/ (recovery signature verification may reject it).", blocking = false)
            }
        }

        // Stream the entire ZIP file to compute its SHA-256 and confirm readability.
        var sha256: String? = null
        val fileLength = file.length()
        try {
            file.inputStream().use { input ->
                val (digest, bytesRead) = Sha256.digest(input) { done ->
                    progress("Calculating SHA-256 of $label", done, fileLength)
                }
                if (bytesRead != fileLength) {
                    problems += PackageProblem("Read $bytesRead bytes while hashing $label, but file size is $fileLength", blocking = true)
                } else {
                    sha256 = digest
                }
            }
        } catch (e: IOException) {
            problems += PackageProblem("Cannot read ROM ZIP to compute SHA-256: ${e.message}", blocking = true)
        }

        return RecoveryPackage(
            label = label,
            file = file,
            size = fileLength,
            sha256 = sha256,
            format = format,
            compatibility = compatibility,
            problems = problems,
            entryNames = inspection.entries.map { it.name },
        )
    }

    private fun verifyPayloadHeaderInZip(zipFile: File, payloadEntry: ZipEntryInfo, problems: MutableList<PackageProblem>) {
        try {
            ZipFile(zipFile).use { zf ->
                val e = zf.getEntry(payloadEntry.name) ?: run {
                    problems += PackageProblem("payload.bin entry could not be opened", blocking = true, entryName = payloadEntry.name)
                    return
                }
                zf.getInputStream(e).use { input ->
                    val head = BoundedIo.readAtMost(input, 20)
                    if (head.size < 20) {
                        problems += PackageProblem("payload.bin header is truncated", blocking = true, entryName = payloadEntry.name)
                        return
                    }
                    val magic = String(head, 0, 4, Charsets.US_ASCII)
                    if (magic != "CrAU") {
                        problems += PackageProblem("payload.bin has invalid magic '$magic' (expected 'CrAU')", blocking = true, entryName = payloadEntry.name)
                    }
                }
            }
        } catch (e: IOException) {
            problems += PackageProblem("Could not inspect payload.bin header: ${e.message}", blocking = true, entryName = payloadEntry.name)
        }
    }

    private fun extractCompatibility(
        texts: Map<String, String>,
        hasOtaCert: Boolean,
        problems: MutableList<PackageProblem>,
    ): RecoveryCompatibility {
        texts[METADATA_PATH]?.let { metaText ->
            return parseOtaMetadata(metaText, hasOtaCert)
        }
        texts[UPDATER_SCRIPT_PATH]?.let { scriptText ->
            return parseUpdaterScript(scriptText, hasOtaCert)
        }
        texts["otg-manifest.txt"]?.let { manifestText ->
            try {
                val parsed = FirmwareManifestParser.parseOtgManifest(manifestText)
                return RecoveryCompatibility(
                    source = RecoveryCompatibilitySource.OTG_MANIFEST,
                    declaredDevices = parsed.declaredProducts,
                    hasOtaCert = hasOtaCert,
                    unverifiableRequirements = parsed.unverifiableRequirements,
                )
            } catch (e: ManifestFormatException) {
                problems += PackageProblem("otg-manifest.txt is invalid: ${e.message}", blocking = true)
            }
        }
        texts["android-info.txt"]?.let { infoText ->
            val parsed = FirmwareManifestParser.parseAndroidInfo(infoText)
            return RecoveryCompatibility(
                source = RecoveryCompatibilitySource.ANDROID_INFO,
                declaredDevices = parsed.declaredProducts,
                hasOtaCert = hasOtaCert,
                unverifiableRequirements = parsed.unverifiableRequirements,
            )
        }
        return RecoveryCompatibility(
            source = RecoveryCompatibilitySource.NONE,
            declaredDevices = emptySet(),
            hasOtaCert = hasOtaCert,
        )
    }

    /**
     * Parses AOSP `META-INF/com/android/metadata` (`key=value` lines).
     * Example keys: `ota-type=AB`, `pre-device=dev1|dev2`, `pre-build=...`, `post-build=...`, `post-timestamp=...`.
     */
    fun parseOtaMetadata(text: String, hasOtaCert: Boolean = false): RecoveryCompatibility {
        val raw = LinkedHashMap<String, String>()
        text.lineSequence().forEach { line ->
            val trimmed = line.trim()
            if (trimmed.isEmpty() || trimmed.startsWith("#")) return@forEach
            val idx = trimmed.indexOf('=')
            if (idx > 0) {
                val k = trimmed.substring(0, idx).trim()
                val v = trimmed.substring(idx + 1).trim()
                raw[k] = v
            }
        }
        val devices = raw["pre-device"]
            .orEmpty()
            .split('|', ',')
            .map { it.trim() }
            .filter { it.isNotEmpty() && DEVICE_TOKEN.matches(it) }
            .toSet()

        val preBuild = raw["pre-build"]?.takeIf { it.isNotBlank() }
        val preBuildIncremental = raw["pre-build-incremental"]?.takeIf { it.isNotBlank() }
        val otaType = raw["ota-type"]?.takeIf { it.isNotBlank() }
        val isIncremental = preBuild != null || preBuildIncremental != null

        val unverifiable = ArrayList<String>()
        if (isIncremental) {
            unverifiable += "Incremental OTA requires base build ${preBuild ?: preBuildIncremental}"
        }

        return RecoveryCompatibility(
            source = RecoveryCompatibilitySource.ANDROID_OTA_METADATA,
            declaredDevices = devices,
            otaType = otaType,
            postBuild = raw["post-build"]?.takeIf { it.isNotBlank() },
            postTimestamp = raw["post-timestamp"]?.takeIf { it.isNotBlank() },
            postSdkLevel = raw["post-sdk-level"]?.takeIf { it.isNotBlank() },
            postSecurityPatchLevel = raw["post-security-patch-level"]?.takeIf { it.isNotBlank() },
            preBuild = preBuild,
            preBuildIncremental = preBuildIncremental,
            isIncrementalOta = isIncremental,
            hasOtaCert = hasOtaCert,
            unverifiableRequirements = unverifiable,
            rawMetadata = raw,
        )
    }

    /**
     * Extracts device assertions from a recovery `updater-script` without executing or interpreting Edify code.
     * Recognises standard `getprop("ro.product.device") == "<device>"`, `getprop("ro.build.product") == "<device>"`,
     * and `getprop("ro.product.name") == "<device>"` checks.
     */
    fun parseUpdaterScript(text: String, hasOtaCert: Boolean = false): RecoveryCompatibility {
        val devices = LinkedHashSet<String>()
        UPDATER_DEVICE_ASSERT.findAll(text).forEach { m ->
            val candidate = m.groupValues[2].trim()
            if (DEVICE_TOKEN.matches(candidate)) {
                devices += candidate
            }
        }
        return RecoveryCompatibility(
            source = if (devices.isNotEmpty()) RecoveryCompatibilitySource.UPDATER_SCRIPT_ASSERT else RecoveryCompatibilitySource.NONE,
            declaredDevices = devices,
            hasOtaCert = hasOtaCert,
        )
    }

    private val DEVICE_TOKEN = Regex("[A-Za-z0-9_.\\-]{1,48}")
    private val UPDATER_DEVICE_ASSERT = Regex(
        """getprop\s*\(\s*"(ro\.product\.device|ro\.build\.product|ro\.product\.name|ro\.product\.board)"\s*\)\s*==\s*"([A-Za-z0-9_.\-]{1,48})"""",
    )
}
