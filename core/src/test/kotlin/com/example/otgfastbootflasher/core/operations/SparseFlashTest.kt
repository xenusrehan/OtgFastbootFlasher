package com.example.otgfastbootflasher.core.operations

import com.example.otgfastbootflasher.core.device.DeviceProfileParser
import com.example.otgfastbootflasher.core.fastboot.CancelSignal
import com.example.otgfastbootflasher.core.firmware.AndroidSparse
import com.example.otgfastbootflasher.core.firmware.ImageSource
import com.example.otgfastbootflasher.core.firmware.SparseFormatException
import com.example.otgfastbootflasher.core.firmware.SparsePieceStream
import com.example.otgfastbootflasher.core.firmware.SparsePlan
import com.example.otgfastbootflasher.core.safety.ViolationCode
import com.example.otgfastbootflasher.core.testing.FakeFastbootDevice
import com.example.otgfastbootflasher.core.testing.Fixtures
import com.example.otgfastbootflasher.core.testing.MemoryImage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.util.Random

/**
 * Chunked ("sparse") flashing. The reference applier below is written independently of the production planner: it
 * reads each piece the way a bootloader would and applies it to a partition that starts out filled with 0xAA, so a
 * piece that skipped or overwrote the wrong region shows up as a byte difference.
 */
class SparseFlashTest {
    private val blk = 4096
    private val mib = 1 shl 20
    private val max = 8L * mib

    // ------------------------------------------------------------------ test helpers

    private sealed class C {
        class Raw(val data: ByteArray) : C()
        class Fill(val blocks: Int, val value: Int) : C()
        class Skip(val blocks: Int) : C()
        object Crc : C()
    }

    private fun le16(o: ByteArrayOutputStream, v: Int) { o.write(v and 0xFF); o.write((v ushr 8) and 0xFF) }
    private fun le32(o: ByteArrayOutputStream, v: Long) { for (i in 0 until 4) o.write(((v ushr (8 * i)) and 0xFF).toInt()) }

    private fun buildSparse(chunks: List<C>, extraTotalBlocks: Long = 0, fileHdr: Int = 28, chunkHdr: Int = 12): ByteArray {
        val body = ByteArrayOutputStream()
        var blocks = 0L
        for (c in chunks) {
            val (type, b, payload) = when (c) {
                is C.Raw -> Triple(0xCAC1, (c.data.size / blk).toLong(), c.data)
                is C.Fill -> Triple(0xCAC2, c.blocks.toLong(), byteArrayOf(c.value.toByte(), c.value.toByte(), c.value.toByte(), c.value.toByte()))
                is C.Skip -> Triple(0xCAC3, c.blocks.toLong(), ByteArray(0))
                C.Crc -> Triple(0xCAC4, 0L, ByteArray(4))
            }
            le16(body, type); le16(body, 0); le32(body, b); le32(body, (chunkHdr + payload.size).toLong())
            repeat(chunkHdr - 12) { body.write(0) }
            body.write(payload)
            blocks += b
        }
        val out = ByteArrayOutputStream()
        le32(out, 0xED26FF3AL); le16(out, 1); le16(out, 0); le16(out, fileHdr); le16(out, chunkHdr)
        le32(out, blk.toLong()); le32(out, blocks + extraTotalBlocks); le32(out, chunks.size.toLong()); le32(out, 0)
        repeat(fileHdr - 28) { out.write(0) }
        out.write(body.toByteArray())
        return out.toByteArray()
    }

    /** What the partition should contain after flashing the sparse file [sparse] over a partition full of 0xAA. */
    private fun reference(sparse: ByteArray, partitionBytes: Int): ByteArray = apply(sparse, ByteArray(partitionBytes) { 0xAA.toByte() })

    private fun u16(b: ByteArray, o: Int) = (b[o].toInt() and 0xFF) or ((b[o + 1].toInt() and 0xFF) shl 8)
    private fun u32(b: ByteArray, o: Int): Long = (u16(b, o).toLong()) or (u16(b, o + 2).toLong() shl 16)

