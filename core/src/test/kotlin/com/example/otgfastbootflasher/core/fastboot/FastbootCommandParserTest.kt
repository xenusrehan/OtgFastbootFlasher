package com.example.otgfastbootflasher.core.fastboot

import com.example.otgfastbootflasher.core.firmware.AndroidSparse
import com.example.otgfastbootflasher.core.firmware.ImageSource
import com.example.otgfastbootflasher.core.device.DeviceMode
import com.example.otgfastbootflasher.core.device.DeviceProfile
import com.example.otgfastbootflasher.core.device.Verification
import com.example.otgfastbootflasher.core.device.DeviceSnapshot
import com.example.otgfastbootflasher.core.testing.FakeFastbootDevice
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

class FastbootCommandParserTest {

    private fun valid(input: String): ParsedFastbootCommand =
        (FastbootCommandParser.parse(input) as FastbootCommandParseResult.Valid).command

    @Test fun parsesReadOnlyAndRebootCommandsWithoutDestructiveFlag() {
        val gv = valid("fastboot getvar current-slot")
        assertEquals("getvar:current-slot", gv.wireCommand)
        assertFalse(gv.isDestructive)

        val rb = valid("reboot bootloader")
        assertEquals("reboot-bootloader", rb.wireCommand)
        assertFalse(rb.isDestructive)
        assertTrue(rb.expectsDisconnect)

        val rf = valid("fastboot reboot fastboot")
        assertEquals("reboot-fastboot", rf.wireCommand)
        assertTrue(rf.expectsDisconnect)

        val gua = valid("flashing get_unlock_ability")
        assertEquals("flashing get_unlock_ability", gua.wireCommand)
        assertFalse(gua.isDestructive)
    }

    @Test fun parsesDestructiveCommandsWithWarnings() {
        val lock = valid("fastboot flashing lock")
        assertEquals("flashing lock", lock.wireCommand)
        assertTrue(lock.isDestructive)
        assertTrue(lock.isBootloaderLock)
        assertTrue(lock.warning!!.contains("REGION CHECK"))
        assertFalse(valid("fastboot flashing unlock").isBootloaderLock)

        val resize = valid("fastboot resize-logical-partition my_company_a 4096")
        assertEquals("resize-logical-partition:my_company_a:4096", resize.wireCommand)
        assertTrue(resize.isDestructive)

        val create = valid("create-logical-partition my_preload_a 0")
        assertEquals("create-logical-partition:my_preload_a:0", create.wireCommand)
        assertTrue(create.isDestructive)

        val slot = valid("fastboot set_active b")
        assertEquals("set_active:b", slot.wireCommand)
        assertTrue(slot.isDestructive)

        val erase = valid("erase cache")
        assertEquals("erase:cache", erase.wireCommand)
        assertTrue(erase.isDestructive)

        val oem = valid("fastboot oem device-info")
        assertEquals("oem device-info", oem.wireCommand)
        assertTrue(oem.isDestructive)
    }

    @Test fun parsesCustomFlashCommandsAndRejectsOtherFileTransferCommands() {
        val flash1 = valid("fastboot flash my_preload_a")
        assertEquals("flash:my_preload_a", flash1.wireCommand)
        assertEquals("my_preload_a", flash1.flashPartition)
        assertTrue(flash1.isDestructive)

        val flash2 = valid("fastboot flash my_company_a my_company.empty.img")
        assertEquals("flash:my_company_a", flash2.wireCommand)
        assertEquals("my_company_a", flash2.flashPartition)
        assertTrue(flash2.isDestructive)

        assertTrue(FastbootCommandParser.parse("fastboot flash") is FastbootCommandParseResult.Invalid)
        assertTrue(FastbootCommandParser.parse("fastboot flash a b c") is FastbootCommandParseResult.Invalid)
        // Critical boot-chain & calibration partitions must be refused
        for (blocked in listOf("abl_a", "xbl_b", "xbl_config_a", "tz_a", "persist", "modemst1", "modemst2", "fsg", "oplusreserve2", "devinfo", "sda", "sde", "sdf", "engineering_cdt_a", "qweslicstore_a", "uefivarstore", "last_parti")) {
            val res = FastbootCommandParser.parse("fastboot flash $blocked")
            assertTrue("Expected '$blocked' to be refused", res is FastbootCommandParseResult.Invalid)
        }

        assertTrue(FastbootCommandParser.parse("fastboot update rom.zip") is FastbootCommandParseResult.Invalid)
        assertTrue(FastbootCommandParser.parse("fastboot boot boot.img") is FastbootCommandParseResult.Invalid)
        assertTrue(FastbootCommandParser.parse("   ") is FastbootCommandParseResult.Invalid)
        assertTrue(FastbootCommandParser.parse("raw " + "a".repeat(65)) is FastbootCommandParseResult.Invalid)
    }

