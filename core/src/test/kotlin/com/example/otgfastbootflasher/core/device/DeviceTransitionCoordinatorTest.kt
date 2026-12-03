package com.example.otgfastbootflasher.core.device

import com.example.otgfastbootflasher.core.adb.AdbConnectionState
import com.example.otgfastbootflasher.core.adb.RecoverySnapshot
import com.example.otgfastbootflasher.core.operations.RebootTarget
import com.example.otgfastbootflasher.core.testing.Fixtures
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DeviceTransitionCoordinatorTest {
    private val profile = Fixtures.profile(allowSideload = true)

    private fun recoverySnap(
        state: AdbConnectionState = AdbConnectionState.SIDELOAD,
        device: String? = Fixtures.PRODUCT,
        serial: String? = "ABC123456789",
        session: Long = 2,
    ) = RecoverySnapshot(
        state = state,
        device = device,
        product = device,
        model = "T-1",
        board = null,
        serial = serial,
        fingerprint = null,
        currentSlot = "a",
        banner = "${state.name.lowercase()}::",
        bannerProperties = emptyMap(),
        queriedProperties = emptyMap(),
        sessionId = session,
        capturedAtMs = 100L,
    )

    @Test fun tracksFastbootToFastbootdTransitionAndRequiresReverification() {
        val coord = DeviceTransitionCoordinator { 10L }
        val snap1 = Fixtures.snapshot(mode = DeviceMode.FASTBOOT_BOOTLOADER, session = 1)
        val verified1 = Fixtures.verifiedFor(profile, snap1)

        val s1 = coord.beginTransition(DeviceMode.FASTBOOT_BOOTLOADER, RebootTarget.FASTBOOTD, 1, verified1)
        assertEquals(TransitionPhase.AWAITING_DISCONNECT, s1.phase)
        assertNotNull(s1.continuityEvidence)

        val s2 = coord.onDisconnected(1)
        assertEquals(TransitionPhase.AWAITING_RECONNECT, s2.phase)
        assertTrue(s2.requiresVerification)

        val snap2 = Fixtures.snapshot(mode = DeviceMode.FASTBOOTD, session = 2)
        val s3 = coord.onFastbootConnected(2, snap2)
        assertEquals(TransitionPhase.RECONNECTED_NEEDS_VERIFY, s3.phase)
        assertNull(s3.warning)
        assertTrue(s3.requiresVerification)

        val s4 = coord.onVerified(2, DeviceMode.FASTBOOTD)
        assertEquals(TransitionPhase.RECONNECTED_VERIFIED, s4.phase)
    }

    @Test fun tracksFastbootdToRecoverySideloadTransitionWithContinuityEvidence() {
        val coord = DeviceTransitionCoordinator { 20L }
        val snap1 = Fixtures.snapshot(mode = DeviceMode.FASTBOOTD, session = 4)
        val verified1 = Fixtures.verifiedFor(profile, snap1)

        coord.beginTransition(DeviceMode.FASTBOOTD, RebootTarget.RECOVERY, 4, verified1)
        coord.onDisconnected(4)

        val recSnap = recoverySnap(state = AdbConnectionState.SIDELOAD, device = null, serial = "ABC123456789", session = 5)
        val s3 = coord.onRecoveryConnected(5, recSnap)
        assertEquals(TransitionPhase.RECONNECTED_NEEDS_VERIFY, s3.phase)
        assertEquals("testprod", s3.continuityEvidence?.verifiedProduct)
        assertNull(s3.warning)

        val s4 = coord.onVerified(5, DeviceMode.SIDELOAD)
        assertEquals(TransitionPhase.RECONNECTED_VERIFIED, s4.phase)
    }

    @Test fun detectsSerialSwapDuringTransitionBetweenFastbootAndRecovery() {
        val coord = DeviceTransitionCoordinator { 30L }
        val snap1 = Fixtures.snapshot(mode = DeviceMode.FASTBOOT_BOOTLOADER, session = 1, serial = "SERIAL-ONE")
        val verified1 = Fixtures.verifiedFor(profile, snap1)

        coord.beginTransition(DeviceMode.FASTBOOT_BOOTLOADER, RebootTarget.SIDELOAD, 1, verified1)
        coord.onDisconnected(1)

        val swapped = recoverySnap(serial = "SERIAL-TWO", session = 2)
        val status = coord.onRecoveryConnected(2, swapped)
        assertEquals(TransitionPhase.IDENTITY_MISMATCH, status.phase)
        assertNull("Continuity evidence must be cleared on identity mismatch", status.continuityEvidence)
        assertNotNull(status.warning)
    }

    @Test fun detectsProductMismatchAcrossTransition() {
        val coord = DeviceTransitionCoordinator { 40L }
        val snap1 = Fixtures.snapshot(mode = DeviceMode.FASTBOOT_BOOTLOADER, session = 1)
        val verified1 = Fixtures.verifiedFor(profile, snap1)

        coord.beginTransition(DeviceMode.FASTBOOT_BOOTLOADER, RebootTarget.RECOVERY, 1, verified1)
        coord.onDisconnected(1)

        val wrongDevice = recoverySnap(device = "otherphone", session = 2)
        val status = coord.onRecoveryConnected(2, wrongDevice)
        assertEquals(TransitionPhase.IDENTITY_MISMATCH, status.phase)
        assertNull(status.continuityEvidence)
    }

    @Test fun warnsWhenDeviceReconnectsInUnexpectedMode() {
        val coord = DeviceTransitionCoordinator { 50L }
        val snap1 = Fixtures.snapshot(mode = DeviceMode.FASTBOOT_BOOTLOADER, session = 1)
        val verified1 = Fixtures.verifiedFor(profile, snap1)

        coord.beginTransition(DeviceMode.FASTBOOT_BOOTLOADER, RebootTarget.SIDELOAD, 1, verified1)
        coord.onDisconnected(1)

        // Came back in Fastboot bootloader instead of Sideload
        val status = coord.onFastbootConnected(2, Fixtures.snapshot(mode = DeviceMode.FASTBOOT_BOOTLOADER, session = 2))
        assertEquals(TransitionPhase.RECONNECTED_NEEDS_VERIFY, status.phase)
        assertNotNull(status.warning)
    }
}