    /** Independent sparse applier. Returns the same array it was given, modified. */
    private fun apply(file: ByteArray, partition: ByteArray): ByteArray {
        assertEquals(0xED26FF3AL, u32(file, 0))
        val fileHdr = u16(file, 8); val chunkHdr = u16(file, 10)
        val bs = u32(file, 12).toInt(); val total = u32(file, 16); val n = u32(file, 20)
        assertEquals("piece must declare the whole partition", partition.size.toLong(), total * bs)
        var p = fileHdr; var block = 0L
        for (i in 0 until n) {
            val type = u16(file, p); val cb = u32(file, p + 4); val tsz = u32(file, p + 8).toInt()
            val data = p + chunkHdr
            when (type) {
                0xCAC1 -> { System.arraycopy(file, data, partition, (block * bs).toInt(), (cb * bs).toInt()); block += cb }
                0xCAC2 -> { for (k in 0 until (cb * bs).toInt()) partition[(block * bs).toInt() + k] = file[data + k % 4]; block += cb }
                0xCAC3 -> block += cb
                0xCAC4 -> Unit
                else -> fail("unknown chunk type")
            }
            p += tsz
        }
        assertEquals("every piece must account for the full partition", total, block)
        assertEquals("no stray bytes", file.size, p)
        return partition
    }

    private fun pieceBytes(plan: SparsePlan, source: ImageSource): List<ByteArray> {
        val input = source.open()
        return plan.pieces.map { piece ->
            val bytes = SparsePieceStream(piece, input).readBytes()
            assertEquals("declared piece size must equal the bytes produced", piece.size, bytes.size.toLong())
            bytes
        }
    }

    private fun random(size: Int, seed: Long = 1) = ByteArray(size).also { Random(seed).nextBytes(it) }

    // ------------------------------------------------------------------ planner: raw input

    @Test fun rawImageIsSplitIntoPiecesThatReassembleExactly() {
        val data = random(20 * mib)
        val src = MemoryImage("super.img", data)
        val plan = AndroidSparse.plan(src, max)
        assertTrue("20 MiB cannot fit in one 8 MiB piece", plan.pieces.size >= 3)
        plan.pieces.forEach { assertTrue("piece ${it.size} exceeds the limit", it.size <= max) }
        var partition = ByteArray(data.size) { 0xAA.toByte() }
        for (piece in pieceBytes(plan, src)) partition = apply(piece, partition)
        assertTrue("flashed partition differs from the image", partition.contentEquals(data))
    }

    @Test fun pieceSizeNeverExceedsTheLimitAcrossAwkwardLimits() {
        val data = random(9 * mib + 12 * blk, seed = 5)
        val src = MemoryImage("x.img", data)
        for (limit in longArrayOf(1L * mib, 1L * mib + 1, 1L * mib + 4095, 3L * mib + 7, 5L * mib - 1, 8L * mib)) {
            val plan = AndroidSparse.plan(src, limit)
            plan.pieces.forEach { assertTrue("limit=$limit piece=${it.size}", it.size <= limit) }
            var partition = ByteArray(data.size) { 0xAA.toByte() }
            for (piece in pieceBytes(plan, src)) partition = apply(piece, partition)
            assertTrue("limit=$limit", partition.contentEquals(data))
        }
    }

    @Test fun rawImageNotBlockAlignedIsRefused() {
        try {
            AndroidSparse.plan(MemoryImage("x.img", random(10 * mib + 1)), max)
            fail("expected SparseFormatException")
        } catch (e: SparseFormatException) {
            assertTrue(e.message!!.contains("multiple of"))
        }
    }

    @Test fun absurdlySmallLimitIsRefused() {
        try {
            AndroidSparse.plan(MemoryImage("x.img", random(2 * mib)), 4096)
            fail("expected SparseFormatException")
        } catch (_: SparseFormatException) {
        }
    }

    // ------------------------------------------------------------------ planner: sparse input

    private fun mixedSparse(): ByteArray = buildSparse(
        listOf(
            C.Raw(random(3 * mib, 11)),
            C.Skip(2 * mib / blk),
            C.Fill(4 * mib / blk, 0x5A),
            C.Raw(random(9 * mib, 12)),
            C.Crc,
            C.Skip(1 * mib / blk),
            C.Raw(random(2 * mib, 13)),
        ),
    )

    @Test fun sparseImageIsResplitAndAppliesLikeTheOriginal() {
        val sparse = mixedSparse()
        val totalBytes = (3 + 2 + 4 + 9 + 1 + 2) * mib
        val src = MemoryImage("super.img", sparse)
        val plan = AndroidSparse.plan(src, max)
        assertTrue(plan.pieces.size >= 2)
        plan.pieces.forEach { assertTrue("piece ${it.size} exceeds $max", it.size <= max) }
        var partition = ByteArray(totalBytes) { 0xAA.toByte() }
        for (piece in pieceBytes(plan, src)) partition = apply(piece, partition)
        assertTrue("pieces do not reproduce the original sparse image", partition.contentEquals(reference(sparse, totalBytes)))
    }

