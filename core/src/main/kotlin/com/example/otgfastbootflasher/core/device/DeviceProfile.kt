package com.example.otgfastbootflasher.core.device

import com.example.otgfastbootflasher.core.fastboot.FastbootClient

enum class Verification { UNVERIFIED, VERIFIED }

/**
 * A device-specific compatibility profile: which Fastboot `product` values identify the device, and which
 * partitions may be touched. See docs/DEVICE_PROFILES.md for the file format and the verification procedure.
 *
 * Nothing here is inferred: [fastbootProducts] are compared *exactly* with what the device reports. There is no
 * alias table, no case folding and no mapping from marketing names or chipsets to product values.
 */
data class DeviceProfile(
    val id: String,
    val marketingName: String,
    /** Retail model number, informational only (never used for matching). */
    val model: String?,
    val fastbootProducts: Set<String>,
    /** Empty = no constraint on `variant`. */
    val fastbootVariants: Set<String>,
    val verification: Verification,
    /** Required for VERIFIED profiles: where/how the identity values were independently established. */
    val evidence: String?,
    val flashAllowlist: Set<String>,
    val eraseAllowlist: Set<String>,
    /** Boot-chain / calibration partitions this reviewed procedure explicitly allows to be modified. */
    val criticalPermitted: Set<String>,
    val allowUnlock: Boolean,
    val allowSlotChange: Boolean,
    val notes: String?,
    /** Whether an image larger than the device's download limit may be sent in sparse pieces. Default false. */
    val allowChunkedDownload: Boolean = false,
    /** Whether recovery ADB sideload is permitted for this profile. Default false. */
    val allowSideload: Boolean = false,
    /** Optional explicit recovery/sideload device identifiers; when empty, [fastbootProducts] are used. */
    val sideloadDevices: Set<String> = emptySet(),
    /**
     * Extra `product` values accepted ONLY while the phone is in userspace FastbootD (`is-userspace: yes`). Some phones
     * report their bootloader codename in bootloader Fastboot but their Android device name in FastbootD, because
     * FastbootD is served from the running recovery/OS image. In bootloader mode these values are NOT accepted.
     * Empty by default.
     */
    val fastbootdProducts: Set<String> = emptySet(),
) {
    val isVerified: Boolean get() = verification == Verification.VERIFIED
    val acceptedSideloadDevices: Set<String> get() = if (sideloadDevices.isNotEmpty()) sideloadDevices else fastbootProducts
}

class ProfileFormatException(message: String) : Exception(message)

object DeviceProfileParser {
    private val ID = Regex("[a-z0-9][a-z0-9._\\-]{0,63}")
    private val PRODUCT = Regex("[A-Za-z0-9_.\\-]{1,48}")
    private val KEYS = setOf(
        "profile-format", "id", "marketing-name", "model", "fastboot-product", "fastboot-variant", "verification",
        "evidence", "flash-allowlist", "erase-allowlist", "critical-partitions-permitted", "allow-unlock",
        "allow-slot-change", "allow-chunked-download", "allow-sideload", "sideload-devices", "fastbootd-product", "notes",
    )

