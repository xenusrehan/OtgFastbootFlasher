package com.example.otgfastbootflasher.core.fastboot

import com.example.otgfastbootflasher.core.firmware.AndroidSparse
import com.example.otgfastbootflasher.core.firmware.SparseFormatException
import com.example.otgfastbootflasher.core.testing.FakeFastbootDevice
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.io.InputStream
import java.util.concurrent.atomic.AtomicBoolean

class FastbootTransferOptimizationTest {

    @Rule @JvmField val tmp = TemporaryFolder()

    @Test
    fun defaultDownloadChunkSizeIs256KiB() {
        assertEquals(256 * 1024, FastbootClient.Config().downloadChunkBytes)
    }

    @Test
    fun pipelinedDownloadStreamsExactBytesWithMonotonicProgress() {
        val dev = FakeFastbootDevice()
        val client = FastbootClient(
            dev,
            FastbootClient.Config(commandTimeoutMs = 500, longCommandTimeoutMs = 500, writeTimeoutMs = 500, downloadChunkBytes = 64 * 1024),
        )
        // > 2 * downloadChunkBytes triggers the double-buffered read-ahead pipeline.
        val data = ByteArray(1024 * 1024 + 123) { i -> ((i * 31 + 7) and 0xFF).toByte() }
        val progress = mutableListOf<Long>()
        val res = client.downloadUnchecked(
            data.size.toLong(),
            ByteArrayInputStream(data),
            CancelSignal.NEVER,
            object : FastbootActivityListener {
                override fun onTransfer(bytesDone: Long, bytesTotal: Long) {
                    assertEquals(data.size.toLong(), bytesTotal)
                    progress += bytesDone
                }
            },
        )
        assertTrue(res is FastbootResult.Okay)
        assertArrayEquals(data, dev.downloads.single())
        assertEquals(0L, progress.first())
        assertEquals(data.size.toLong(), progress.last())
        assertTrue("progress must be monotonic", progress.zipWithNext().all { (a, b) -> b >= a })
    }

    @Test
    fun pipelinedDownloadRespectsCancellationCleanly() {
        val dev = FakeFastbootDevice()
        val client = FastbootClient(
            dev,
            FastbootClient.Config(commandTimeoutMs = 500, longCommandTimeoutMs = 500, writeTimeoutMs = 500, downloadChunkBytes = 16 * 1024),
        )
        val cancelled = AtomicBoolean(false)
        val total = 512L * 1024L
        val endless = object : InputStream() {
            override fun read(): Int = 0
            override fun read(b: ByteArray, off: Int, len: Int): Int {
                b.fill(0x5A, off, off + len)
                return len
            }
        }
        assertThrows(FastbootCancelledException::class.java) {
            client.downloadUnchecked(
                total,
                endless,
                CancelSignal { cancelled.get() },
                object : FastbootActivityListener {
                    override fun onTransfer(bytesDone: Long, bytesTotal: Long) {
                        cancelled.set(true)
                    }
                },
            )
        }
    }

    @Test
    fun pipelinedDownloadPropagatesReaderIoException() {
        val dev = FakeFastbootDevice()
        val client = FastbootClient(
            dev,
            FastbootClient.Config(commandTimeoutMs = 500, longCommandTimeoutMs = 500, writeTimeoutMs = 500, downloadChunkBytes = 16 * 1024),
        )
        val failingStream = object : InputStream() {
            private var emitted = 0
            override fun read(): Int = throw IOException("simulated disk read error")
            override fun read(b: ByteArray, off: Int, len: Int): Int {
                if (emitted >= 20_000) throw IOException("simulated disk read error")
                emitted += len
                return len
            }
        }
        val ex = assertThrows(IOException::class.java) {
            client.downloadUnchecked(128L * 1024L, failingStream, CancelSignal.NEVER, object : FastbootActivityListener {})
        }
        assertTrue(ex.message.orEmpty().contains("simulated disk read error"))
    }

    @Test
    fun skipFullyUsesFastSeekAndDetectsOneByteTruncation() {
        val file = File(tmp.root, "seek_test.bin")
        file.writeBytes(ByteArray(100_000) { (it and 0xFF).toByte() })

        FileInputStream(file).use { fis ->
            AndroidSparse.skipFully(fis, 99_999L)
            assertEquals(99_999 and 0xFF, fis.read())
            assertEquals(-1, fis.read())
        }

        FileInputStream(file).use { fis ->
            assertThrows(SparseFormatException::class.java) {
                AndroidSparse.skipFully(fis, 100_001L)
            }
        }
    }
}