    @Test fun runCommandSendsWireCommandAndReturnsOkay() {
        val dev = FakeFastbootDevice()
        val client = FastbootClient(dev, FastbootClient.Config(commandTimeoutMs = 20, longCommandTimeoutMs = 20, writeTimeoutMs = 20))
        val res = client.runCommand("getvar:product")
        assertTrue(res is FastbootResult.Okay)
        assertEquals("testprod", (res as FastbootResult.Okay).message)
    }

    @Test fun runFlashImageStreamsRawImageToPartition() {
        val dev = FakeFastbootDevice()
        val client = FastbootClient(dev, FastbootClient.Config(commandTimeoutMs = 20, longCommandTimeoutMs = 20, writeTimeoutMs = 20))
        val payload = ByteArray(4096) { (it % 251).toByte() }
        val src = object : ImageSource {
            override val name = "my_company.empty.img"
            override val size = payload.size.toLong()
            override fun open(): InputStream = ByteArrayInputStream(payload)
        }
        val res = client.runFlashImage("my_company_a", src, maxDownloadBytes = 64L * 1024 * 1024, fastbootdMode = true)
        assertTrue(res is FastbootResult.Okay)
    }

    @Test fun sparseRawSizeDetectsValidSparseHeaderAndIgnoresRaw() {
        assertNull(AndroidSparse.sparseRawSize(ByteArrayInputStream(ByteArray(64))))
        val hdr = ByteBuffer.allocate(28).order(ByteOrder.LITTLE_ENDIAN)
            .putInt(AndroidSparse.MAGIC)
            .putShort(1)
            .putShort(0)
            .putShort(28)
            .putShort(12)
            .putInt(4096)
            .putInt(100)
            .putInt(1)
            .putInt(0)
            .array()
        assertEquals(409600L, AndroidSparse.sparseRawSize(ByteArrayInputStream(hdr)))
    }

    @Test fun evaluateTerminalFlashEnforcesHybridProfileAllowlistAndIdentityCheck() {
        val profile = DeviceProfile(
            id = "nord4-test",
            marketingName = "OnePlus Nord 4",
            model = "CPH2661",
            fastbootProducts = setOf("pineapple"),
            fastbootVariants = emptySet(),
            verification = Verification.VERIFIED,
            evidence = "test",
            flashAllowlist = setOf("my_company_b", "my_preload_b", "boot_b"),
            eraseAllowlist = emptySet(),
            criticalPermitted = emptySet(),
            allowUnlock = false,
            allowSlotChange = false,
            notes = "",
            allowChunkedDownload = true,
            fastbootdProducts = setOf("ossi"),
        )
        val matchingSnap = DeviceSnapshot(
            mode = DeviceMode.FASTBOOTD,
            product = "ossi",
            variant = "NA",
            serial = "TESTSERIAL01",
            unlocked = true,
            currentSlot = "b",
            slotCount = 2,
            maxDownloadSize = 256L * 1024 * 1024,
            bootloaderVersion = "unknown",
            sessionId = 1L,
            capturedAtMs = 1L,
        )
        val wrongSnap = matchingSnap.copy(product = "wrong_phone")

        assertTrue(FastbootCommandParser.evaluateTerminalFlash("my_preload_b", profile, matchingSnap) is TerminalFlashGate.AllowedByProfile)
        assertTrue(FastbootCommandParser.evaluateTerminalFlash("splash_b", profile, matchingSnap) is TerminalFlashGate.RequiresOverride)
        assertTrue(FastbootCommandParser.evaluateTerminalFlash("sda", profile, matchingSnap) is TerminalFlashGate.Refused)
        assertTrue(FastbootCommandParser.evaluateTerminalFlash("my_preload_b", profile, wrongSnap) is TerminalFlashGate.Refused)
        assertTrue(FastbootCommandParser.evaluateTerminalFlash("my_preload_b", profile, null) is TerminalFlashGate.Refused)
        assertTrue(FastbootCommandParser.evaluateTerminalFlash("boot_b", null, null) is TerminalFlashGate.RequiresOverride)
        assertTrue(FastbootCommandParser.evaluateTerminalFlash("persist", null, null) is TerminalFlashGate.Refused)
    }

    @Test fun parsesDisableVerityAndVerificationForVbmetaFlash() {
        val both = valid("fastboot --disable-verity --disable-verification flash vbmeta vbmeta.img")
        assertEquals("vbmeta", both.flashPartition)
        assertTrue(both.disableVerity)
        assertTrue(both.disableVerification)
        assertEquals("fastboot --disable-verity --disable-verification flash vbmeta vbmeta.img", both.displayCommand)

        val afterFlash = valid("fastboot flash --disable-verification vbmeta_system_a")
        assertEquals("vbmeta_system_a", afterFlash.flashPartition)
        assertFalse(afterFlash.disableVerity)
        assertTrue(afterFlash.disableVerification)

        assertTrue(FastbootCommandParser.parse("fastboot --disable-verity flash boot boot.img") is FastbootCommandParseResult.Invalid)
        assertTrue(FastbootCommandParser.parse("fastboot --disable-verification reboot") is FastbootCommandParseResult.Invalid)
    }
}
