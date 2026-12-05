package com.example.otgfastbootflasher.core.update

import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.File

class Sha256CheckTest {
    // SHA-256 of the three ASCII bytes "abc" (FIPS 180-2 test vector).
    private val abcHash = "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad"

    private fun withFile(content: ByteArray, block: (File) -> Unit) {
        val f = File.createTempFile("sha256check", ".bin")
        try {
            f.writeBytes(content)
            block(f)
        } finally {
            f.delete()
        }
    }

    @Test fun hashMatchesTheKnownTestVector() = withFile("abc".toByteArray()) {
        assertEquals(abcHash, Sha256Check.hexOf(it))
    }

    @Test fun matchingHashIsVerifiedIgnoringCaseAndSpaces() = withFile("abc".toByteArray()) {
        assertEquals(Sha256Check.Result.VERIFIED, Sha256Check.check(it, abcHash))
        assertEquals(Sha256Check.Result.VERIFIED, Sha256Check.check(it, "  " + abcHash.uppercase() + "\n"))
    }

    @Test fun wrongHashIsAMismatch() = withFile("abd".toByteArray()) {
        assertEquals(Sha256Check.Result.MISMATCH, Sha256Check.check(it, abcHash))
    }

    @Test fun missingOrBlankHashIsReportedAsNotPublishedNeverAsVerified() = withFile("abc".toByteArray()) {
        assertEquals(Sha256Check.Result.NO_HASH_PUBLISHED, Sha256Check.check(it, null))
        assertEquals(Sha256Check.Result.NO_HASH_PUBLISHED, Sha256Check.check(it, ""))
        assertEquals(Sha256Check.Result.NO_HASH_PUBLISHED, Sha256Check.check(it, "   "))
    }

    @Test fun fileLargerThanTheReadBufferIsHashedWhole() {
        val big = ByteArray(200_000) { (it % 251).toByte() }
        val expected = java.security.MessageDigest.getInstance("SHA-256").digest(big).joinToString("") { "%02x".format(it) }
        withFile(big) { assertEquals(Sha256Check.Result.VERIFIED, Sha256Check.check(it, expected)) }
    }
}
