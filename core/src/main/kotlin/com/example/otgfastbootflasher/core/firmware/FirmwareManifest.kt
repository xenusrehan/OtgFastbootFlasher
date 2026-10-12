package com.example.otgfastbootflasher.core.firmware

import com.example.otgfastbootflasher.core.fastboot.FastbootClient

enum class CompatibilitySource { NONE, ANDROID_INFO, OTG_MANIFEST }

/**
 * What a firmware package *declares* about the devices it is for. Declarations are claims made by whoever built the
 * package; they only count as trusted if the package matched a checksum the user obtained independently
 * (see [com.example.otgfastbootflasher.core.safety.SafetyPolicy]).
 */
data class FirmwareCompatibility(
    val source: CompatibilitySource,
    val declaredProducts: Set<String>,
    val bootloaderVersions: Set<String>,
    /** Requirements the package states that this app has no way to check (e.g. baseband versions). */
    val unverifiableRequirements: List<String>,
    /** File name -> hash declared by an OTG manifest. */
    val imageHashes: Map<String, String>,
    /** File name -> partition declared by an OTG manifest. */
    val imagePartitions: Map<String, String>,
) {
    companion object {
        val NONE = FirmwareCompatibility(CompatibilitySource.NONE, emptySet(), emptySet(), emptyList(), emptyMap(), emptyMap())
    }
}

class ManifestFormatException(message: String) : Exception(message)

object FirmwareManifestParser {
    /**
     * AOSP `android-info.txt`: `require board=a|b` (compared with the Fastboot `product`) and
     * `require version-bootloader=x|y`. Other `require` lines are reported as unverifiable.
     */
    fun parseAndroidInfo(text: String): FirmwareCompatibility {
        val products = LinkedHashSet<String>()
        val bootloaders = LinkedHashSet<String>()
        val unverifiable = ArrayList<String>()
        text.lineSequence().map { it.trim() }.filter { it.startsWith("require ") }.forEach { line ->
            val body = line.removePrefix("require ").trim()
            val eq = body.indexOf('=')
            if (eq <= 0) { unverifiable += line; return@forEach }
            val key = body.substring(0, eq).trim()
            val values = body.substring(eq + 1).split('|').map { it.trim() }.filter { it.isNotEmpty() }
            when (key) {
                "board", "product" -> products += values
                "version-bootloader" -> bootloaders += values
                else -> unverifiable += line
            }
        }
        return FirmwareCompatibility(CompatibilitySource.ANDROID_INFO, products, bootloaders, unverifiable, emptyMap(), emptyMap())
    }

    /**
     * OTG manifest (`otg-manifest.txt`), strict format:
     * ```
     * manifest-format: 1
     * product: avalon            # comma-separated accepted Fastboot product values
     * bootloader-version: 1,2    # optional
     * image: boot.img -> boot sha256=<64 hex>
     * ```
     */
    fun parseOtgManifest(text: String): FirmwareCompatibility {
        var format: String? = null
        val products = LinkedHashSet<String>()
        val bootloaders = LinkedHashSet<String>()
        val hashes = LinkedHashMap<String, String>()
        val partitions = LinkedHashMap<String, String>()
        text.lineSequence().forEachIndexed { i, raw ->
            val line = raw.trim()
            if (line.isEmpty() || line.startsWith("#")) return@forEachIndexed
            val idx = line.indexOf(':')
            if (idx <= 0) throw ManifestFormatException("Line ${i + 1}: expected 'key: value'")
            val key = line.substring(0, idx).trim()
            val value = line.substring(idx + 1).trim()
            when (key) {
                "manifest-format" -> format = value
                "product" -> products += value.split(',').map { it.trim() }.filter { it.isNotEmpty() }
                "bootloader-version" -> bootloaders += value.split(',').map { it.trim() }.filter { it.isNotEmpty() }
                "image" -> {
                    val m = IMAGE_LINE.matchEntire(value) ?: throw ManifestFormatException("Line ${i + 1}: expected 'image: <file> -> <partition> sha256=<hex>'")
                    val (file, partition, hash) = m.destructured
                    if (!FastbootClient.isValidPartitionName(partition)) throw ManifestFormatException("Line ${i + 1}: invalid partition name")
                    if (!Hex.isSha256(hash)) throw ManifestFormatException("Line ${i + 1}: invalid sha256")
                    if (hashes.put(file, hash.lowercase()) != null) throw ManifestFormatException("Line ${i + 1}: duplicate image '$file'")
                    partitions[file] = partition
                }
                else -> throw ManifestFormatException("Line ${i + 1}: unknown key '$key'")
            }
        }
        if (format != "1") throw ManifestFormatException("manifest-format must be 1")
        if (products.isEmpty()) throw ManifestFormatException("product is required")
        return FirmwareCompatibility(CompatibilitySource.OTG_MANIFEST, products, bootloaders, emptyList(), hashes, partitions)
    }

    private val IMAGE_LINE = Regex("(\\S+)\\s*->\\s*(\\S+)\\s+sha256=(\\S+)")
}
