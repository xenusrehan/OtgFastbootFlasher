package com.example.otgfastbootflasher.core.adb

import com.example.otgfastbootflasher.core.device.TransitionContinuityEvidence

/**
 * A point-in-time reading of a connected device over ADB / Recovery / Sideload.
 *
 * Like [com.example.otgfastbootflasher.core.device.DeviceSnapshot], this is evidence of what the device reported in the
 * current connection session, not automatic trust. It becomes a [com.example.otgfastbootflasher.core.safety.VerifiedRecoveryIdentity]
 * only after [com.example.otgfastbootflasher.core.safety.IdentityVerifier.verifyRecovery] matches it against a verified
 * profile that permits sideloading.
 */
data class RecoverySnapshot(
    val state: AdbConnectionState,
    val device: String?,
    val product: String?,
    val model: String?,
    val board: String?,
    val serial: String?,
    val fingerprint: String?,
    val currentSlot: String?,
    val banner: String,
    val bannerProperties: Map<String, String>,
    val queriedProperties: Map<String, String>,
    val sessionId: Long,
    val capturedAtMs: Long,
    val consistent: Boolean = true,
    val inconsistencyReason: String? = null,
    val transitionEvidence: TransitionContinuityEvidence? = null,
) {
    /**
     * The target device identifier established by this reading: prefers explicit recovery `ro.product.device` or
     * `ro.product.name`, falling back to verified transition continuity evidence only when consistent and in sideload
     * mode where minimal `minadbd` banners may omit properties.
     */
    val effectiveTargetDevice: String?
        get() {
            if (!consistent) return null
            return device?.takeIf { it.isNotBlank() }
                ?: product?.takeIf { it.isNotBlank() }
                ?: transitionEvidence?.verifiedProduct?.takeIf { it.isNotBlank() && state == AdbConnectionState.SIDELOAD }
        }

    val isRecoveryOrSideload: Boolean
        get() = state == AdbConnectionState.SIDELOAD || state == AdbConnectionState.RECOVERY || state == AdbConnectionState.RESCUE

    /** Checks that the critical identity fields have not changed between verification and sideload execution. */
    fun identityMatches(other: RecoverySnapshot): Boolean =
        state == other.state &&
            effectiveTargetDevice == other.effectiveTargetDevice &&
            device == other.device &&
            product == other.product &&
            serial == other.serial
}

/**
 * Reads and cross-checks identity and recovery state from an [AdbClient].
 *
 * In `recovery::` or `device::` states, it queries read-only `ro.*` properties (asking `ro.product.device` twice to
 * catch mid-reading changes) and cross-checks them against the `CNXN` banner properties. In `sideload::` state, where
 * `minadbd` rejects `shell:getprop` requests, it relies on the `CNXN` banner properties and optional
 * [TransitionContinuityEvidence] from a preceding verified Fastboot/Fastbootd session.
 */
