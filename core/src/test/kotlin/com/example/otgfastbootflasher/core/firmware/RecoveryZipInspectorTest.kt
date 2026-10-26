package com.example.otgfastbootflasher.core.firmware

import com.example.otgfastbootflasher.core.testing.ZipBuilder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class RecoveryZipInspectorTest {
    @get:Rule val tmp = TemporaryFolder()

    private fun validPayloadHeader(): ByteArray =
        "CrAU".toByteArray(Charsets.US_ASCII) + ByteArray(64) { (it + 1).toByte() }

    @Test fun loadsValidAbPayloadRecoveryZipAndComputesSha256() {
        val metadata = """
            ota-type=AB
            pre-device=testprod
            post-build=testprod-user/15/AP3A/12345:user/release-keys
            post-security-patch-level=2026-10-01
            post-timestamp=1760000000
        """.trimIndent().toByteArray()
        val zip = ZipBuilder.build(
            tmp.root,
            "rom-ota.zip",
            listOf(
                "META-INF/com/android/metadata" to metadata,
                "META-INF/com/android/otacert" to "cert".toByteArray(),
                "payload.bin" to validPayloadHeader(),
                "payload_properties.txt" to "FILE_HASH=abc\n".toByteArray(),
            ),
        )

        val pkg = RecoveryZipLoader.load(zip)
        assertFalse(pkg.problems.toString(), pkg.hasBlockingProblems)
        assertTrue(pkg.isSideloadableFormat)
        assertEquals(RecoveryPackageFormat.AB_PAYLOAD_OTA, pkg.format)
        assertEquals(RecoveryCompatibilitySource.ANDROID_OTA_METADATA, pkg.compatibility.source)
        assertEquals(setOf("testprod"), pkg.compatibility.declaredDevices)
        assertEquals("AB", pkg.compatibility.otaType)
        assertEquals("2026-10-01", pkg.compatibility.postSecurityPatchLevel)
        assertTrue(pkg.compatibility.hasOtaCert)
        assertFalse(pkg.compatibility.isIncrementalOta)
        assertEquals(Sha256.hex(zip.readBytes()), pkg.sha256)
    }

    @Test fun loadsValidUpdaterScriptRomZipAndExtractsDeclaredDevice() {
        val script = """
            assert(getprop("ro.product.device") == "testprod" || getprop("ro.build.product") == "testprod" || abort("E3004: This package is for testprod"));
            ui_print("Installing custom ROM...");
        """.trimIndent().toByteArray()
        val zip = ZipBuilder.build(
            tmp.root,
            "custom-rom.zip",
            listOf(
                "META-INF/com/google/android/updater-script" to script,
                "META-INF/com/google/android/update-binary" to ByteArray(128) { 0x7f },
                "META-INF/CERT.RSA" to ByteArray(64) { 1 },
            ),
        )

        val pkg = RecoveryZipLoader.load(zip)
        assertFalse(pkg.problems.toString(), pkg.hasBlockingProblems)
        assertEquals(RecoveryPackageFormat.UPDATER_SCRIPT_ROM, pkg.format)
        assertEquals(RecoveryCompatibilitySource.UPDATER_SCRIPT_ASSERT, pkg.compatibility.source)
        assertEquals(setOf("testprod"), pkg.compatibility.declaredDevices)
        assertEquals(Sha256.hex(zip.readBytes()), pkg.sha256)
    }

    @Test fun rejectsFastbootImageArchiveAsWrongPackageTypeForSideload() {
        val zip = ZipBuilder.build(
            tmp.root,
            "fastboot-images.zip",
            listOf(
                "boot.img" to ByteArray(4096) { 1 },
                "vendor_boot.img" to ByteArray(4096) { 2 },
                "android-info.txt" to "require board=testprod".toByteArray(),
            ),
        )

        val pkg = RecoveryZipLoader.load(zip)
        assertEquals(RecoveryPackageFormat.FASTBOOT_IMAGE_ARCHIVE, pkg.format)
        assertFalse(pkg.isSideloadableFormat)
        assertTrue(pkg.hasBlockingProblems)
        assertNotNull(pkg.sha256)
    }

    @Test fun rejectsUnrecognizedZipWithoutRecoveryStructure() {
        val zip = ZipBuilder.build(
            tmp.root,
            "notes.zip",
            listOf("readme.txt" to "hello world".toByteArray()),
        )

        val pkg = RecoveryZipLoader.load(zip)
        assertEquals(RecoveryPackageFormat.UNRECOGNIZED_ARCHIVE, pkg.format)
        assertFalse(pkg.isSideloadableFormat)
        assertTrue(pkg.hasBlockingProblems)
    }

    @Test fun detectsIncrementalOtaPreBuildRequirement() {
        val metadata = """
            ota-type=AB
            pre-device=testprod
            pre-build=testprod/old/14:user/release-keys
            post-build=testprod/new/15:user/release-keys
        """.trimIndent().toByteArray()
        val zip = ZipBuilder.build(
            tmp.root,
            "incremental-ota.zip",
            listOf(
                "META-INF/com/android/metadata" to metadata,
                "payload.bin" to validPayloadHeader(),
            ),
        )

        val pkg = RecoveryZipLoader.load(zip)
        assertTrue(pkg.compatibility.isIncrementalOta)
        assertEquals("testprod/old/14:user/release-keys", pkg.compatibility.preBuild)
        assertTrue(pkg.compatibility.unverifiableRequirements.isNotEmpty())
    }

    @Test fun flagsInvalidPayloadMagicInsideRecoveryZipAsBlocking() {
        val zip = ZipBuilder.build(
            tmp.root,
            "bad-payload.zip",
            listOf(
                "META-INF/com/android/metadata" to "pre-device=testprod\n".toByteArray(),
                "payload.bin" to ByteArray(64) { 0x42 },
            ),
        )

        val pkg = RecoveryZipLoader.load(zip)
        assertTrue(pkg.hasBlockingProblems)
        assertTrue(pkg.problems.any { it.blocking && it.message.contains("CrAU") })
    }
}