    @Test fun sparseImageWithLargerHeadersIsAccepted() {
        val sparse = buildSparse(listOf(C.Raw(random(10 * mib, 3)), C.Fill(8, 1)), fileHdr = 32, chunkHdr = 16)
        val total = 10 * mib + 8 * blk
        val src = MemoryImage("s.img", sparse)
        val plan = AndroidSparse.plan(src, max)
        var partition = ByteArray(total) { 0xAA.toByte() }
        for (piece in pieceBytes(plan, src)) partition = apply(piece, partition)
        assertTrue(partition.contentEquals(reference(sparse, total)))
    }

    private fun assertMalformed(bytes: ByteArray, what: String) {
        try {
            AndroidSparse.plan(MemoryImage("bad.img", bytes), max)
            fail("expected SparseFormatException for: $what")
        } catch (_: SparseFormatException) {
        }
    }

    @Test fun malformedSparseImagesAreRefused() {
        val good = buildSparse(listOf(C.Raw(random(10 * mib, 3))))
        assertMalformed(good.copyOf(good.size - 100), "truncated payload")
        assertMalformed(good + byteArrayOf(1), "trailing byte")
        assertMalformed(buildSparse(listOf(C.Raw(random(10 * mib, 3))), extraTotalBlocks = 5), "header declares more blocks than chunks cover")
        assertMalformed(good.copyOf(20), "truncated header")
        val badType = good.copyOf(); badType[28] = 0x77; badType[29] = 0x77
        assertMalformed(badType, "unknown chunk type")
        assertMalformed(buildSparse(listOf(C.Skip(100))), "image with no data")
        val badMajor = good.copyOf(); badMajor[4] = 2
        assertMalformed(badMajor, "unsupported major version")
    }

    // ------------------------------------------------------------------ engine: policy + end to end

    private class Rig(val device: FakeFastbootDevice, val engine: OperationEngine, val ctx: com.example.otgfastbootflasher.core.safety.SafetyContext, val data: ByteArray)

    private fun rig(
        data: ByteArray = random(20 * mib),
        chunked: Boolean = true,
        maxDownload: String = "0x800000",
        configure: (FakeFastbootDevice) -> Unit = {},
    ): Rig {
        val device = FakeFastbootDevice().also { it.vars["max-download-size"] = maxDownload; configure(it) }
        val profile = Fixtures.profile(flash = "boot, super", chunked = chunked)
        val rig = Fixtures.rig(device)
        val pkg = Fixtures.pkg(images = listOf(MemoryImage("super.img", data)))
        val plan = Fixtures.flashPlan(pkg, partition = "super", imageName = "super.img")
        val verified = Fixtures.verify(rig, profile)
        val ctx = Fixtures.ctx(plan, profile, verified, pkg, Fixtures.approvalsFor(plan, partitions = setOf("super")))
        return Rig(device, rig.engine, ctx, data)
    }

    private fun reassemble(d: FakeFastbootDevice, size: Int): ByteArray {
        var partition = ByteArray(size) { 0xAA.toByte() }
        for ((part, piece) in d.flashLog) { assertEquals("super", part); partition = apply(piece, partition) }
        return partition
    }

    @Test fun profileWithoutPermissionRefusesAnImageLargerThanTheLimit() {
        val r = rig(chunked = false)
        val report = r.engine.execute(r.ctx, CancelSignal.NEVER)
        assertEquals(OverallStatus.BLOCKED, report.overall)
        assertTrue(report.outcomes.first().violations.any { it.code == ViolationCode.IMAGE_TOO_LARGE })
        assertTrue("nothing may reach the device", r.device.destructiveCommands.isEmpty())
    }

    @Test fun permittedProfileFlashesAllPiecesAndTheDeviceEndsWithTheImage() {
        val r = rig()
        val report = r.engine.execute(r.ctx, CancelSignal.NEVER)
        assertEquals(report.outcomes.toString(), OverallStatus.SUCCEEDED, report.overall)
        assertTrue("more than one download was needed", r.device.flashLog.size >= 3)
        assertTrue(reassemble(r.device, r.data.size).contentEquals(r.data))
        // every download was announced within the device's limit
        r.device.commands.filter { it.startsWith("download:") }.forEach { assertTrue(it.removePrefix("download:").toLong(16) <= max) }
    }

    @Test fun imageThatFitsIsStillSentAsIsNotSparse() {
        val r = rig(data = random(4 * mib), maxDownload = "0x10000000")
        val report = r.engine.execute(r.ctx, CancelSignal.NEVER)
        assertEquals(OverallStatus.SUCCEEDED, report.overall)
        assertEquals(1, r.device.flashLog.size)
        assertTrue(r.device.flashLog.single().second.contentEquals(r.data))
    }

