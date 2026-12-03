package com.example.otgfastbootflasher.core.fastboot

import com.example.otgfastbootflasher.core.testing.FakeFastbootDevice
import com.example.otgfastbootflasher.core.transport.TransportDisconnectedException
import com.example.otgfastbootflasher.core.transport.TransportTimeoutException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.IOException

class FastbootClientTest {
    private fun client(dev: FakeFastbootDevice) =
        FastbootClient(dev, FastbootClient.Config(commandTimeoutMs = 20, longCommandTimeoutMs = 20, writeTimeoutMs = 20, downloadChunkBytes = 512))

    private val noListener = object : FastbootActivityListener {}

    @Test fun getVarReturnsValueOrNull() {
        val c = client(FakeFastbootDevice())
        assertEquals("testprod", c.getVar("product"))
        assertNull(c.getVar("no-such-variable"))
    }

    @Test fun getVarAllAcceptsLongFastbootdLines() {
        val long = "f".repeat(150)
        val dev = FakeFastbootDevice(FakeFastbootDevice.DEFAULT_VARS + ("system-fingerprint" to long))
        val all = client(dev).getVarAll().toMap()
        assertEquals(long, all["system-fingerprint"])
        assertEquals("testprod", all["product"])
    }

    @Test fun anOversizeGetVarAllLineFailsButTheNextCommandStillWorks() {
        // Without draining, the rest of the abandoned reply would be read as the answer to the next command (or, on a
        // real FastbootD, would block it from reading commands at all).
        val dev = FakeFastbootDevice(FakeFastbootDevice.DEFAULT_VARS + ("zz-too-long" to "z".repeat(400)))
        val c = client(dev)
        val e = assertThrows(FastbootProtocolException::class.java) { c.getVarAll() }
        assertTrue(e.message!!, e.message!!.startsWith("getvar:all: Response too long"))
        assertEquals("testprod", c.getVar("product"))
        assertEquals("BL-1.0", c.getVar("version-bootloader"))
    }

    @Test fun anOversizeSingleGetVarAnswerIsDrainedToo() {
        val dev = FakeFastbootDevice(FakeFastbootDevice.DEFAULT_VARS + ("big" to "b".repeat(400)))
        val c = client(dev)
        assertThrows(FastbootProtocolException::class.java) { c.getVar("big") }
        assertEquals("testprod", c.getVar("product"))
    }

    @Test fun getVarRejectsUnsafeNames() {
        val c = client(FakeFastbootDevice())
        assertThrows(IllegalArgumentException::class.java) { c.getVar("product;reboot") }
        assertThrows(IllegalArgumentException::class.java) { c.getVar("") }
        assertThrows(IllegalArgumentException::class.java) { c.getVar("a b") }
    }

    @Test fun getVarAllParsesInfoLines() {
        val c = client(FakeFastbootDevice())
        val all = c.getVarAll().toMap()
        assertEquals("testprod", all["product"])
        assertEquals("a", all["current-slot"])
    }

    @Test fun parseVarLinesHandlesBootloaderPrefixAndJunk() {
        val parsed = FastbootClient.parseVarLines(listOf("(bootloader) product: avalon", "garbage", "key: value: more"))
        assertEquals(listOf("product" to "avalon", "key" to "value: more"), parsed)
    }

    @Test fun parseVarLinesAcceptsKeyValueWithoutASpace() {
        val parsed = FastbootClient.parseVarLines(listOf("partition-size:system_a:0x1000", "is-userspace:yes", "trailing:", ":novalue"))
        assertEquals(listOf("partition-size:system_a" to "0x1000", "is-userspace" to "yes"), parsed)
    }

    @Test fun getVarAllReadsSpacelessFastbootdLines() {
        val dev = FakeFastbootDevice().apply { getvarAllStyle = "nospace" }
        val all = client(dev).getVarAll().toMap()
        assertEquals("testprod", all["product"])
        assertNull(client(dev).lastVarAllNote)
    }

    @Test fun getVarAllExplainsAnEmptyAnswer() {
        val c = client(FakeFastbootDevice().apply { getvarAllStyle = "empty" })
        assertTrue(c.getVarAll().isEmpty())
        assertTrue(c.lastVarAllNote!!, c.lastVarAllNote!!.contains("0 INFO lines"))
    }

    @Test fun getVarAllExplainsAFailAnswer() {
        val c = client(FakeFastbootDevice().apply { getvarAllStyle = "fail" })
        assertTrue(c.getVarAll().isEmpty())
        assertTrue(c.lastVarAllNote!!, c.lastVarAllNote!!.contains("FAIL: not supported here"))
    }

    @Test fun getVarAllExplainsLinesItCouldNotRead() {
        val dev = FakeFastbootDevice(mapOf("a-weird-line-without-separator" to "")).apply { getvarAllStyle = "nospace" }
        val c = client(dev)
        // "INFOkey:" has nothing after the colon, so it cannot be read as a variable.
        assertTrue(c.getVarAll().isEmpty())
        assertTrue(c.lastVarAllNote!!, c.lastVarAllNote!!.contains("none looked like 'key: value'"))
    }

    @Test fun timeoutIsReportedNotSwallowed() {
        val dev = FakeFastbootDevice().apply { silentForCommandPrefix = "getvar:product" }
        assertThrows(TransportTimeoutException::class.java) { client(dev).getVar("product") }
    }

