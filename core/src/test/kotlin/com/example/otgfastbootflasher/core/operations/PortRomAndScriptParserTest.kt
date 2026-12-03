package com.example.otgfastbootflasher.core.operations

import com.example.otgfastbootflasher.core.device.DeviceProfile
import com.example.otgfastbootflasher.core.device.Verification
import com.example.otgfastbootflasher.core.firmware.FirmwareCompatibility
import com.example.otgfastbootflasher.core.firmware.FirmwareImage
import com.example.otgfastbootflasher.core.firmware.FirmwarePackage
import com.example.otgfastbootflasher.core.firmware.ImageSource
import com.example.otgfastbootflasher.core.firmware.Integrity
import com.example.otgfastbootflasher.core.firmware.PackageKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.InputStream

class PortRomAndScriptParserTest {

    private fun fakeImg(name: String, size: Long): FirmwareImage {
        val sha = "a".repeat(64)
        val src = object : ImageSource {
            override val name = name
            override val size = size
            override fun open(): InputStream = ByteArrayInputStream(ByteArray(0))
        }
        return FirmwareImage(name, size, sha, Integrity.INTACT, src, name.removeSuffix(".img"), sha, null)
    }

    private fun nord4Profile() = DeviceProfile(
        id = "oneplus-nord-4-cph2661",
        marketingName = "OnePlus Nord 4",
        model = "CPH2661",
        fastbootProducts = setOf("pineapple"),
        fastbootVariants = emptySet(),
        verification = Verification.VERIFIED,
        evidence = "test",
        flashAllowlist = setOf(
            "super", "vbmeta_a", "vbmeta_system_a", "vbmeta_vendor_a", "init_boot_a", "boot_a", "vendor_boot_a",
        ),
        eraseAllowlist = setOf("userdata", "metadata"),
        criticalPermitted = setOf("userdata", "metadata"),
        allowUnlock = false,
        allowSlotChange = true,
        notes = "",
        allowChunkedDownload = true,
    )

    @Test fun parsesFlashNord4BatIntoExactSafePlanForStockAndRootVariants() {
        val bat = """
            @echo off
            "%FB%" --set-active=a
            "%FB%" flash vbmeta_a "%ROOT%vbmeta.img"
            "%FB%" flash vbmeta_system_a "%ROOT%vbmeta_system.img"
            "%FB%" flash vbmeta_vendor_a "%ROOT%vbmeta_vendor.img"
            "%FB%" flash super "%ROOT%super.img"
            "%FB%" flash init_boot_a "%ROOT%%IMAGE%"
            "%FB%" -w
            "%FB%" reboot
        """.trimIndent()

        val pkg = FirmwarePackage(
            kind = PackageKind.DIRECTORY,
            label = "COS17Avalon",
            images = listOf(
                fakeImg("vbmeta.img", 12_288L),
                fakeImg("vbmeta_system.img", 4_096L),
                fakeImg("vbmeta_vendor.img", 4_096L),
                fakeImg("super.img", 10_500_000_000L),
                fakeImg("init_boot_stock.img", 8_388_608L),
                fakeImg("init_boot.img", 8_388_608L),
            ),
            compatibility = FirmwareCompatibility.NONE,
            problems = emptyList(),
            packageSha256 = null,
            ignoredExecutables = listOf("FLASH_NORD4.bat"),
            scripts = mapOf("FLASH_NORD4.bat" to bat),
        )

        assertTrue(PortRomPlanner.isPortRomPackage(pkg))
        assertTrue(PortRomPlanner.hasRootVariantChoice(pkg))

        val stock = PortRomPlanner.build(pkg, nord4Profile(), currentSlot = "b", useRootedInitBoot = false, rebootAfter = false)
        assertTrue(stock.blockingProblems.toString(), stock.isReady)
        assertEquals("FLASH_NORD4.bat", stock.scriptName)
        assertEquals("a", stock.targetSlot)
        assertTrue(stock.requestsWipe)
        assertEquals("init_boot_stock.img", stock.selectedInitBootImage)
        assertEquals(5, stock.plan.steps.size)
        assertEquals("vbmeta_a", (stock.plan.steps[0] as OperationStep.Flash).partition)
        assertEquals("vbmeta_system_a", (stock.plan.steps[1] as OperationStep.Flash).partition)
        assertEquals("vbmeta_vendor_a", (stock.plan.steps[2] as OperationStep.Flash).partition)
        assertEquals("super", (stock.plan.steps[3] as OperationStep.Flash).partition)
        assertEquals("init_boot_stock.img", (stock.plan.steps[4] as OperationStep.Flash).imageName)

        val rooted = PortRomPlanner.build(pkg, nord4Profile(), currentSlot = "b", useRootedInitBoot = true, rebootAfter = true)
        assertTrue(rooted.blockingProblems.toString(), rooted.isReady)
        assertEquals(6, rooted.plan.steps.size)
        assertEquals("init_boot.img", (rooted.plan.steps[4] as OperationStep.Flash).imageName)
        assertEquals(OperationStep.Reboot(RebootTarget.NORMAL), rooted.plan.steps[5])
    }

