package com.example.otgfastbootflasher.core.adb

import com.example.otgfastbootflasher.core.device.DeviceMode
import com.example.otgfastbootflasher.core.device.TransitionContinuityEvidence
import com.example.otgfastbootflasher.core.fastboot.CancelSignal
import com.example.otgfastbootflasher.core.testing.FakeAdbDevice
import com.example.otgfastbootflasher.core.transport.TransportDisconnectedException
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class AdbSideloadProtocolTest {
    private val fastAdbConfig = AdbClient.Config(readTimeoutMs = 30, userApprovalTimeoutMs = 30)
    private val fastSideloadConfig = AdbSideloadClient.Config(blockSize = 4096, commandTimeoutMs = 30, installTimeoutMs = 30)

    private fun connectedSideloadDevice(
        statePrefix: String = "sideload",
        requireAuth: Boolean = false,
        maxPayload: Int = AdbProtocol.MAX_PAYLOAD,
        props: MutableMap<String, String> = mutableMapOf(
            "ro.product.device" to "testprod",
            "ro.product.name" to "testprod",
            "ro.product.model" to "TestPhone",
        ),
    ): Pair<FakeAdbDevice, AdbClient> {
        val dev = FakeAdbDevice(
            props = props,
            authorisedPublicKey = AdbTest.key.encodedPublic(),
            requireAuth = requireAuth,
            statePrefix = statePrefix,
            maxPayload = maxPayload,
        )
        val client = AdbClient(dev, AdbTest.key, fastAdbConfig)
        val res = client.connect()
        assertTrue("Expected Connected, got $res", res is AdbConnectResult.Connected)
        return dev to client
    }

    @Test fun detectsRecoveryAndSideloadStatesFromBanner() {
        assertEquals(AdbConnectionState.DEVICE, AdbClient.parseState("device::ro.product.device=x"))
        assertEquals(AdbConnectionState.RECOVERY, AdbClient.parseState("recovery::ro.product.device=x"))
        assertEquals(AdbConnectionState.SIDELOAD, AdbClient.parseState("sideload::ro.product.device=x"))
        assertEquals(AdbConnectionState.SIDELOAD, AdbClient.parseState("sideload::"))
        assertEquals(AdbConnectionState.RESCUE, AdbClient.parseState("rescue::ro.product.device=x"))
        assertEquals(AdbConnectionState.UNKNOWN, AdbClient.parseState("bootloader::"))
    }

    @Test fun recoveryIdentityReaderReadsBannerInSideloadModeWithoutShell() {
        val (dev, client) = connectedSideloadDevice(statePrefix = "sideload")
        val snap = RecoveryIdentityReader(client) { 100L }.read(sessionId = 3)
        assertEquals(AdbConnectionState.SIDELOAD, snap.state)
        assertEquals("testprod", snap.device)
        assertEquals("testprod", snap.effectiveTargetDevice)
        assertTrue(snap.consistent)
        assertTrue("sideload mode must not invoke shell:getprop", dev.services.none { it.startsWith("shell:") })
    }

    @Test fun recoveryIdentityReaderUsesTransitionContinuityWhenMinimalSideloadBannerOmitsProps() {
        val (_, client) = connectedSideloadDevice(statePrefix = "sideload", props = mutableMapOf())
        val continuity = TransitionContinuityEvidence(
            fromMode = DeviceMode.FASTBOOT_BOOTLOADER,
            fromSessionId = 1,
            verifiedProduct = "testprod",
            variant = "TV1",
            serial = "SER1234",
            profileId = "test-device",
            capturedAtMs = 50L,
        )
        val snap = RecoveryIdentityReader(client) { 100L }.read(
            sessionId = 2,
            usbSerial = "SER1234",
            transitionEvidence = continuity,
        )
        assertTrue(snap.consistent)
        assertEquals("testprod", snap.effectiveTargetDevice)
    }

    @Test fun recoveryIdentityReaderFlagsInconsistencyWhenGetpropChangesMidReading() {
        val (dev, client) = connectedSideloadDevice(statePrefix = "recovery")
        dev.flipGetpropDeviceAfter = 1
        dev.flipGetpropDeviceTo = "different"
        val snap = RecoveryIdentityReader(client) { 100L }.read(sessionId = 1)
        assertFalse(snap.consistent)
        assertNull(snap.effectiveTargetDevice)
    }

    @Test fun sideloadHostStreamsOutOfOrderBlocksAndReassemblesExactPackage() {
        val (dev, client) = connectedSideloadDevice()
        val data = ByteArray(14_500) { ((it * 37 + 11) and 0xFF).toByte() }
        val progressEvents = mutableListOf<Triple<Long, Long, Long>>()
        val recoveryMsgs = mutableListOf<String>()
        var pointOfNoReturnCalled = false

        dev.sideloadInfoMessages = listOf("Verifying update package...", "Installing update...")
        val sideload = AdbSideloadClient(client, fastSideloadConfig)
        val result = sideload.sideloadUnchecked(
            source = ByteArraySideloadBlockSource(data),
            cancel = CancelSignal.NEVER,
            listener = object : SideloadActivityListener {
                override fun onTransfer(bytesSent: Long, uniqueBytesSent: Long, totalBytes: Long, blockIndex: Long, totalBlocks: Long) {
                    progressEvents += Triple(bytesSent, uniqueBytesSent, totalBytes)
                }
                override fun onRecoveryMessage(message: String) {
                    recoveryMsgs += message
                }
                override fun onPointOfNoReturn() {
                    pointOfNoReturnCalled = true
                }
            },
        )

        assertTrue("Expected Succeeded, got $result", result is AdbSideloadResult.Succeeded)
        assertEquals(listOf("sideload-host:14500:4096"), dev.services)
        // 14,500 bytes at 4096B per block = 4 blocks (3, 0, 1, 2, 3 requested in fuse_sideload order)
        assertEquals(listOf(3, 0, 1, 2, 3), dev.requestedSideloadBlocks)
        assertArrayEquals(data, dev.sideloadReassembled)
        assertTrue(pointOfNoReturnCalled)
        assertEquals(14_500L, progressEvents.last().second)
        assertTrue(recoveryMsgs.contains("Verifying update package..."))
        assertTrue(recoveryMsgs.contains("DONEDONE"))
    }

    @Test fun sideloadChunksBlockIntoMultipleWrteFramesWhenNegotiatedMaxPayloadIsSmallerThanBlockSize() {
        val (dev, client) = connectedSideloadDevice(maxPayload = 4096)
        val data = ByteArray(20_000) { ((it * 19 + 5) and 0xFF).toByte() }
        val sideload = AdbSideloadClient(
            client,
            AdbSideloadClient.Config(blockSize = 8192, commandTimeoutMs = 30, installTimeoutMs = 30),
        )
        val result = sideload.sideloadUnchecked(ByteArraySideloadBlockSource(data), CancelSignal.NEVER)
        assertTrue("Expected Succeeded, got $result", result is AdbSideloadResult.Succeeded)
        assertArrayEquals(data, dev.sideloadReassembled)
    }

    @Test fun recoveryFailResponseIsReportedAsFailedNeverSucceeded() {
        val (dev, client) = connectedSideloadDevice()
        dev.sideloadFailReason = "Signature verification failed"
        val data = ByteArray(8192) { it.toByte() }
        val sideload = AdbSideloadClient(client, fastSideloadConfig)
        val result = sideload.sideloadUnchecked(ByteArraySideloadBlockSource(data), CancelSignal.NEVER)
        assertTrue("Expected Failed, got $result", result is AdbSideloadResult.Failed)
        assertTrue((result as AdbSideloadResult.Failed).reason.contains("Signature verification failed"))
    }

    @Test fun refusedSideloadServiceReturnsFailedImmediately() {
        val (dev, client) = connectedSideloadDevice()
        dev.refuseSideloadService = true
        val sideload = AdbSideloadClient(client, fastSideloadConfig)
        val result = sideload.sideloadUnchecked(ByteArraySideloadBlockSource(ByteArray(4096)), CancelSignal.NEVER)
        assertTrue(result is AdbSideloadResult.Failed)
        assertEquals(0, result.blocksSent)
    }

    @Test fun prematureStreamCloseBeforeDoneDoneIsReportedAsFailed() {
        val (dev, client) = connectedSideloadDevice()
        dev.closePrematurelyAfterBlocks = 1
        val sideload = AdbSideloadClient(client, fastSideloadConfig)
        val result = sideload.sideloadUnchecked(ByteArraySideloadBlockSource(ByteArray(12_000)), CancelSignal.NEVER)
        assertTrue("Expected Failed on premature CLSE, got $result", result is AdbSideloadResult.Failed)
    }

    @Test fun outOfRangeBlockRequestFromRecoveryThrowsProtocolException() {
        val (dev, client) = connectedSideloadDevice()
        dev.invalidBlockToRequest = 99
        val sideload = AdbSideloadClient(client, fastSideloadConfig)
        assertThrows(AdbProtocolException::class.java) {
            sideload.sideloadUnchecked(ByteArraySideloadBlockSource(ByteArray(4096)), CancelSignal.NEVER)
        }
    }

    @Test fun cancellingDuringBlockTransferClosesStreamAndThrowsCancelledException() {
        val (dev, client) = connectedSideloadDevice()
        val data = ByteArray(24_000) { it.toByte() }
        var blocksTransferred = 0
        val sideload = AdbSideloadClient(client, fastSideloadConfig)
        assertThrows(AdbSideloadCancelledException::class.java) {
            sideload.sideloadUnchecked(
                source = ByteArraySideloadBlockSource(data),
                cancel = CancelSignal { blocksTransferred >= 2 },
                listener = object : SideloadActivityListener {
                    override fun onTransfer(bytesSent: Long, uniqueBytesSent: Long, totalBytes: Long, blockIndex: Long, totalBlocks: Long) {
                        if (bytesSent > 0) blocksTransferred++
                    }
                },
            )
        }
        assertNull("Package must not be marked complete after cancel", dev.sideloadReassembled)
    }

    @Test fun disconnectMidSideloadThrowsTransportDisconnectedException() {
        val (dev, client) = connectedSideloadDevice()
        dev.disconnectAfterSideloadBlocks = 1
        val sideload = AdbSideloadClient(client, fastSideloadConfig)
        assertThrows(TransportDisconnectedException::class.java) {
            sideload.sideloadUnchecked(ByteArraySideloadBlockSource(ByteArray(16_000)), CancelSignal.NEVER)
        }
    }
}
