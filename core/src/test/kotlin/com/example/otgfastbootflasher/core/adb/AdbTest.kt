package com.example.otgfastbootflasher.core.adb

import com.example.otgfastbootflasher.core.operations.RebootTarget
import com.example.otgfastbootflasher.core.testing.FakeAdbDevice
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.math.BigInteger
import java.security.interfaces.RSAPublicKey

class AdbTest {
    companion object {
        // Key generation is slowish; share one key across tests.
        val key: RsaAdbKey by lazy { RsaAdbKey.generate() }
    }

    private val fastConfig = AdbClient.Config(readTimeoutMs = 20, userApprovalTimeoutMs = 20)

    // ------------------------------------------------------------ framing

    @Test fun headerRoundTripAndMagic() {
        val m = AdbMessage(AdbProtocol.A_OPEN, 1, 2, "shell:ls\u0000".toByteArray())
        val h = AdbProtocol.decodeHeader(AdbProtocol.encodeHeader(m))
        assertEquals(AdbProtocol.A_OPEN, h.command)
        assertEquals(1, h.arg0); assertEquals(2, h.arg1)
        assertEquals(m.payload.size, h.length)
        assertEquals(AdbProtocol.checksum(m.payload), h.checksum)
    }

    @Test fun badMagicOrLengthIsRejected() {
        val good = AdbProtocol.encodeHeader(AdbMessage(AdbProtocol.A_OKAY, 1, 2))
        val badMagic = good.copyOf().also { it[20] = (it[20].toInt() xor 1).toByte() }
        assertThrows(AdbProtocolException::class.java) { AdbProtocol.decodeHeader(badMagic) }
        val hugeLen = good.copyOf().also { it[15] = 0x7f } // length field high byte
        assertThrows(AdbProtocolException::class.java) { AdbProtocol.decodeHeader(hugeLen) }
        assertThrows(AdbProtocolException::class.java) { AdbProtocol.decodeHeader(ByteArray(10)) }
    }

    @Test fun commandConstantsMatchTheirAsciiNames() {
        fun ascii(s: String) = s.toByteArray().foldIndexed(0) { i, acc, b -> acc or ((b.toInt() and 0xFF) shl (8 * i)) }
        assertEquals(ascii("CNXN"), AdbProtocol.A_CNXN)
        assertEquals(ascii("AUTH"), AdbProtocol.A_AUTH)
        assertEquals(ascii("OPEN"), AdbProtocol.A_OPEN)
        assertEquals(ascii("OKAY"), AdbProtocol.A_OKAY)
        assertEquals(ascii("CLSE"), AdbProtocol.A_CLSE)
        assertEquals(ascii("WRTE"), AdbProtocol.A_WRTE)
    }

    @Test fun bannerParsing() {
        val p = AdbClient.parseBanner("device::ro.product.name=x;ro.product.model=Y;features=a,b")
        assertEquals("Y", p["ro.product.model"])
        assertEquals("a,b", p["features"])
    }

    // ------------------------------------------------------------ key format

    @Test fun androidPublicKeyBlobIsWellFormed() {
        val pub = key.let { RsaAdbKey.fromEncoded(it.encodedPrivate(), it.encodedPublic()) }
        val blob = RsaAdbKey.androidPublicKeyBlob(java.security.KeyFactory.getInstance("RSA").generatePublic(java.security.spec.X509EncodedKeySpec(pub.encodedPublic())) as RSAPublicKey)
        assertEquals("524-byte struct RSAPublicKey", 524, blob.size)
        fun u32(off: Int) = (0 until 4).fold(0L) { acc, i -> acc or ((blob[off + i].toLong() and 0xFF) shl (8 * i)) }
        assertEquals(64L, u32(0))
        val n = key.encodedPublic().let { (java.security.KeyFactory.getInstance("RSA").generatePublic(java.security.spec.X509EncodedKeySpec(it)) as RSAPublicKey).modulus }
        val n0 = n.mod(BigInteger.ONE.shiftLeft(32))
        val n0inv = BigInteger.valueOf(u32(4))
        assertEquals("n0 * n0inv must equal -1 mod 2^32", BigInteger.ONE.shiftLeft(32).subtract(BigInteger.ONE), n0.multiply(n0inv).mod(BigInteger.ONE.shiftLeft(32)))
        assertEquals(65537L, u32(520))
        val payload = String(key.publicKeyPayload(), Charsets.US_ASCII)
        assertTrue(payload.endsWith("\u0000") && payload.contains(" otg-fastboot-flasher@android"))
    }

