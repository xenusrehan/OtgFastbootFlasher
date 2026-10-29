package com.example.otgfastbootflasher.core.device

import com.example.otgfastbootflasher.core.adb.AdbConnectionState
import com.example.otgfastbootflasher.core.adb.RecoverySnapshot
import com.example.otgfastbootflasher.core.operations.RebootTarget
import com.example.otgfastbootflasher.core.safety.VerifiedIdentity

enum class TransitionPhase {
    IDLE,
    AWAITING_DISCONNECT,
    AWAITING_RECONNECT,
    RECONNECTED_NEEDS_VERIFY,
    RECONNECTED_VERIFIED,
    IDENTITY_MISMATCH,
}

/**
 * Identity evidence captured from a verified session immediately before a mode transition (e.g. Fastboot -> Fastbootd
 * or Fastboot/Fastbootd -> Recovery/Sideload).
 *
 * This never bypasses re-verification in the new session: it is used to detect whether a different phone was plugged in
 * during the reboot and to cross-check identity continuity across modes.
 */
data class TransitionContinuityEvidence(
    val fromMode: DeviceMode,
    val fromSessionId: Long,
    val verifiedProduct: String,
    val variant: String?,
    val serial: String?,
    val profileId: String,
    val capturedAtMs: Long,
    /** All product and recovery/sideload identifiers accepted for this device profile across modes. */
    val acceptedDevices: Set<String> = setOf(verifiedProduct),
)

data class TransitionStatus(
    val phase: TransitionPhase,
    val fromMode: DeviceMode?,
    val expectedTargetModes: Set<DeviceMode>,
    val actualMode: DeviceMode?,
    val previousSessionId: Long?,
    val currentSessionId: Long?,
    val continuityEvidence: TransitionContinuityEvidence?,
    val message: String,
    val warning: String? = null,
) {
    val requiresVerification: Boolean
        get() = phase == TransitionPhase.AWAITING_DISCONNECT ||
            phase == TransitionPhase.AWAITING_RECONNECT ||
            phase == TransitionPhase.RECONNECTED_NEEDS_VERIFY ||
            phase == TransitionPhase.IDENTITY_MISMATCH
}

/**
 * Coordinates disconnect/reconnect transitions between Fastboot (bootloader), Fastbootd (userspace), and Recovery /
 * ADB Sideload.
 *
 * When a device switches modes, it detaches from the USB bus and re-enumerates with a new USB interface and connection
 * session. This coordinator tracks the expected transition, invalidates old session verification upon disconnect,
 * verifies that the new session ID strictly advances, and checks that the reconnected device has not been swapped for
 * a different device.
 */