    @Test fun disconnectIsReported() {
        val dev = FakeFastbootDevice().apply { disconnectOnCommandPrefix = "getvar:" }
        assertThrows(TransportDisconnectedException::class.java) { client(dev).getVar("product") }
    }

    @Test fun malformedResponseIsAProtocolError() {
        val dev = FakeFastbootDevice().apply { garbageForCommandPrefix = "getvar:" }
        assertThrows(FastbootProtocolException::class.java) { client(dev).getVar("product") }
    }

    @Test fun rebootCommandsSendExactlyTheDocumentedStrings() {
        val a = FakeFastbootDevice().also { client(it).reboot() }
        val b = FakeFastbootDevice().also { client(it).rebootBootloader() }
        val c = FakeFastbootDevice().also { client(it).rebootFastbootd() }
        assertEquals(listOf("reboot"), a.commands)
        assertEquals(listOf("reboot-bootloader"), b.commands)
        assertEquals(listOf("reboot-fastboot"), c.commands)
    }

    @Test fun failedRebootIsReportedAsFailed() {
        val dev = FakeFastbootDevice().apply { failReboot = "not allowed" }
        val r = client(dev).reboot()
        assertTrue(r is FastbootResult.Failed)
        assertEquals("not allowed", (r as FastbootResult.Failed).message)
    }

    @Test fun downloadSendsExactBytesAndReportsProgress() {
        val dev = FakeFastbootDevice()
        val data = ByteArray(2000) { it.toByte() }
        val progress = mutableListOf<Long>()
        val r = client(dev).downloadUnchecked(data.size.toLong(), ByteArrayInputStream(data), CancelSignal.NEVER, object : FastbootActivityListener {
            override fun onTransfer(bytesDone: Long, bytesTotal: Long) { progress += bytesDone }
        })
        assertTrue(r is FastbootResult.Okay)
        assertEquals("download:000007d0", dev.commands.first())
        assertEquals(0L, progress.first())
        assertEquals(2000L, progress.last())
        assertTrue("progress must be monotonic", progress.zipWithNext().all { (a, b) -> b >= a })
    }

    @Test fun flashStoresImageUnderRequestedPartitionAndGetsOkay() {
        val dev = FakeFastbootDevice()
        val data = ByteArray(1500) { (it * 3).toByte() }
        val r = client(dev).flashUnchecked("boot", data.size.toLong(), ByteArrayInputStream(data), CancelSignal.NEVER, noListener)
        assertTrue(r is FastbootResult.Okay)
        assertTrue(data.contentEquals(dev.flashed["boot"]))
    }

    @Test fun flashFailureFromDeviceIsNotSuccess() {
        val dev = FakeFastbootDevice().apply { failFlash = "partition table doesn't exist" }
        val r = client(dev).flashUnchecked("boot", 100, ByteArrayInputStream(ByteArray(100)), CancelSignal.NEVER, noListener)
        assertTrue(r is FastbootResult.Failed)
    }

    @Test fun deviceAnnouncingDifferentDataLengthIsAProtocolError() {
        val dev = FakeFastbootDevice().apply { dataLengthOverride = 10 }
        assertThrows(FastbootProtocolException::class.java) {
            client(dev).downloadUnchecked(100, ByteArrayInputStream(ByteArray(100)), CancelSignal.NEVER, noListener)
        }
    }

    @Test fun shortSourceIsAnErrorNotASilentTruncation() {
        val dev = FakeFastbootDevice()
        assertThrows(IOException::class.java) {
            client(dev).downloadUnchecked(1000, ByteArrayInputStream(ByteArray(600)), CancelSignal.NEVER, noListener)
        }
    }

    @Test fun cancellingDuringDownloadStopsTransfer() {
        val dev = FakeFastbootDevice()
        var chunks = 0
        val cancel = CancelSignal { chunks++ >= 2 }
        assertThrows(FastbootCancelledException::class.java) {
            client(dev).downloadUnchecked(5000, ByteArrayInputStream(ByteArray(5000)), cancel, noListener)
        }
        assertTrue(dev.flashed.isEmpty())
        assertTrue(dev.commands.none { it.startsWith("flash:") })
    }

    @Test fun invalidPartitionNamesAreRejectedBeforeAnythingIsSent() {
        val dev = FakeFastbootDevice()
        val c = client(dev)
        assertThrows(IllegalArgumentException::class.java) { c.eraseUnchecked("boot:evil", noListener) }
        assertThrows(IllegalArgumentException::class.java) { c.eraseUnchecked("", noListener) }
        assertThrows(IllegalArgumentException::class.java) { c.eraseUnchecked("a".repeat(64), noListener) }
        assertTrue(dev.commands.isEmpty())
    }

    @Test fun overlongOrNonAsciiCommandsAreRejected() {
        val c = client(FakeFastbootDevice())
        assertThrows(IllegalArgumentException::class.java) { c.getVar("a".repeat(60)) }
    }

    @Test fun publicApiHasNoUnmangledDestructiveMethods() {
        // The destructive methods are `internal`, so Kotlin mangles their JVM names with the module name.
        val risky = listOf("flash", "erase", "unlock", "download", "setActive")
        val leaks = FastbootClient::class.java.declaredMethods
            .filter { java.lang.reflect.Modifier.isPublic(it.modifiers) }
            .filter { m -> risky.any { m.name.startsWith(it) } && !m.name.contains('$') }
        assertTrue("Public destructive methods found: ${leaks.map { it.name }}", leaks.isEmpty())
    }
}