    @Test fun signatureVerifiesWithTheStandardAdbScheme() {
        val dev = FakeAdbDevice(authorisedPublicKey = key.encodedPublic())
        val r = AdbClient(dev, key, fastConfig).connect()
        assertTrue(r.toString(), r is AdbConnectResult.Connected)
    }

    // ------------------------------------------------------------ authorisation

    @Test fun alreadyAuthorisedHostConnectsAndReadsBanner() {
        val dev = FakeAdbDevice(authorisedPublicKey = key.encodedPublic())
        val r = AdbClient(dev, key, fastConfig).connect() as AdbConnectResult.Connected
        assertEquals("TestPhone", r.properties["ro.product.model"])
    }

    @Test fun unknownHostIsReportedUnauthorizedWhenTheUserDoesNotTapAllow() {
        val dev = FakeAdbDevice(authorisedPublicKey = null, userTapsAllow = false)
        val r = AdbClient(dev, key, fastConfig).connect()
        assertTrue(r.toString(), r is AdbConnectResult.Unauthorized)
        assertTrue("the public key was offered for the user to approve on the phone", dev.pendingKeyPayload != null)
        assertTrue("no service may run on an unauthorised connection", dev.services.isEmpty())
    }

    @Test fun unknownHostConnectsOnlyAfterTheUserApprovesOnThePhone() {
        val dev = FakeAdbDevice(authorisedPublicKey = null, userTapsAllow = true)
        assertTrue(AdbClient(dev, key, fastConfig).connect() is AdbConnectResult.Connected)
    }

    @Test fun differentKeyFromTheAuthorisedOneDoesNotAuthenticateSilently() {
        val other = RsaAdbKey.generate()
        val dev = FakeAdbDevice(authorisedPublicKey = other.encodedPublic(), userTapsAllow = false)
        assertTrue(AdbClient(dev, key, fastConfig).connect() is AdbConnectResult.Unauthorized)
    }

    @Test fun commandsOnAnUnauthorisedConnectionDoNothing() {
        val dev = FakeAdbDevice(authorisedPublicKey = null)
        val c = AdbClient(dev, key, fastConfig)
        c.connect()
        assertThrows(AdbProtocolException::class.java) { c.getReadOnlyProperty("ro.product.model") }
    }

    // ------------------------------------------------------------ queries and reboot

    private fun connected(dev: FakeAdbDevice): AdbClient = AdbClient(dev, key, fastConfig).also { assertTrue(it.connect() is AdbConnectResult.Connected) }

    @Test fun readOnlyPropertyQuery() {
        val dev = FakeAdbDevice(authorisedPublicKey = key.encodedPublic())
        assertEquals("TestPhone", connected(dev).getReadOnlyProperty("ro.product.model"))
        assertEquals(listOf("shell:getprop ro.product.model"), dev.services)
    }

    @Test fun onlyRoPropertiesAreAccepted() {
        val c = connected(FakeAdbDevice(authorisedPublicKey = key.encodedPublic()))
        listOf("persist.sys.x", "ro.x; rm -rf /", "ro.", "", "ro.a b", "sys.powerctl").forEach {
            assertThrows(it, IllegalArgumentException::class.java) { c.getReadOnlyProperty(it) }
        }
    }

    @Test fun missingPropertyReturnsNull() {
        val c = connected(FakeAdbDevice(authorisedPublicKey = key.encodedPublic()))
        assertEquals(null, c.getReadOnlyProperty("ro.does.not.exist"))
    }

    @Test fun rebootRequestsUseTheDocumentedServices() {
        for ((target, service) in listOf(RebootTarget.NORMAL to "reboot:", RebootTarget.BOOTLOADER to "reboot:bootloader", RebootTarget.FASTBOOTD to "reboot:fastboot")) {
            val dev = FakeAdbDevice(authorisedPublicKey = key.encodedPublic())
            val r = connected(dev).reboot(target)
            assertEquals(listOf(service), dev.services)
            // The device acknowledged the request and then left the bus: that is exactly what a reboot looks like.
            assertEquals(AdbRebootResult.Accepted, r)
        }
    }

    @Test fun rebootThatVanishesWithoutAnAcknowledgementIsUnconfirmedNotFailed() {
        val dev = FakeAdbDevice(authorisedPublicKey = key.encodedPublic()).also { it.rebootAcknowledges = false }
        assertEquals(AdbRebootResult.Unconfirmed, connected(dev).reboot(RebootTarget.NORMAL))
    }

