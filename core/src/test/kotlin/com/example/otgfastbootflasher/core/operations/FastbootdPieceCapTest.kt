package com.example.otgfastbootflasher.core.operations

import com.example.otgfastbootflasher.core.fastboot.CancelSignal
import com.example.otgfastbootflasher.core.testing.FakeFastbootDevice
import com.example.otgfastbootflasher.core.testing.Fixtures
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** In FastbootD the engine sends big images in small sparse pieces; elsewhere nothing changes. */
class FastbootdPieceCapTest {
    private val mib = 1 shl 20

    private fun run(userspace: Boolean, chunked: Boolean, imageBytes: Int, limit: Long, part: String = "system_a"): FakeFastbootDevice {
        val device = FakeFastbootDevice(FakeFastbootDevice.DEFAULT_VARS + mapOf("is-userspace" to if (userspace) "yes" else "no"))
        val rig = Fixtures.rig(device, fastbootdPieceLimitBytes = limit)
        val profile = Fixtures.profile(flash = part, chunked = chunked)
        val pkg = Fixtures.pkg(listOf(Fixtures.image("$part.img", imageBytes, 3)))
        val img = pkg.image("$part.img")!!
        val plan = OperationPlan.create(listOf(OperationStep.Flash(part, "$part.img", img.size, img.sha256!!)), profile.id, pkg.label)
        val ctx = Fixtures.ctx(plan, profile, Fixtures.verify(rig, profile), pkg, Fixtures.approvalsFor(plan, setOf(part)))
        val report = rig.engine.execute(ctx, CancelSignal.NEVER)
        assertEquals(report.outcomes.toString(), OverallStatus.SUCCEEDED, report.overall)
        return device
    }

    @Test fun anImageBiggerThanTheCapIsSentInSeveralPiecesInFastbootdEvenThoughOneDownloadWouldBeAllowed() {
        val d = run(userspace = true, chunked = true, imageBytes = 3 * mib, limit = mib.toLong())
        val flashes = d.commands.filter { it == "flash:system_a" }
        assertTrue("3 MiB with a 1 MiB cap needs at least 3 pieces, got ${flashes.size}", flashes.size >= 3)
        assertTrue("every piece is at most the cap plus its sparse header", d.downloads.all { it.size <= mib + 4096 })
    }

    @Test fun inTheBootloaderTheWholeImageIsStillSentInOneDownload() {
        val d = run(userspace = false, chunked = true, imageBytes = 3 * mib, limit = mib.toLong(), part = "boot")
        assertEquals(1, d.commands.count { it == "flash:boot" })
    }

    @Test fun aProfileThatDoesNotAllowPiecesKeepsSendingTheWholeImageInFastbootd() {
        val d = run(userspace = true, chunked = false, imageBytes = 3 * mib, limit = mib.toLong())
        assertEquals(1, d.commands.count { it == "flash:system_a" })
    }

    @Test fun anImageThatCannotBeSplitButFitsInOneDownloadIsSentWholeInsteadOfBeingRefused() {
        // 5000 bytes is not a multiple of the 4096-byte block size, so it cannot be turned into a sparse piece.
        val d = run(userspace = true, chunked = true, imageBytes = 5000, limit = 4096)
        assertEquals(1, d.commands.count { it == "flash:system_a" })
        assertEquals(5000, d.flashed["system_a"]!!.size)
    }

    @Test fun anImageSmallerThanTheCapIsUnaffected() {
        val d = run(userspace = true, chunked = true, imageBytes = 3 * mib, limit = 8L * mib)
        assertEquals(1, d.commands.count { it == "flash:system_a" })
    }
}
