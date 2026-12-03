package com.example.otgfastbootflasher.core.device

enum class DeviceMode { ADB, FASTBOOT_BOOTLOADER, FASTBOOTD, RECOVERY, SIDELOAD, UNKNOWN }

/**
 * A point-in-time reading of what a connected device reports about itself.
 *
 * A snapshot is evidence, not trust: it says what the device *claimed*. It becomes a verified identity only
 * after [com.example.otgfastbootflasher.core.safety.IdentityVerifier] has matched it against a verified profile.
 *
 * Values are kept exactly as reported; nothing is normalised, lower-cased or mapped to another name.
 */
data class DeviceSnapshot(
    val mode: DeviceMode,
    val product: String?,
    val variant: String?,
    val serial: String?,
    /** true = `unlocked: yes`, false = `unlocked: no`, null = not reported or not understood. */
    val unlocked: Boolean?,
    val currentSlot: String?,
    val slotCount: Int?,
    val maxDownloadSize: Long?,
    val bootloaderVersion: String?,
    /** Connection generation this snapshot was taken in (changes on every reconnect). */
    val sessionId: Long,
    val capturedAtMs: Long,
    /** False when the device answered the same identity question differently within one reading. */
    val consistent: Boolean = true,
    val inconsistencyReason: String? = null,
    val rawVars: Map<String, String> = emptyMap(),
    /** Why `getvar:all` produced no variables (the phone's own answer), or null when it worked or was not asked. */
    val varAllNote: String? = null,
) {
    /** The fields that must not change between verification and a destructive step. */
    fun identityMatches(other: DeviceSnapshot): Boolean =
        mode == other.mode && product == other.product && variant == other.variant && serial == other.serial
}