    @Test fun rebootThatCouldNotBeSentIsAFailure() {
        val dev = FakeAdbDevice(authorisedPublicKey = key.encodedPublic())
        val c = connected(dev)
        dev.disconnect()
        val r = c.reboot(RebootTarget.NORMAL)
        assertTrue("nothing was sent, so this is a definite failure: $r", r is AdbRebootResult.Failed)
    }

    @Test fun leftoverRepliesFromAnAbandonedRequestDoNotPoisonTheNextRequest() {
        // This is the sequence seen on a real phone: shell:getprop is refused, then the reboot request was reported as
        // "Protocol error: OKAY for a stream we did not open" although the phone rebooted.
        val dev = FakeAdbDevice(authorisedPublicKey = key.encodedPublic()).also { it.refuseGetprop = true }
        val c = connected(dev)
        assertThrows(AdbProtocolException::class.java) { c.getReadOnlyProperty("ro.product.model") }
        // late replies that belong to the abandoned stream 1
        dev.injectRaw(AdbProtocol.A_OKAY, 500, 1)
        dev.injectRaw(AdbProtocol.A_WRTE, 500, 1, "late\r\n".toByteArray())
        dev.injectRaw(AdbProtocol.A_CLSE, 500, 1)
        // The fake phone starts rebooting as soon as it sees the request, so even the courtesy CLSE for the stale WRTE
        // cannot be delivered; the real acknowledgement must still be found and the reboot reported as accepted.
        assertEquals(AdbRebootResult.Accepted, c.reboot(RebootTarget.BOOTLOADER))
    }

    @Test fun aStaleDataMessageIsSkippedAndItsStreamIsClosed() {
        val dev = FakeAdbDevice(authorisedPublicKey = key.encodedPublic())
        val c = connected(dev)
        dev.injectRaw(AdbProtocol.A_WRTE, 500, 7, "late\r\n".toByteArray())
        assertEquals("TestPhone", c.getReadOnlyProperty("ro.product.model"))
        assertTrue(
            "the stale WRTE must be answered with a CLSE for that old stream",
            dev.received.any { it.command == AdbProtocol.A_CLSE && it.arg0 == 7 && it.arg1 == 500 },
        )
    }

    @Test fun aStaleCloseForAnotherStreamIsNotMistakenForRefusalOfThisRequest() {
        val dev = FakeAdbDevice(authorisedPublicKey = key.encodedPublic())
        val c = connected(dev)
        dev.injectRaw(AdbProtocol.A_CLSE, 0, 7)
        assertEquals("TestPhone", c.getReadOnlyProperty("ro.product.model"))
    }

    @Test fun aCloseForOurOwnStreamBeforeAnyOkayIsStillARefusal() {
        val dev = FakeAdbDevice(authorisedPublicKey = key.encodedPublic()).also { it.refuseGetprop = true }
        val e = assertThrows(AdbProtocolException::class.java) { connected(dev).getReadOnlyProperty("ro.product.model") }
        assertTrue(e.message!!.contains("refused"))
    }

    @Test fun endlessLeftoverTrafficIsBoundedAndReportedAsUnconfirmed() {
        val dev = FakeAdbDevice(authorisedPublicKey = key.encodedPublic())
        val c = connected(dev)
        repeat(200) { dev.injectRaw(AdbProtocol.A_OKAY, 500, 99) }
        // the request was sent but never acknowledged, so this is "unconfirmed", never "failed"
        assertEquals(AdbRebootResult.Unconfirmed, c.reboot(RebootTarget.NORMAL))
    }

    @Test fun refusedRebootIsFailedNotAccepted() {
        val dev = FakeAdbDevice(authorisedPublicKey = null) // never authorised: the fake refuses every OPEN
        val c = AdbClient(dev, key, fastConfig)
        c.connect()
        val r = c.reboot(RebootTarget.NORMAL)
        assertTrue("a refused reboot must not look accepted: $r", r is AdbRebootResult.Failed)
    }

    @Test fun disconnectBeforeConnectIsAFailureNotACrash() {
        val dev = FakeAdbDevice(authorisedPublicKey = key.encodedPublic()).also { it.close() }
        assertTrue(AdbClient(dev, key, fastConfig).connect() is AdbConnectResult.Failed)
    }
}