    /** Strict parser: unknown keys, duplicate keys, bad values and VERIFIED-without-evidence are all errors. */
    fun parse(text: String): DeviceProfile {
        val map = LinkedHashMap<String, String>()
        text.lineSequence().forEachIndexed { i, raw ->
            val line = raw.trim()
            if (line.isEmpty() || line.startsWith("#")) return@forEachIndexed
            val idx = line.indexOf(':')
            if (idx <= 0) throw ProfileFormatException("Line ${i + 1}: expected 'key: value'")
            val key = line.substring(0, idx).trim()
            val value = line.substring(idx + 1).trim()
            if (key !in KEYS) throw ProfileFormatException("Line ${i + 1}: unknown key '$key'")
            if (map.put(key, value) != null) throw ProfileFormatException("Line ${i + 1}: duplicate key '$key'")
        }
        if (map["profile-format"] != "1") throw ProfileFormatException("profile-format must be 1")
        val id = map["id"].orEmpty()
        if (!ID.matches(id)) throw ProfileFormatException("Invalid or missing id")
        val marketing = map["marketing-name"].orEmpty().ifBlank { throw ProfileFormatException("marketing-name is required") }

        val products = list(map["fastboot-product"])
        if (products.isEmpty()) throw ProfileFormatException("fastboot-product is required")
        products.forEach { if (!PRODUCT.matches(it)) throw ProfileFormatException("Invalid fastboot-product '$it'") }
        val variants = list(map["fastboot-variant"])
        variants.forEach { if (!PRODUCT.matches(it)) throw ProfileFormatException("Invalid fastboot-variant '$it'") }
        val fastbootdProducts = list(map["fastbootd-product"])
        fastbootdProducts.forEach { if (!PRODUCT.matches(it)) throw ProfileFormatException("Invalid fastbootd-product '$it'") }
        val sideloadDevs = list(map["sideload-devices"])
        sideloadDevs.forEach { if (!PRODUCT.matches(it)) throw ProfileFormatException("Invalid sideload-devices '$it'") }

        val verification = when (map["verification"]?.lowercase()) {
            "unverified" -> Verification.UNVERIFIED
            "verified" -> Verification.VERIFIED
            else -> throw ProfileFormatException("verification must be 'unverified' or 'verified'")
        }
        val evidence = map["evidence"]?.takeIf { it.isNotBlank() }
        if (verification == Verification.VERIFIED && evidence == null) {
            throw ProfileFormatException("A verified profile must state its evidence")
        }
        val flash = partitions(map["flash-allowlist"], "flash-allowlist")
        val erase = partitions(map["erase-allowlist"], "erase-allowlist")
        val critical = partitions(map["critical-partitions-permitted"], "critical-partitions-permitted")
        return DeviceProfile(
            id = id,
            marketingName = marketing,
            model = map["model"]?.takeIf { it.isNotBlank() },
            fastbootProducts = products.toSet(),
            fastbootVariants = variants.toSet(),
            verification = verification,
            evidence = evidence,
            flashAllowlist = flash,
            eraseAllowlist = erase,
            criticalPermitted = critical,
            allowUnlock = bool(map["allow-unlock"], "allow-unlock"),
            allowSlotChange = bool(map["allow-slot-change"], "allow-slot-change"),
            notes = map["notes"]?.takeIf { it.isNotBlank() },
            allowChunkedDownload = bool(map["allow-chunked-download"], "allow-chunked-download"),
            allowSideload = bool(map["allow-sideload"], "allow-sideload"),
            sideloadDevices = sideloadDevs.toSet(),
            fastbootdProducts = fastbootdProducts.toSet(),
        )
    }

    private fun list(v: String?): List<String> =
        v.orEmpty().split(',').map { it.trim() }.filter { it.isNotEmpty() }

    private fun partitions(v: String?, key: String): Set<String> {
        val items = list(v)
        items.forEach {
            if (!FastbootClient.isValidPartitionName(it)) throw ProfileFormatException("Invalid partition name '$it' in $key")
        }
        return items.toSet()
    }

    private fun bool(v: String?, key: String): Boolean = when (v?.lowercase()) {
        null, "", "false" -> false
        "true" -> true
        else -> throw ProfileFormatException("$key must be true or false")
    }
}

/** Partition classification used by the safety policy and restore planner. Names are compared after removing an `_a`/`_b` slot suffix. */
object PartitionClasses {
    private val SLOT_SUFFIX = Regex("_[ab]$")

    fun base(partition: String): String = partition.replace(SLOT_SUFFIX, "")

    /** Virtual A/B keeps a snapshot of an updating partition as `<partition>-cow` (e.g. `system_a-cow`), inside `super`. */
    const val COW_SUFFIX = "-cow"
    fun isSnapshotCow(name: String): Boolean = name.length > COW_SUFFIX.length && name.endsWith(COW_SUFFIX)
    fun cowStem(name: String): String = name.removeSuffix(COW_SUFFIX)

