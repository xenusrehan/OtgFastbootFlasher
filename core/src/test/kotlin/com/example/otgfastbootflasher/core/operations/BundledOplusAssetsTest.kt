package com.example.otgfastbootflasher.core.operations

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest

class BundledOplusAssetsTest {

    private fun assetFile(name: String): File {
        val candidates = listOf(
            File("../app/src/main/assets/oplus/$name"),
            File("app/src/main/assets/oplus/$name"),
        )
        return candidates.firstOrNull { it.isFile }
            ?: error("Bundled asset '$name' not found in ${candidates.map { it.path }}")
    }

    private fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    private fun verifyErofsAndAvb(file: File, expectedSize: Long, expectedSha256: String) {
        assertEquals("Size mismatch for ${file.name}", expectedSize, file.length())
        val bytes = file.readBytes()
        assertEquals("SHA-256 mismatch for ${file.name}", expectedSha256, sha256Hex(bytes))
        val erofsMagic = ByteBuffer.wrap(bytes, 1024, 4).order(ByteOrder.LITTLE_ENDIAN).int
        assertEquals("Missing EROFS superblock magic in ${file.name}", 0xE0F5E1E2.toInt(), erofsMagic)
        val footerMagic = String(bytes, bytes.size - 64, 4, Charsets.US_ASCII)
        assertEquals("Missing AVBf footer at EOF in ${file.name}", "AVBf", footerMagic)
    }

    @Test fun bundledOplusAssetsMatchExpectedSizesHashesAndHeaders() {
        verifyErofsAndAvb(
            assetFile("my_company.img"),
            expectedSize = 335_872L,
            expectedSha256 = "84f4ca8f46ddb044fbada968232ae3e4b723648432780630e18e0a875c4035e0",
        )
        verifyErofsAndAvb(
            assetFile("my_preload.img"),
            expectedSize = 2_150_400L,
            expectedSha256 = "a720c55e6a3708f0d47296948c0d6086c87972ee29c19edd4bc436ea5d399b08",
        )
        assertTrue(true)
    }
}
