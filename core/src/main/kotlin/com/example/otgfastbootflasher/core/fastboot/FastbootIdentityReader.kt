package com.example.otgfastbootflasher.core.fastboot

import com.example.otgfastbootflasher.core.device.DeviceMode
import com.example.otgfastbootflasher.core.device.DeviceSnapshot

/** Reads identity-relevant variables from a device in Fastboot mode. Read-only. */
class FastbootIdentityReader(
    private val client: FastbootClient,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    /**
     * Takes a fresh reading. [includeAllVars] additionally runs `getvar:all` (slow on some devices) and cross-checks
     * its `product` against the direct answer.
     */
    fun read(sessionId: Long, includeAllVars: Boolean = false): DeviceSnapshot {
        val product1 = client.getVar("product")
        val variant = client.getVar("variant")
        val serial = client.getVar("serialno")
        val userspace = client.getVar("is-userspace")
        val unlockedRaw = client.getVar("unlocked")
        val slot = client.getVar("current-slot")
        val slotCount = client.getVar("slot-count")
        val maxDl = client.getVar("max-download-size")
        val blVersion = client.getVar("version-bootloader")
        val product2 = client.getVar("product") // asked twice on purpose: detects a device swap mid-reading

        var consistent = true
        var reason: String? = null
        if (product1 != product2) {
            consistent = false
            reason = "Device reported product '${product1 ?: "(none)"}' and then '${product2 ?: "(none)"}' within one reading"
        }
        var raw = emptyMap<String, String>()
        if (includeAllVars) {
            val all = client.getVarAll()
            raw = all.toMap()
            val allProducts = all.filter { it.first == "product" }.map { it.second }.toSet()
            if (consistent && allProducts.isNotEmpty() && (allProducts.size > 1 || product1 !in allProducts)) {
                consistent = false
                reason = "getvar:all lists product ${allProducts.joinToString("/") { "'$it'" }} but getvar:product returned '${product1 ?: "(none)"}'"
            }
        }
        val mode = when (userspace?.trim()?.lowercase()) {
            "yes" -> DeviceMode.FASTBOOTD
            "no" -> DeviceMode.FASTBOOT_BOOTLOADER
            else -> DeviceMode.UNKNOWN // a device that does not say is not assumed to be a plain bootloader
        }
        return DeviceSnapshot(
            mode = mode,
            product = product1?.takeIf { it.isNotBlank() },
            variant = variant?.takeIf { it.isNotBlank() },
            serial = serial?.takeIf { it.isNotBlank() },
            unlocked = when (unlockedRaw?.trim()?.lowercase()) { "yes", "true" -> true; "no", "false" -> false; else -> null },
            currentSlot = slot?.takeIf { it.isNotBlank() },
            slotCount = slotCount?.trim()?.toIntOrNull(),
            maxDownloadSize = parseSize(maxDl),
            bootloaderVersion = blVersion?.takeIf { it.isNotBlank() },
            sessionId = sessionId,
            capturedAtMs = clock(),
            consistent = consistent,
            inconsistencyReason = reason,
            rawVars = raw,
        )
    }

    companion object {
        /** `max-download-size` is hex with a 0x prefix on most devices, decimal on some. */
        fun parseSize(v: String?): Long? {
            val t = v?.trim() ?: return null
            return if (t.startsWith("0x", ignoreCase = true)) t.substring(2).toLongOrNull(16) else t.toLongOrNull()
        }
    }
}
