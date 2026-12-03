package com.example.otgfastbootflasher.core.firmware

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream

class HashingTest {
    private val abc = "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad"

    @Test fun sha256MatchesKnownVectors() {
        assertEquals(abc, Sha256.hex("abc".toByteArray()))
        assertEquals("e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855", Sha256.hex(ByteArray(0)))
    }

    @Test fun streamingDigestReturnsHashAndLength() {
        val data = ByteArray(300_000) { (it % 251).toByte() }
        val (h, n) = Sha256.digest(ByteArrayInputStream(data))
        assertEquals(Sha256.hex(data), h)
        assertEquals(300_000L, n)
    }

    @Test fun hexValidation() {
        assertTrue(Hex.isSha256(abc))
        assertTrue(Hex.isSha256(abc.uppercase()))
        assertFalse(Hex.isSha256(abc.dropLast(1)))
        assertFalse(Hex.isSha256(abc.replace('b', 'g')))
    }

    @Test fun checksumReferenceAcceptsBareDigestAndSha256sumFormat() {
        assertNotNull(ChecksumReference.parse(abc))
        assertNotNull(ChecksumReference.parse("$abc  firmware.zip"))
        assertNotNull(ChecksumReference.parse("  sha256:${abc.uppercase()}\n"))
        assertNull(ChecksumReference.parse("not a hash"))
        assertNull(ChecksumReference.parse(""))
    }

    @Test fun comparisonIsCaseInsensitiveAndDetectsMismatch() {
        val ref = ChecksumReference.parse(abc.uppercase())!!
        assertEquals(ChecksumState.MATCHED, ref.compare(abc))
        assertEquals(ChecksumState.MISMATCH, ref.compare(abc.replaceRange(0, 1, "0")))
    }

    @Test fun boundedReadStopsAtTheLimitAndAtEndOfStream() {
        val data = ByteArray(20_000) { it.toByte() }
        assertEquals(100, BoundedIo.readAtMost(ByteArrayInputStream(data), 100).size)
        assertEquals(20_000, BoundedIo.readAtMost(ByteArrayInputStream(data), 50_000).size)
        assertEquals(0, BoundedIo.readAtMost(ByteArrayInputStream(data), 0).size)
        assertTrue(data.copyOf(9000).contentEquals(BoundedIo.readAtMost(ByteArrayInputStream(data), 9000)))
    }
}
