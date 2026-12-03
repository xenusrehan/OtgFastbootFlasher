package com.example.otgfastbootflasher.core.fastboot

import com.example.otgfastbootflasher.core.device.DeviceMode
import com.example.otgfastbootflasher.core.testing.FakeFastbootDevice
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class FastbootIdentityReaderTest {
    private fun reader(dev: FakeFastbootDevice) =
        FastbootIdentityReader(FastbootClient(dev, FastbootClient.Config(commandTimeoutMs = 20, longCommandTimeoutMs = 20, writeTimeoutMs = 20))) { 123L }

    @Test fun readsTheIdentityFieldsExactlyAsReported() {
        val s = reader(FakeFastbootDevice()).read(sessionId = 7)
        assertEquals("testprod", s.product)
        assertEquals("TV1", s.variant)
        assertEquals("ABC123456789", s.serial)
        assertEquals(DeviceMode.FASTBOOT_BOOTLOADER, s.mode)
        assertEquals(false, s.unlocked)
        assertEquals("a", s.currentSlot)
        assertEquals(2, s.slotCount)
        assertEquals(0x10000000L, s.maxDownloadSize)
        assertEquals(7L, s.sessionId)
        assertEquals(123L, s.capturedAtMs)
        assertTrue(s.consistent)
    }

    @Test fun isUserspaceYesMeansFastbootd() {
        val dev = FakeFastbootDevice().apply { vars["is-userspace"] = "yes" }
        assertEquals(DeviceMode.FASTBOOTD, reader(dev).read(1).mode)
    }

    @Test fun missingIsUserspaceMeansUnknownModeNotAnAssumption() {
        val dev = FakeFastbootDevice().apply { vars.remove("is-userspace") }
        assertEquals(DeviceMode.UNKNOWN, reader(dev).read(1).mode)
    }

    @Test fun missingProductStaysNull() {
        val dev = FakeFastbootDevice().apply { vars.remove("product") }
        assertNull(reader(dev).read(1).product)
    }

    @Test fun productThatChangesWithinOneReadingIsFlaggedInconsistent() {
        val dev = FakeFastbootDevice().apply { flipProductAfter = 1; flipProductTo = "someone-else" }
        val s = reader(dev).read(1)
        assertFalse(s.consistent)
        assertTrue(s.inconsistencyReason!!.contains("someone-else"))
    }

    @Test fun getvarAllDisagreeingWithDirectProductIsInconsistent() {
        val dev = FakeFastbootDevice().apply { getvarAllProductOverride = "pineapple-like-other" }
        val s = reader(dev).read(1, includeAllVars = true)
        assertFalse(s.consistent)
        assertTrue(s.inconsistencyReason!!.contains("getvar:all"))
    }

    @Test fun getvarAllAgreeingWithDirectProductIsConsistent() {
        val s = reader(FakeFastbootDevice()).read(1, includeAllVars = true)
        assertTrue(s.consistent)
        assertEquals("testprod", s.rawVars["product"])
    }

    @Test fun unlockedValuesAreParsedStrictly() {
        val yes = FakeFastbootDevice().apply { vars["unlocked"] = "yes" }
        val weird = FakeFastbootDevice().apply { vars["unlocked"] = "maybe" }
        assertEquals(true, reader(yes).read(1).unlocked)
        assertNull(reader(weird).read(1).unlocked)
    }

    private fun fastbootdVars(extra: Map<String, String> = emptyMap()) =
        FakeFastbootDevice.DEFAULT_VARS + mapOf("is-userspace" to "yes", "super-partition-name" to "super") + extra

    @Test fun fastbootdWithAnEmptyGetvarAllFallsBackToAskingForSuperAndPartitionSizesOneByOne() {
        val dev = FakeFastbootDevice(fastbootdVars(mapOf(
            "partition-size:super" to "0x380000000", "partition-size:system_a" to "0x1000", "partition-size:odm_dlkm_b" to "0x2000",
            "snapshot-update-status" to "none",
        ))).apply { getvarAllStyle = "empty" }
        val s = reader(dev).read(sessionId = 1, includeAllVars = true)
        assertEquals(DeviceMode.FASTBOOTD, s.mode)
        assertEquals("0x380000000", s.rawVars["partition-size:super"])
        assertEquals("0x1000", s.rawVars["partition-size:system_a"])
        assertEquals("0x2000", s.rawVars["partition-size:odm_dlkm_b"])
        assertEquals("none", s.rawVars["snapshot-update-status"])
        assertEquals("super", s.rawVars["super-partition-name"])
        assertTrue(s.varAllNote!!, s.varAllNote!!.contains("0 INFO lines"))
        assertTrue(s.consistent)
    }

    @Test fun bootloaderModeDoesNotRunTheFastbootdFallback() {
        val dev = FakeFastbootDevice().apply { getvarAllStyle = "empty" }
        val s = reader(dev).read(sessionId = 1, includeAllVars = true)
        assertEquals(DeviceMode.FASTBOOT_BOOTLOADER, s.mode)
        assertTrue(s.rawVars.isEmpty())
        assertTrue(dev.commands.none { it.startsWith("getvar:partition-size:") })
    }

    @Test fun workingGetvarAllHasNoNoteAndNoFallback() {
        val dev = FakeFastbootDevice(fastbootdVars())
        val s = reader(dev).read(sessionId = 1, includeAllVars = true)
        assertEquals(null, s.varAllNote)
        assertTrue(dev.commands.none { it.startsWith("getvar:partition-size:") })
    }

    @Test fun parseSizeHandlesHexDecimalAndGarbage() {
        assertEquals(0x10000000L, FastbootIdentityReader.parseSize("0x10000000"))
        assertEquals(4096L, FastbootIdentityReader.parseSize("4096"))
        assertNull(FastbootIdentityReader.parseSize("lots"))
        assertNull(FastbootIdentityReader.parseSize(null))
    }
}
