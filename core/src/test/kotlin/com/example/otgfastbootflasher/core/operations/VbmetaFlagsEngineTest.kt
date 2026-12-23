package com.example.otgfastbootflasher.core.operations

import com.example.otgfastbootflasher.core.fastboot.CancelSignal
import com.example.otgfastbootflasher.core.testing.FakeFastbootDevice
import com.example.otgfastbootflasher.core.testing.Fixtures
import com.example.otgfastbootflasher.core.testing.MemoryImage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * End-to-end through the engine: when a flash step asks for --disable-verity / --disable-verification, the bytes that
 * reach the device must carry those flags in the AVB header, whichever way the image is sent (whole or in pieces).
 */
class VbmetaFlagsEngineTest {
    private val mib = 1 shl 20

    /** A vbmeta-looking image: "AVB0" magic, marker bytes on both sides of the flags word, flags = [flags]. */
    private fun vbmeta(size: Int, flags: Int = 0): ByteArray {
        val b = ByteArray(size)
        b[0] = 'A'.code.toByte(); b[1] = 'V'.code.toByte(); b[2] = 'B'.code.toByte(); b[3] = '0'.code.toByte()
        for (i in 112 until 120) b[i] = 0xE1.toByte()
        for (i in 124 until 128) b[i] = 0xE2.toByte()
        b[120] = (flags ushr 24).toByte(); b[121] = (flags ushr 16).toByte(); b[122] = (flags ushr 8).toByte(); b[123] = flags.toByte()
        return b
    }

    /** Flags word found in [data] between the two marker runs, or null when the markers are not there. */
    private fun flagsIn(data: ByteArray): Int? {
        val pre = ByteArray(8) { 0xE1.toByte() }
        val post = ByteArray(4) { 0xE2.toByte() }
        outer@ for (i in 0..data.size - 16) {
            for (k in pre.indices) if (data[i + k] != pre[k]) continue@outer
            for (k in post.indices) if (data[i + 12 + k] != post[k]) continue@outer
            return ((data[i + 8].toInt() and 0xFF) shl 24) or ((data[i + 9].toInt() and 0xFF) shl 16) or
                ((data[i + 10].toInt() and 0xFF) shl 8) or (data[i + 11].toInt() and 0xFF)
        }
        return null
    }

    private fun run(imageBytes: Int, maxDownloadHex: String, verity: Boolean, verification: Boolean): FakeFastbootDevice {
        val device = FakeFastbootDevice(FakeFastbootDevice.DEFAULT_VARS + mapOf("max-download-size" to maxDownloadHex))
        val rig = Fixtures.rig(device)
        val profile = Fixtures.profile(flash = "vbmeta_a", chunked = true)
        val pkg = Fixtures.pkg(listOf(MemoryImage("vbmeta.img", vbmeta(imageBytes))))
        val img = pkg.image("vbmeta.img")!!
        val plan = OperationPlan.create(
            listOf(OperationStep.Flash("vbmeta_a", "vbmeta.img", img.size, img.sha256!!, verity, verification)),
            profile.id, pkg.label,
        )
        val ctx = Fixtures.ctx(plan, profile, Fixtures.verify(rig, profile), pkg, Fixtures.approvalsFor(plan, setOf("vbmeta_a")))
        val report = rig.engine.execute(ctx, CancelSignal.NEVER)
        assertEquals(report.outcomes.toString(), OverallStatus.SUCCEEDED, report.overall)
        return device
    }

    @Test fun wholeImageIsSentWithTheRequestedFlags() {
        val d = run(imageBytes = 3 * mib, maxDownloadHex = "0x10000000", verity = true, verification = true)
        assertEquals(1, d.commands.count { it == "flash:vbmeta_a" })
        assertEquals(3, flagsIn(d.downloads.single()))
    }

    @Test fun onlyTheRequestedFlagIsSet() {
        val d = run(imageBytes = 3 * mib, maxDownloadHex = "0x10000000", verity = true, verification = false)
        assertEquals(1, flagsIn(d.downloads.single()))
    }

    @Test fun noFlagsRequestedLeavesTheImageUntouched() {
        val d = run(imageBytes = 3 * mib, maxDownloadHex = "0x10000000", verity = false, verification = false)
        assertEquals(0, flagsIn(d.downloads.single()))
    }

    @Test fun imageSentInPiecesStillCarriesTheRequestedFlags() {
        // 3 MiB image, 1 MiB download limit: sent as several sparse pieces. The flags word lives in the first piece.
        val d = run(imageBytes = 3 * mib, maxDownloadHex = "0x100000", verity = true, verification = true)
        assertTrue("expected several pieces, got ${d.downloads.size}", d.downloads.size >= 3)
        assertEquals("flags must be patched in the pieces too", 3, flagsIn(d.downloads.first()))
    }
}