    @Test fun blocksUnsafeSlotAllAndBootChainCommandsInScripts() {
        val unsafeSh = """
            fastboot flash --slot=all abl ../abl.img
            fastboot flash xbl_a ../xbl.img
            fastboot flash super super.img
        """.trimIndent()
        val pkg = FirmwarePackage(
            kind = PackageKind.DIRECTORY,
            label = "unsafe",
            images = listOf(fakeImg("abl.img", 4096), fakeImg("xbl.img", 4096), fakeImg("super.img", 8192)),
            compatibility = FirmwareCompatibility.NONE,
            problems = emptyList(),
            packageSha256 = null,
            ignoredExecutables = listOf("flash.sh"),
            scripts = mapOf("flash.sh" to unsafeSh),
        )
        val bundle = PortRomPlanner.build(pkg, nord4Profile(), currentSlot = "a", rebootAfter = false)
        assertTrue(bundle.blockingProblems.toString(), bundle.isReady)
        assertEquals(1, bundle.plan.steps.size)
        assertEquals("super", (bundle.plan.steps[0] as OperationStep.Flash).partition)
        assertFalse(bundle.skippedNotes.isEmpty())
    }

    @Test fun rejectsUnresolvedVariableOnNonInitBootPartitions() {
        val script = """
            fastboot flash boot_a ${'$'}BOOTIMG
            fastboot flash vendor_boot_a %VB%
        """.trimIndent()
        val pkg = FirmwarePackage(
            kind = PackageKind.DIRECTORY,
            label = "var-test",
            images = listOf(fakeImg("init_boot.img", 8_388_608L)),
            compatibility = FirmwareCompatibility.NONE,
            problems = emptyList(),
            packageSha256 = null,
            ignoredExecutables = listOf("flash.sh"),
            scripts = mapOf("flash.sh" to script),
        )
        val bundle = PortRomPlanner.build(pkg, nord4Profile(), currentSlot = "a", rebootAfter = false)
        assertFalse(bundle.isReady)
        assertTrue(bundle.blockingProblems.any { it.contains("\$BOOTIMG") })
        assertTrue(bundle.blockingProblems.any { it.contains("%VB%") })
    }

    @Test fun recordsSkippedNotesForUnrecognizedCommandsAndHandlesGlobalFlags() {
        val script = """
            fastboot -s TESTSERIAL01 --slot=a flash boot boot.img
            fastboot snapshot-update cancel
            fastboot flashing lock
            fastboot oem device-info
            fastboot flash:raw boot_a boot.img
        """.trimIndent()
        val parsed = FastbootScriptParser.parse("mixed.sh", script)
        assertEquals(1, parsed.actions.size)
        val fl = parsed.actions[0] as ScriptAction.Flash
        assertEquals("boot_a", fl.partition)
        assertEquals("boot.img", fl.imageToken)
        assertEquals(4, parsed.skippedNotes.size)
        assertTrue(parsed.skippedNotes.any { it.contains("snapshot-update cancel") })
        assertTrue(parsed.skippedNotes.any { it.contains("flashing lock") })
        assertTrue(parsed.skippedNotes.any { it.contains("oem device-info") })
        assertTrue(parsed.skippedNotes.any { it.contains("flash:raw") })
    }

    @Test fun buildsAutoDetectedPlanForSuperOnlyPackage() {
        val pkg = FirmwarePackage(
            kind = PackageKind.DIRECTORY,
            label = "super-only",
            images = listOf(fakeImg("super.img", 10_500_000_000L)),
            compatibility = FirmwareCompatibility.NONE,
            problems = emptyList(),
            packageSha256 = null,
            ignoredExecutables = emptyList(),
        )
        assertTrue(PortRomPlanner.isPortRomPackage(pkg))
        val bundle = PortRomPlanner.build(pkg, nord4Profile(), currentSlot = "a", rebootAfter = false)
        assertTrue(bundle.blockingProblems.toString(), bundle.isReady)
        assertEquals(null, bundle.scriptName)
        assertEquals(1, bundle.plan.steps.size)
        assertEquals("super", (bundle.plan.steps[0] as OperationStep.Flash).partition)
    }
}