    /** Bootloader chain, radio/calibration and identity partitions plus the user's data. Modifying these needs an explicit permit. */
    val CRITICAL_BASES: Set<String> = setOf(
        // user data
        "userdata", "metadata",
        // bootloader chain
        "bootloader", "xbl", "xbl_config", "xbl_ramdump", "abl", "aboot", "sbl1", "sbl2", "sbl3", "tz", "hyp", "rpm",
        "keymaster", "devcfg", "aop", "aop_config", "imagefv", "uefisecapp", "qupfw", "shrm", "cpucp", "multiimgoem",
        "lk", "preloader", "tee", "trustzone",
        // radio, calibration, identity
        "modem", "modemst1", "modemst2", "fsg", "fsc", "persist", "efs", "devinfo", "nvdata", "nvram", "proinfo",
        "protect1", "protect2", "frp", "misc", "seccfg",
    )

    /** Partitions that hold the user's data and the keys that unlock it. Erasing them is a factory reset. */
    val USER_DATA_BASES: Set<String> = setOf("userdata", "metadata")

    /**
     * Radio and DSP firmware images that are not in [CRITICAL_BASES] but are still firmware, not part of the Android system.
     * Like the critical ones they are only flashed from the bootloader's own fastboot.
     */
    val EXTRA_FIRMWARE_BASES: Set<String> = setOf("dsp", "bluetooth")

    /** Dynamic (logical) partitions that live inside `super` and can only be managed/flashed in userspace FastbootD. */
    val LOGICAL_BASES: Set<String> = setOf(
        "system", "system_ext", "system_dlkm", "product", "vendor", "vendor_dlkm", "odm", "odm_dlkm",
        "my_bigball", "my_carrier", "my_company", "my_engineering", "my_heytap", "my_manifest",
        "my_preload", "my_product", "my_region", "my_stock",
    )

    /** Ordered physical boot, AVB, and recovery partitions flashed in Phase 1 before rebooting into FastbootD. */
    val BOOTLOADER_PHYSICAL_ORDER: List<String> = listOf(
        "vbmeta", "vbmeta_system", "vbmeta_vendor", "dtbo", "boot", "init_boot", "vendor_boot", "recovery",
    )

    val BOOTLOADER_PHYSICAL_BASES: Set<String> = BOOTLOADER_PHYSICAL_ORDER.toSet()

    private val UNSLOTTED_BASES: Set<String> = setOf("super", "userdata", "metadata", "cache", "misc", "persist", "frp")

    fun isCritical(partition: String): Boolean = base(partition) in CRITICAL_BASES

    fun isLogical(partition: String): Boolean = base(partition) in LOGICAL_BASES

    fun isUserData(partition: String): Boolean = base(partition) in USER_DATA_BASES

    /** Firmware (boot chain, radio, calibration, DSP). Flashed only from bootloader fastboot, never from FastbootD. */
    fun isFirmware(partition: String): Boolean =
        (isCritical(partition) && !isUserData(partition)) || base(partition) in EXTRA_FIRMWARE_BASES

    fun isBootloaderPhysical(partition: String): Boolean = base(partition) in BOOTLOADER_PHYSICAL_BASES

    /** Normalizes Fastboot `current-slot` values (`"a"`, `"_a"`, `"slot_a"`, `"A"`, `"b"`, `"_b"`, `"B"`) to `"a"` or `"b"`. */
    fun normalizeSlot(rawSlot: String?): String? {
        val cleaned = rawSlot?.trim()?.lowercase()?.removePrefix("slot")?.removePrefix("_")?.removePrefix("-") ?: return null
        return cleaned.takeIf { it == "a" || it == "b" }
    }

    /** Appends `_a` or `_b` for slotted partitions when [slot] normalizes to `"a"` or `"b"`. */
    fun withSlot(partitionOrBase: String, slot: String?): String {
        val b = base(partitionOrBase)
        val cleanSlot = normalizeSlot(slot) ?: return partitionOrBase
        if (b in UNSLOTTED_BASES) return b
        return "${b}_$cleanSlot"
    }
}
