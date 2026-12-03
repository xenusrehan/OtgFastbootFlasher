package com.example.otgfastbootflasher.core.operations

/**
 * Result of the last FastbootD scan for OPLUS factory partitions, tied to the phone it was taken from.
 * [bundledStubInstalled] is true when `my_preload` on the phone is exactly the size of the app's built-in stub
 * (or the app itself just flashed the stub in this session).
 */
data class OplusScanResult(
    val serial: String?,
    val missing: List<String>,
    val bundledStubInstalled: Boolean = false,
)

/** What the bootloader-lock dialog should tell the user about `my_company` / `my_preload`. */
sealed class OplusLockStatus {
    /** No usable FastbootD scan of THIS phone in this session (never scanned, serial unknown, or another phone). */
    data object NotScanned : OplusLockStatus()
    /** A FastbootD scan of this phone found genuine-sized my_company/my_preload (or no profile expectation). */
    data object Clean : OplusLockStatus()
    data class Missing(val partitions: List<String>) : OplusLockStatus()
    /** The built-in `my_preload` stub (from another OnePlus model, never tested with a locked bootloader) is on this phone. */
    data object StubInstalled : OplusLockStatus()
}

object OplusLockCheck {
    /** Size in bytes of the built-in `my_preload.img` stub (see THIRD_PARTY_NOTICES.md). */
    const val BUNDLED_PRELOAD_STUB_BYTES = 2_150_400L

    /**
     * A scan only counts when its serial is known and equals [currentSerial]; anything else is [OplusLockStatus.NotScanned]
     * so the user is never told "clean" because of a scan of a different phone or no scan at all.
     */
    fun status(scan: OplusScanResult?, currentSerial: String?): OplusLockStatus {
        if (scan == null) return OplusLockStatus.NotScanned
        val scanSerial = scan.serial?.trim().orEmpty()
        val nowSerial = currentSerial?.trim().orEmpty()
        if (scanSerial.isEmpty() || nowSerial.isEmpty() || scanSerial != nowSerial) return OplusLockStatus.NotScanned
        if (scan.bundledStubInstalled) return OplusLockStatus.StubInstalled
        return if (scan.missing.isEmpty()) OplusLockStatus.Clean else OplusLockStatus.Missing(scan.missing)
    }

    /** True when `my_preload_<slot>` in the FastbootD variables is exactly the built-in stub's size. */
    fun detectBundledStub(deviceVars: Map<String, String>, currentSlot: String?): Boolean {
        val slot = currentSlot?.trim()?.lowercase()?.removePrefix("_")?.takeIf { it == "a" || it == "b" } ?: return false
        val size = SuperSpace.existingLogical(deviceVars)["my_preload_$slot"] ?: return false
        return size == BUNDLED_PRELOAD_STUB_BYTES
    }
}