class DeviceTransitionCoordinator(
    private val clock: () -> Long = System::currentTimeMillis,
) {
    var status: TransitionStatus = idleStatus()
        private set

    fun reset() {
        status = idleStatus()
    }

    /**
     * Records that the connected device in [fromMode] (session [currentSessionId]) is transitioning toward [target].
     */
    fun beginTransition(
        fromMode: DeviceMode,
        target: RebootTarget,
        currentSessionId: Long,
        verifiedIdentity: VerifiedIdentity? = null,
        fallbackSerial: String? = null,
    ): TransitionStatus {
        val expected = expectedModesFor(target)
        val evidence = if (verifiedIdentity != null &&
            verifiedIdentity.snapshot.sessionId == currentSessionId &&
            verifiedIdentity.snapshot.product != null
        ) {
            TransitionContinuityEvidence(
                fromMode = fromMode,
                fromSessionId = currentSessionId,
                verifiedProduct = verifiedIdentity.snapshot.product,
                variant = verifiedIdentity.snapshot.variant,
                serial = verifiedIdentity.snapshot.serial ?: fallbackSerial,
                profileId = verifiedIdentity.profile.id,
                capturedAtMs = clock(),
                acceptedDevices = verifiedIdentity.profile.fastbootProducts + verifiedIdentity.profile.fastbootdProducts + verifiedIdentity.profile.acceptedSideloadDevices,
            )
        } else {
            null
        }
        status = TransitionStatus(
            phase = TransitionPhase.AWAITING_DISCONNECT,
            fromMode = fromMode,
            expectedTargetModes = expected,
            actualMode = null,
            previousSessionId = currentSessionId,
            currentSessionId = currentSessionId,
            continuityEvidence = evidence,
            message = "Waiting for device to leave ${modeName(fromMode)} and reboot into ${expected.joinToString(" / ") { modeName(it) }}...",
        )
        return status
    }

    /**
     * Records a manual mode transition where the user is rebooting a verified Fastboot/Fastbootd device into
     * Recovery / ADB Sideload via hardware buttons or the recovery menu.
     */
    fun prepareForRecoveryTransition(
        fromSnapshot: DeviceSnapshot,
        verifiedIdentity: VerifiedIdentity?,
    ): TransitionStatus {
        return beginTransition(
            fromMode = fromSnapshot.mode,
            target = RebootTarget.SIDELOAD,
            currentSessionId = fromSnapshot.sessionId,
            verifiedIdentity = verifiedIdentity,
            fallbackSerial = fromSnapshot.serial,
        )
    }

    /**
     * Called when the USB connection drops (either as part of an expected reboot or an unexpected cable unplug).
     */
    fun onDisconnected(disconnectedSessionId: Long): TransitionStatus {
        val cur = status
        status = if (cur.phase == TransitionPhase.AWAITING_DISCONNECT || cur.phase == TransitionPhase.AWAITING_RECONNECT) {
            cur.copy(
                phase = TransitionPhase.AWAITING_RECONNECT,
                actualMode = null,
                currentSessionId = null,
                message = "Device left ${cur.fromMode?.let { modeName(it) } ?: "USB bus"}. Waiting for reconnect in ${cur.expectedTargetModes.joinToString(" / ") { modeName(it) }}...",
            )
        } else {
            TransitionStatus(
                phase = TransitionPhase.AWAITING_RECONNECT,
                fromMode = cur.actualMode ?: cur.fromMode,
                expectedTargetModes = emptySet(),
                actualMode = null,
                previousSessionId = disconnectedSessionId,
                currentSessionId = null,
                continuityEvidence = cur.continuityEvidence,
                message = "Device disconnected (session #$disconnectedSessionId ended). Reconnect and verify identity again before continuing.",
            )
        }
        return status
    }

    /**
     * Called when a Fastboot / Fastbootd interface connects and its snapshot is read.
     */
    fun onFastbootConnected(newSessionId: Long, snapshot: DeviceSnapshot): TransitionStatus {
        val cur = status
        val prevSession = cur.previousSessionId
        if (prevSession != null && newSessionId <= prevSession) {
            status = cur.copy(
                phase = TransitionPhase.IDENTITY_MISMATCH,
                actualMode = snapshot.mode,
                currentSessionId = newSessionId,
                continuityEvidence = null,
                message = "Session ID did not advance on reconnect ($newSessionId <= $prevSession); refusing stale session.",
                warning = "Session counter did not advance after reconnect.",
            )
            return status
        }
        val ev = cur.continuityEvidence
        if (ev != null) {
            if (ev.serial != null && snapshot.serial != null && ev.serial != snapshot.serial) {
                status = cur.copy(
                    phase = TransitionPhase.IDENTITY_MISMATCH,
                    actualMode = snapshot.mode,
                    currentSessionId = newSessionId,
                    continuityEvidence = null,
                    message = "Different device detected after reconnect: serial changed during transition.",
                    warning = "The reconnected device serial does not match the device that was connected before the mode change.",
                )
                return status
            }
            if (snapshot.product != null && snapshot.product != ev.verifiedProduct && snapshot.product !in ev.acceptedDevices) {
                status = cur.copy(
                    phase = TransitionPhase.IDENTITY_MISMATCH,
                    actualMode = snapshot.mode,
                    currentSessionId = newSessionId,
                    continuityEvidence = null,
                    message = "Device product changed across mode transition (was '${ev.verifiedProduct}', now '${snapshot.product}').",
                    warning = "Product mismatch after reconnect: expected '${ev.verifiedProduct}', got '${snapshot.product}'.",
                )
                return status
            }
        }
        val unexpectedModeWarning = if (cur.expectedTargetModes.isNotEmpty() && snapshot.mode !in cur.expectedTargetModes) {
            "Expected device to reconnect in ${cur.expectedTargetModes.joinToString(" / ") { modeName(it) }}, but it connected in ${modeName(snapshot.mode)}."
        } else {
            null
        }
        status = TransitionStatus(
            phase = TransitionPhase.RECONNECTED_NEEDS_VERIFY,
            fromMode = cur.fromMode,
            expectedTargetModes = cur.expectedTargetModes,
            actualMode = snapshot.mode,
            previousSessionId = prevSession,
            currentSessionId = newSessionId,
            continuityEvidence = ev,
            message = "Connected in ${modeName(snapshot.mode)} (session #$newSessionId). Verify identity in this mode before running operations.",
            warning = unexpectedModeWarning,
        )
        return status
    }

    /**
     * Called when an ADB / Recovery / Sideload interface connects and its [RecoverySnapshot] is read.
     */
    fun onRecoveryConnected(newSessionId: Long, snapshot: RecoverySnapshot): TransitionStatus {
        val cur = status
        val prevSession = cur.previousSessionId
        val actualMode = when (snapshot.state) {
            AdbConnectionState.SIDELOAD -> DeviceMode.SIDELOAD
            AdbConnectionState.RECOVERY, AdbConnectionState.RESCUE -> DeviceMode.RECOVERY
            AdbConnectionState.DEVICE -> DeviceMode.ADB
            AdbConnectionState.UNKNOWN -> DeviceMode.UNKNOWN
        }
        if (prevSession != null && newSessionId <= prevSession) {
            status = cur.copy(
                phase = TransitionPhase.IDENTITY_MISMATCH,
                actualMode = actualMode,
                currentSessionId = newSessionId,
                continuityEvidence = null,
                message = "Session ID did not advance on reconnect ($newSessionId <= $prevSession); refusing stale session.",
                warning = "Session counter did not advance after reconnect.",
            )
            return status
        }
        val ev = cur.continuityEvidence
        if (ev != null) {
            if (ev.serial != null && snapshot.serial != null && ev.serial != snapshot.serial) {
                status = cur.copy(
                    phase = TransitionPhase.IDENTITY_MISMATCH,
                    actualMode = actualMode,
                    currentSessionId = newSessionId,
                    continuityEvidence = null,
                    message = "Different device detected after transition to ${modeName(actualMode)}: serial changed.",
                    warning = "The reconnected device serial does not match the device from the previous Fastboot session.",
                )
                return status
            }
            val reported = snapshot.device ?: snapshot.product
            if (reported != null &&
                reported != ev.verifiedProduct &&
                reported !in ev.acceptedDevices
            ) {
                status = cur.copy(
                    phase = TransitionPhase.IDENTITY_MISMATCH,
                    actualMode = actualMode,
                    currentSessionId = newSessionId,
                    continuityEvidence = null,
                    message = "Device target changed across transition to ${modeName(actualMode)} (was '${ev.verifiedProduct}', now '$reported').",
                    warning = "Device mismatch after transition: expected '${ev.verifiedProduct}', got '$reported'.",
                )
                return status
            }
        }
        val unexpectedModeWarning = if (cur.expectedTargetModes.isNotEmpty() && actualMode !in cur.expectedTargetModes) {
            "Expected ${cur.expectedTargetModes.joinToString(" / ") { modeName(it) }}, but device connected in ${modeName(actualMode)}."
        } else {
            null
        }
        status = TransitionStatus(
            phase = TransitionPhase.RECONNECTED_NEEDS_VERIFY,
            fromMode = cur.fromMode,
            expectedTargetModes = cur.expectedTargetModes,
            actualMode = actualMode,
            previousSessionId = prevSession,
            currentSessionId = newSessionId,
            continuityEvidence = ev,
            message = "Connected in ${modeName(actualMode)} (session #$newSessionId). Verify recovery identity before sideloading.",
            warning = unexpectedModeWarning,
        )
        return status
    }

    /**
     * Marks the current session [sessionId] as verified in [mode].
     */
    fun onVerified(sessionId: Long, mode: DeviceMode): TransitionStatus {
        val cur = status
        if (cur.phase == TransitionPhase.IDENTITY_MISMATCH && cur.currentSessionId == sessionId) {
            return cur
        }
        status = cur.copy(
            phase = TransitionPhase.RECONNECTED_VERIFIED,
            actualMode = mode,
            currentSessionId = sessionId,
            message = "Device verified in ${modeName(mode)} (session #$sessionId).",
        )
        return status
    }

    companion object {
        fun expectedModesFor(target: RebootTarget): Set<DeviceMode> = when (target) {
            RebootTarget.BOOTLOADER -> setOf(DeviceMode.FASTBOOT_BOOTLOADER)
            RebootTarget.FASTBOOTD -> setOf(DeviceMode.FASTBOOTD)
            RebootTarget.RECOVERY -> setOf(DeviceMode.RECOVERY, DeviceMode.SIDELOAD)
            RebootTarget.SIDELOAD -> setOf(DeviceMode.SIDELOAD)
            RebootTarget.NORMAL -> setOf(DeviceMode.ADB)
        }

        fun modeName(mode: DeviceMode): String = when (mode) {
            DeviceMode.FASTBOOT_BOOTLOADER -> "Fastboot (bootloader)"
            DeviceMode.FASTBOOTD -> "Fastbootd (userspace)"
            DeviceMode.RECOVERY -> "Recovery (ADB)"
            DeviceMode.SIDELOAD -> "Recovery (ADB sideload)"
            DeviceMode.ADB -> "Android OS (ADB)"
            DeviceMode.UNKNOWN -> "Unknown mode"
        }

        private fun idleStatus() = TransitionStatus(
            phase = TransitionPhase.IDLE,
            fromMode = null,
            expectedTargetModes = emptySet(),
            actualMode = null,
            previousSessionId = null,
            currentSessionId = null,
            continuityEvidence = null,
            message = "No mode transition in progress.",
        )
    }
}
