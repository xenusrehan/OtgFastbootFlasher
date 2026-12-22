package com.example.otgfastbootflasher.core.firmware

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.InputStream

class VbmetaPatcherTest {

    private fun validVbmeta(size: Int = 4096, initialFlags: Int = 0): ByteArray {
        val buf = ByteArray(size)
        buf[0] = 'A'.code.toByte()
        buf[1] = 'V'.code.toByte()
        buf[2] = 'B'.code.toByte()
        buf[3] = '0'.code.toByte()
        buf[120] = ((initialFlags ushr 24) and 0xFF).toByte()
        buf[121] = ((initialFlags ushr 16) and 0xFF).toByte()
        buf[122] = ((initialFlags ushr 8) and 0xFF).toByte()
        buf[123] = (initialFlags and 0xFF).toByte()
        return buf
    }

    private fun readFlags(buf: ByteArray): Int =
        ((buf[120].toInt() and 0xFF) shl 24) or
            ((buf[121].toInt() and 0xFF) shl 16) or
            ((buf[122].toInt() and 0xFF) shl 8) or
            (buf[123].toInt() and 0xFF)

    private fun memSource(name: String, bytes: ByteArray): ImageSource = object : ImageSource {
        override val name: String = name
        override val size: Long = bytes.size.toLong()
        override fun open(): InputStream = ByteArrayInputStream(bytes)
    }

    @Test fun recognizesVbmetaPartitionNames() {
        assertTrue(VbmetaPatcher.isVbmetaPartition("vbmeta"))
        assertTrue(VbmetaPatcher.isVbmetaPartition("vbmeta_a"))
        assertTrue(VbmetaPatcher.isVbmetaPartition("vbmeta_system_b"))
        assertTrue(VbmetaPatcher.isVbmetaPartition("VBMETA_VENDOR"))
        assertFalse(VbmetaPatcher.isVbmetaPartition("boot_a"))
        assertFalse(VbmetaPatcher.isVbmetaPartition("lk_a"))
    }

    @Test fun patchesDisableVerityFlagOnly() {
        val orig = validVbmeta()
        val patched = VbmetaPatcher.patchBytes(orig, disableVerity = true, disableVerification = false)
        assertEquals(0, readFlags(orig)) // original untouched
        assertEquals(0x01, readFlags(patched))
    }

    @Test fun patchesDisableVerificationFlagOnly() {
        val orig = validVbmeta()
        val patched = VbmetaPatcher.patchBytes(orig, disableVerity = false, disableVerification = true)
        assertEquals(0x02, readFlags(patched))
    }

    @Test fun patchesBothFlagsAndPreservesExistingBits() {
        val orig = validVbmeta(initialFlags = 0x10)
        val patched = VbmetaPatcher.patchBytes(orig, disableVerity = true, disableVerification = true)
        assertEquals(0x13, readFlags(patched))
    }

    @Test fun rejectsNonAvbMagicAndTruncatedImages() {
        assertThrows(VbmetaFormatException::class.java) {
            VbmetaPatcher.patchBytes(ByteArray(4096), disableVerity = true, disableVerification = false)
        }
        assertThrows(VbmetaFormatException::class.java) {
            VbmetaPatcher.patchBytes(validVbmeta(size = 128), disableVerity = true, disableVerification = false)
        }
    }

    @Test fun patchSourceRejectsNonVbmetaPartitionAndPatchesVbmeta() {
        val src = memSource("vbmeta.img", validVbmeta())
        assertThrows(VbmetaFormatException::class.java) {
            VbmetaPatcher.patchSource("boot_a", src, disableVerity = true, disableVerification = true)
        }
        val patchedSrc = VbmetaPatcher.patchSource("vbmeta_system_a", src, disableVerity = true, disableVerification = true)
        val bytes = patchedSrc.open().use { it.readBytes() }
        assertEquals(4096, bytes.size)
        assertEquals(0x03, readFlags(bytes))
    }
}
