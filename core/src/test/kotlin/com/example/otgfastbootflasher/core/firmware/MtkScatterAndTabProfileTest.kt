package com.example.otgfastbootflasher.core.firmware

import com.example.otgfastbootflasher.core.device.DeviceProfile
import com.example.otgfastbootflasher.core.device.DeviceProfileParser
import com.example.otgfastbootflasher.core.device.ProfileMatcher
import com.example.otgfastbootflasher.core.operations.OperationPlan
import com.example.otgfastbootflasher.core.operations.OperationStep
import com.example.otgfastbootflasher.core.operations.PortRomPlanner
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class MtkScatterAndTabProfileTest {

    @Rule @JvmField val tmp = TemporaryFolder()

    private fun findProfilesDir(): File {
        var cur: File? = File(System.getProperty("user.dir")).canonicalFile
        while (cur != null) {
            val p = File(cur, "profiles")
            if (p.isDirectory) return p
            cur = cur.parentFile
        }
        error("profiles/ directory not found")
    }

    private fun tabProfile(): DeviceProfile =
        DeviceProfileParser.parse(File(findProfilesDir(), "lenovo-idea-tab-pro-tb373fu.profile").readText())

    private fun nord4Profile(): DeviceProfile =
        DeviceProfileParser.parse(File(findProfilesDir(), "oneplus-nord-4-cph2661.profile").readText())

    @Test
    fun embeddedLenovoTabProfileParsesAndMatchesBothProducts() {
        val tab = tabProfile()
        val nord = nord4Profile()
        assertTrue(tab.isVerified)
        assertEquals("lenovo-idea-tab-pro-tb373fu", tab.id)
        assertTrue("P98300DA1" in tab.fastbootProducts)
        assertTrue("P98300DA2" in tab.fastbootProducts)
        assertTrue("TB373FU" in tab.fastbootdProducts)
        assertTrue("TB375FC" in tab.fastbootdProducts)
        assertTrue("XT2571-1" in tab.fastbootdProducts)
        assertTrue(tab.allowChunkedDownload)
        assertTrue(tab.allowSideload)
        assertTrue(tab.allowUnlock)
        assertTrue(tab.allowSlotChange)
        assertTrue("lk_a" in tab.criticalPermitted)
        assertTrue("super" in tab.flashAllowlist)
        assertFalse("preloader_a" in tab.flashAllowlist)
        assertFalse("nvram" in tab.flashAllowlist)
        assertFalse("proinfo" in tab.flashAllowlist)

        val both = listOf(tab, nord)
        assertEquals(tab.id, ProfileMatcher.forFastbootProduct(both, "P98300DA1").single().id)
        assertEquals(tab.id, ProfileMatcher.forFastbootProduct(both, "P98300DA2").single().id)
        assertEquals(nord.id, ProfileMatcher.forFastbootProduct(both, "pineapple").single().id)
    }

    @Test
    fun parsesFlashXmlAndScatterXmlAndRejectsXxe() {
        val flashXml = """
            <?xml version="1.0" encoding="utf-8"?>
            <flashtool-config version="2.0">
              <general>
                <chip-name>MT6897</chip-name>
                <storage-type>UFS</storage-type>
                <project>P98300DA2</project>
                <dagent>DA_BR.bin</dagent>
                <scatter>../MT6897_Android_scatter.xml</scatter>
              </general>
            </flashtool-config>
        """.trimIndent()
        val cfg = MtkScatterParser.parseFlashXml("flash.xml", flashXml)
        assertNotNull(cfg)
        assertEquals("P98300DA2", cfg!!.project)
        assertEquals("MT6897", cfg.platform)
        assertEquals("UFS", cfg.storageType)
        assertEquals("MT6897_Android_scatter.xml", cfg.scatterFileName)
        assertEquals("DA_BR.bin", cfg.dagent)

        val xxe = """
            <?xml version="1.0"?>
            <!DOCTYPE foo [ <!ENTITY xxe SYSTEM "file:///etc/passwd"> ]>
            <root><project>&xxe;</project></root>
        """.trimIndent()
        assertNull(MtkScatterParser.parseFlashXml("flash.xml", xxe))
        assertNull(MtkScatterParser.parseScatterXml("MT6897_Android_scatter.xml", xxe))
    }

    @Test
    fun portRomPlannerFiltersUnsafeMtkScatterPartitionsAndSupportsSuperOnlyAndAvbFlags() {
        val tab = tabProfile()
        val romDir = tmp.newFolder("mtk_rom")
        val imageDir = File(romDir, "image").also { it.mkdirs() }
        val daDir = File(imageDir, "download_agent").also { it.mkdirs() }
        val optDir = File(romDir, "optional").also { it.mkdirs() }

        File(imageDir, "vbmeta.img").writeBytes(ByteArray(4096) { 1 })
        File(imageDir, "boot.img").writeBytes(ByteArray(4096) { 2 })
        File(imageDir, "vendor_boot.img").writeBytes(ByteArray(4096) { 3 })
        File(imageDir, "super.img").writeBytes(ByteArray(8192) { 4 })
        File(imageDir, "lk_a.img").writeBytes(ByteArray(4096) { 5 })
        File(imageDir, "nvram.img").writeBytes(ByteArray(4096) { 6 })
        File(optDir, "DFE-NEO.zip").writeBytes(ByteArray(128) { 7 })

        File(daDir, "flash.xml").writeText(
            """
            <?xml version="1.0" encoding="utf-8"?>
            <flashtool-config version="2.0">
              <general>
                <chip-name>MT6897</chip-name>
                <storage-type>UFS</storage-type>
                <project>P98300DA2</project>
                <scatter>../MT6897_Android_scatter.xml</scatter>
              </general>
            </flashtool-config>
            """.trimIndent(),
        )
        File(imageDir, "MT6897_Android_scatter.xml").writeText(
            """
            <?xml version="1.0" encoding="utf-8"?>
            <root>
              <general name="MTK_PLATFORM_CFG">
                <platform>MT6897</platform>
                <project>P98300DA2</project>
                <storage>UFS</storage>
              </general>
              <storage_type name="UFS">
                <partition_index name="SYS0"><partition_name>preloader_a</partition_name><file_name>preloader_P98300DA2.bin</file_name><is_download>true</is_download></partition_index>
                <partition_index name="SYS1"><partition_name>pgpt</partition_name><file_name>pgpt</file_name><is_download>true</is_download></partition_index>
                <partition_index name="SYS2"><partition_name>nvram</partition_name><file_name>nvram.img</file_name><is_download>true</is_download></partition_index>
                <partition_index name="SYS3"><partition_name>proinfo</partition_name><file_name>proinfo</file_name><is_download>true</is_download></partition_index>
                <partition_index name="SYS4"><partition_name>lk_a</partition_name><file_name>lk_a.img</file_name><is_download>true</is_download></partition_index>
                <partition_index name="SYS5"><partition_name>boot_a</partition_name><file_name>boot.img</file_name><is_download>true</is_download></partition_index>
                <partition_index name="SYS6"><partition_name>boot_b</partition_name><file_name>boot_b</file_name><is_download>true</is_download></partition_index>
                <partition_index name="SYS7"><partition_name>vendor_boot_a</partition_name><file_name>vendor_boot.img</file_name><is_download>true</is_download></partition_index>
                <partition_index name="SYS8"><partition_name>vbmeta_a</partition_name><file_name>vbmeta.img</file_name><is_download>true</is_download></partition_index>
                <partition_index name="SYS9"><partition_name>super</partition_name><file_name>super.img</file_name><is_download>true</is_download></partition_index>
              </storage_type>
            </root>
            """.trimIndent(),
        )

        val pkg = FirmwareLoader.loadDirectory(romDir)
        assertFalse(pkg.problems.toString(), pkg.hasBlockingProblems)
        assertTrue(PortRomPlanner.isPortRomPackage(pkg))
        assertEquals(listOf("optional/DFE-NEO.zip"), pkg.optionalRecoveryZips)

        val full = PortRomPlanner.build(pkg, tab, currentSlot = "b", disableAvbOnVbmeta = true)
        assertTrue(full.blockingProblems.toString(), full.isReady)
        assertEquals("MT6897_Android_scatter.xml", full.scatterName)
        assertEquals("P98300DA2", full.scatterProject)
        assertEquals("MT6897", full.scatterPlatform)
        assertEquals("UFS", full.scatterStorage)
        val flashes = full.plan.steps.filterIsInstance<OperationStep.Flash>()
        assertEquals(listOf("vbmeta_b", "boot_b", "vendor_boot_b", "super"), flashes.map { it.partition })
        assertTrue(flashes[0].disableVerity && flashes[0].disableVerification)
        assertFalse(flashes[1].disableVerity || flashes[1].disableVerification)
        assertTrue(full.skippedNotes.any { it.contains("preloader_a") })
        assertTrue(full.skippedNotes.any { it.contains("nvram") })
        assertTrue(full.skippedNotes.any { it.contains("lk_a") })

        val quick = PortRomPlanner.build(pkg, tab, currentSlot = "b", superOnly = true)
        assertTrue(quick.blockingProblems.toString(), quick.isReady)
        val quickFlashes = quick.plan.steps.filterIsInstance<OperationStep.Flash>()
        assertEquals(listOf("super"), quickFlashes.map { it.partition })
    }

    @Test
    fun duplicateIdenticalImagesAreDeduplicatedWithoutBlocking() {
        val dir = tmp.newFolder("dup_same")
        val sub = File(dir, "extra").also { it.mkdirs() }
        val bytes = ByteArray(4096) { 9 }
        File(dir, "boot.img").writeBytes(bytes)
        File(sub, "boot.img").writeBytes(bytes)

        val pkg = FirmwareLoader.loadDirectory(dir)
        assertFalse(pkg.problems.toString(), pkg.hasBlockingProblems)
        assertEquals(listOf("boot.img"), pkg.images.map { it.name })
        assertTrue(pkg.problems.any { !it.blocking && it.message.contains("same SHA-256") })
    }

    @Test
    fun unusedConflictingDuplicateInMtkScatterRomDoesNotBlockFlashing() {
        val tab = tabProfile()
        val romDir = tmp.newFolder("mtk_rom_dup_unused")
        val imageDir = File(romDir, "image").also { it.mkdirs() }
        val extraDir = File(romDir, "efuse").also { it.mkdirs() }

        File(imageDir, "vbmeta.img").writeBytes(ByteArray(4096) { 1 })
        File(imageDir, "boot.img").writeBytes(ByteArray(4096) { 2 })
        File(imageDir, "super.img").writeBytes(ByteArray(8192) { 3 })
        // Two different misc_clearbcb.img files in separate folders (as seen in Lenovo/Moto SPFT v6 ROMs).
        File(imageDir, "misc_clearbcb.img").writeBytes(ByteArray(4096) { 10 })
        File(extraDir, "misc_clearbcb.img").writeBytes(ByteArray(4096) { 11 })

        File(imageDir, "MT6897_Android_scatter.xml").writeText(
            """
            <?xml version="1.0" encoding="utf-8"?>
            <root>
              <storage_type name="UFS">
                <partition_index name="SYS0"><partition_name>misc</partition_name><file_name>misc_clearbcb.img</file_name><is_download>true</is_download></partition_index>
                <partition_index name="SYS1"><partition_name>vbmeta_a</partition_name><file_name>vbmeta.img</file_name><is_download>true</is_download></partition_index>
                <partition_index name="SYS2"><partition_name>boot_a</partition_name><file_name>boot.img</file_name><is_download>true</is_download></partition_index>
                <partition_index name="SYS3"><partition_name>super</partition_name><file_name>super.img</file_name><is_download>true</is_download></partition_index>
              </storage_type>
            </root>
            """.trimIndent(),
        )

        val pkg = FirmwareLoader.loadDirectory(romDir)
        assertFalse(pkg.problems.toString(), pkg.hasBlockingProblems)
        assertNull(pkg.image("misc_clearbcb.img"))
        assertTrue(pkg.problems.any { !it.blocking && it.message.contains("misc_clearbcb.img") })

        val bundle = PortRomPlanner.build(pkg, tab, currentSlot = "a")
        assertTrue(bundle.blockingProblems.toString(), bundle.isReady)
        val parts = bundle.plan.steps.filterIsInstance<OperationStep.Flash>().map { it.partition }
        assertEquals(listOf("vbmeta_a", "boot_a", "super"), parts)
    }

    @Test
    fun conflictingDuplicateOfFlashableScatterImageStillBlocks() {
        val romDir = tmp.newFolder("mtk_rom_dup_boot")
        val imageDir = File(romDir, "image").also { it.mkdirs() }
        val altDir = File(romDir, "alt").also { it.mkdirs() }

        File(imageDir, "boot.img").writeBytes(ByteArray(4096) { 1 })
        File(altDir, "boot.img").writeBytes(ByteArray(4096) { 2 })
        File(imageDir, "MT6897_Android_scatter.xml").writeText(
            """
            <?xml version="1.0" encoding="utf-8"?>
            <root>
              <storage_type name="UFS">
                <partition_index name="SYS1"><partition_name>boot_a</partition_name><file_name>boot.img</file_name><is_download>true</is_download></partition_index>
              </storage_type>
            </root>
            """.trimIndent(),
        )

        val pkg = FirmwareLoader.loadDirectory(romDir)
        assertTrue(pkg.hasBlockingProblems)
        assertTrue(pkg.problems.any { it.blocking && it.message.contains("boot.img") })
    }

    @Test
    fun operationPlanRejectsAvbDisableFlagsOnNonVbmetaPartition() {
        val dummyHash = "a".repeat(64)
        val invalid = OperationPlan.create(
            steps = listOf(
                OperationStep.Flash("boot_a", "boot.img", 4096L, dummyHash, disableVerity = true, disableVerification = false),
            ),
            profileId = "lenovo-idea-tab-pro-tb373fu",
            packageLabel = "test",
        )
        assertFalse(invalid.isExecutable)
        assertTrue(invalid.problems.any { it.contains("vbmeta*") })

        val valid = OperationPlan.create(
            steps = listOf(
                OperationStep.Flash("vbmeta_a", "vbmeta.img", 4096L, dummyHash, disableVerity = true, disableVerification = true),
            ),
            profileId = "lenovo-idea-tab-pro-tb373fu",
            packageLabel = "test",
        )
        assertTrue(valid.problems.toString(), valid.isExecutable)
    }
}