class RecoveryIdentityReader(
    private val client: AdbClient,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    fun read(
        sessionId: Long,
        usbSerial: String? = null,
        transitionEvidence: TransitionContinuityEvidence? = null,
        queryShellProperties: Boolean = true,
    ): RecoverySnapshot {
        val banner = client.lastBanner.orEmpty()
        val state = client.connectionState
        val bannerProps = client.lastBannerProperties

        val queried = LinkedHashMap<String, String>()
        var consistent = true
        var reason: String? = null

        val canQueryShell = queryShellProperties && (state == AdbConnectionState.RECOVERY || state == AdbConnectionState.DEVICE)
        if (canQueryShell) {
            val dev1 = queryPropOrNull("ro.product.device")
            for (prop in RECOVERY_PROPERTIES) {
                queryPropOrNull(prop)?.let { queried[prop] = it }
            }
            val dev2 = queryPropOrNull("ro.product.device")
            if (dev1 != dev2) {
                consistent = false
                reason = "Device reported ro.product.device '${dev1 ?: "(none)"}' and then '${dev2 ?: "(none)"}' within one reading"
            }
        }

        val bannerDevice = bannerProps["ro.product.device"]?.takeIf { it.isNotBlank() }
        val queriedDevice = (queried["ro.product.device"] ?: queried["ro.build.product"])?.takeIf { it.isNotBlank() }
        if (consistent && bannerDevice != null && queriedDevice != null && bannerDevice != queriedDevice) {
            consistent = false
            reason = "CNXN banner reports ro.product.device '$bannerDevice' but getprop returned '$queriedDevice'"
        }

        val bannerProduct = bannerProps["ro.product.name"]?.takeIf { it.isNotBlank() }
        val queriedProduct = queried["ro.product.name"]?.takeIf { it.isNotBlank() }
        if (consistent && bannerProduct != null && queriedProduct != null && bannerProduct != queriedProduct) {
            consistent = false
            reason = "CNXN banner reports ro.product.name '$bannerProduct' but getprop returned '$queriedProduct'"
        }

        val resolvedDevice = queriedDevice ?: bannerDevice
        val resolvedProduct = queriedProduct ?: bannerProduct
        val resolvedModel = (queried["ro.product.model"] ?: bannerProps["ro.product.model"])?.takeIf { it.isNotBlank() }
        val resolvedBoard = (queried["ro.product.board"] ?: bannerProps["ro.product.board"])?.takeIf { it.isNotBlank() }
        val resolvedSerial = (queried["ro.serialno"] ?: queried["ro.boot.serialno"] ?: bannerProps["ro.serialno"] ?: usbSerial)?.takeIf { it.isNotBlank() }
        val resolvedFingerprint = (queried["ro.build.fingerprint"] ?: bannerProps["ro.build.fingerprint"])?.takeIf { it.isNotBlank() }
        val rawSlot = (queried["ro.boot.slot_suffix"] ?: bannerProps["ro.boot.slot_suffix"])?.trim()?.removePrefix("_")?.takeIf { it.isNotBlank() }

        if (consistent && transitionEvidence != null) {
            if (transitionEvidence.serial != null && resolvedSerial != null && transitionEvidence.serial != resolvedSerial) {
                consistent = false
                reason = "Connected recovery device serial does not match the device from the preceding Fastboot session"
            }
            val liveTarget = resolvedDevice ?: resolvedProduct
            if (consistent && liveTarget != null &&
                liveTarget != transitionEvidence.verifiedProduct &&
                liveTarget !in transitionEvidence.acceptedDevices
            ) {
                consistent = false
                reason = "Recovery reports target '$liveTarget' which disagrees with the preceding Fastboot session product '${transitionEvidence.verifiedProduct}'"
            }
        }

        return RecoverySnapshot(
            state = state,
            device = resolvedDevice,
            product = resolvedProduct,
            model = resolvedModel,
            board = resolvedBoard,
            serial = resolvedSerial,
            fingerprint = resolvedFingerprint,
            currentSlot = rawSlot,
            banner = banner,
            bannerProperties = bannerProps,
            queriedProperties = queried,
            sessionId = sessionId,
            capturedAtMs = clock(),
            consistent = consistent,
            inconsistencyReason = reason,
            transitionEvidence = transitionEvidence,
        )
    }

    private fun queryPropOrNull(name: String): String? = try {
        client.getReadOnlyProperty(name)
    } catch (_: Exception) {
        null
    }

    companion object {
        val RECOVERY_PROPERTIES = listOf(
            "ro.product.device",
            "ro.product.name",
            "ro.product.model",
            "ro.product.board",
            "ro.build.product",
            "ro.build.fingerprint",
            "ro.build.version.release",
            "ro.build.id",
            "ro.boot.slot_suffix",
            "ro.boot.verifiedbootstate",
            "ro.serialno",
            "ro.boot.serialno",
        )
    }
}