    @Test fun anImageThatCannotBeSplitIsBlockedBeforeAnythingIsSent() {
        val r = rig(data = random(10 * mib + 7)) // not block aligned
        val report = r.engine.execute(r.ctx, CancelSignal.NEVER)
        assertEquals(OverallStatus.BLOCKED, report.overall)
        assertTrue(r.device.destructiveCommands.isEmpty())
    }

    @Test fun aFailureAfterTheFirstPieceIsReportedAsPartlyWritten() {
        val r = rig { it.failFlashFromCount = 1 }
        val report = r.engine.execute(r.ctx, CancelSignal.NEVER)
        assertEquals(OverallStatus.FAILED, report.overall)
        val msg = report.outcomes.first().message
        assertTrue(msg, msg.contains("PARTLY written"))
        assertEquals("stops after the failing piece", 1, r.device.flashLog.size)
    }

    @Test fun aFailureOnTheFirstPieceDoesNotClaimAPartialWrite() {
        val r = rig { it.failFlashFromCount = 0 }
        val report = r.engine.execute(r.ctx, CancelSignal.NEVER)
        assertEquals(OverallStatus.FAILED, report.overall)
        assertFalse(report.outcomes.first().message.contains("PARTLY"))
    }

    @Test fun cancelIsHonouredBeforeSendingButIgnoredOnceThePartitionIsPartlyWritten() {
        // Cancel requested only after the first flash has happened: the remaining pieces must still be sent.
        val r = rig()
        val late = CancelSignal { r.device.commands.any { it.startsWith("flash:") } }
        val report = r.engine.execute(r.ctx, late)
        assertEquals(report.outcomes.toString(), OverallStatus.SUCCEEDED, report.overall)
        assertTrue(reassemble(r.device, r.data.size).contentEquals(r.data))

        // Cancel requested from the start: nothing is written.
        val r2 = rig()
        val report2 = r2.engine.execute(r2.ctx, CancelSignal { true })
        assertEquals(OverallStatus.CANCELLED, report2.overall)
        assertTrue(r2.device.flashLog.isEmpty())
    }

    @Test fun aDeviceThatDropsDuringTheFirstDownloadIsNotASuccess() {
        val r = rig { it.disconnectOnCommandPrefix = "download:" }
        val report = r.engine.execute(r.ctx, CancelSignal.NEVER)
        assertTrue(report.overall != OverallStatus.SUCCEEDED)
        assertTrue(r.device.flashLog.isEmpty())
    }

    @Test fun aDisconnectBetweenPiecesIsUnconfirmedAndRequiresReconnect() {
        val r = rig { it.dropAfterFlashNumber = 0 }
        val report = r.engine.execute(r.ctx, CancelSignal.NEVER)
        assertEquals(StepStatus.UNCONFIRMED, report.outcomes.first().status)
        assertTrue(report.requiresReconnect)
        assertEquals(1, r.device.flashLog.size)
    }

    // ------------------------------------------------------------------ profile format

    @Test fun profileKeyDefaultsToFalseAndMustBeABoolean() {
        assertFalse(Fixtures.profile().allowChunkedDownload)
        assertTrue(Fixtures.profile(chunked = true).allowChunkedDownload)
        try {
            DeviceProfileParser.parse(
                "profile-format: 1\nid: a\nmarketing-name: A\nfastboot-product: p\nverification: unverified\nallow-chunked-download: maybe\n",
            )
            fail("expected ProfileFormatException")
        } catch (_: com.example.otgfastbootflasher.core.device.ProfileFormatException) {
        }
    }

    @Test fun sparseDownloadBuffersShortHeaderReadsIntoFullUsbChunks() {
        val r = rig(data = random(10 * mib), maxDownload = "0x400000")
        val report = r.engine.execute(r.ctx, CancelSignal.NEVER)
        assertEquals(report.outcomes.toString(), OverallStatus.SUCCEEDED, report.overall)
        val chunkBytes = com.example.otgfastbootflasher.core.fastboot.FastbootClient.Config().downloadChunkBytes
        val lengths = r.device.downloadWriteLengths
        assertTrue("expected multiple USB writes", lengths.size > r.device.downloads.size)
        // Only the final write of each piece may be shorter than downloadChunkBytes; no 28-byte or 12-byte header writes.
        val shortWrites = lengths.filter { it < chunkBytes }
        assertTrue("expected at most one short tail write per piece (${r.device.downloads.size}), got $shortWrites", shortWrites.size <= r.device.downloads.size)
        assertTrue("short sparse headers (28 B / 12 B) must never be sent as standalone USB writes: $shortWrites", shortWrites.none { it == 28 || it == 12 })
    }
}
