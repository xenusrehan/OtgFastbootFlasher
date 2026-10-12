package com.example.otgfastbootflasher.core.firmware

import com.example.otgfastbootflasher.core.testing.Fixtures
import com.example.otgfastbootflasher.core.testing.ZipBuilder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.nio.file.Files

class FirmwareLoaderTest {
    @get:Rule val tmp = TemporaryFolder()
    private val boot = ByteArray(4096) { (it * 31).toByte() }
    private val vboot = ByteArray(2048) { (it * 17).toByte() }

    @Test fun singleImageGetsHashAndNoCompatibility() {
        val f = tmp.newFile("boot.img").also { it.writeBytes(boot) }
        val p = FirmwareLoader.loadImageFile(f)
        assertFalse(p.hasBlockingProblems)
        assertEquals(Sha256.hex(boot), p.packageSha256)
        assertEquals(CompatibilitySource.NONE, p.compatibility.source)
        assertEquals("boot", p.images.single().suggestedPartition)
        assertEquals(Integrity.INTACT, p.images.single().integrity)
    }

    @Test fun emptyImageIsBlocking() {
        val f = tmp.newFile("boot.img")
        assertTrue(FirmwareLoader.loadImageFile(f).hasBlockingProblems)
    }

    @Test fun validZipWithAndroidInfoLoads() {
        val z = ZipBuilder.build(tmp.root, "fw.zip", listOf(
            "boot.img" to boot, "vendor_boot.img" to vboot,
            "android-info.txt" to "require board=testprod".toByteArray(),
            "flash-all.sh" to "rm -rf /".toByteArray(),
        ))
        val p = FirmwareLoader.loadZip(z)
        assertFalse(p.problems.toString(), p.hasBlockingProblems)
        assertEquals(2, p.images.size)
        assertEquals(setOf("testprod"), p.compatibility.declaredProducts)
        assertEquals(listOf("flash-all.sh"), p.ignoredExecutables)
        assertEquals(Sha256.hex(boot), p.image("boot.img")!!.sha256)
        assertEquals(Sha256.hex(z.readBytes()), p.packageSha256)
    }

    @Test fun zipImageSourceStreamsTheSameBytes() {
        val z = ZipBuilder.build(tmp.root, "fw.zip", listOf("boot.img" to boot))
        val img = FirmwareLoader.loadZip(z).images.single()
        assertTrue(boot.contentEquals(img.source.open().use { it.readBytes() }))
    }

    @Test fun corruptedDataMakesThePackageBlockingAndTheImageCorrupt() {
        val z = ZipBuilder.build(tmp.root, "bad.zip", listOf("boot.img" to boot))
        ZipBuilder.corruptData(z, boot.copyOfRange(10, 110))
        val p = FirmwareLoader.loadZip(z)
        assertTrue(p.hasBlockingProblems)
        assertEquals(Integrity.CORRUPT, p.image("boot.img")!!.integrity)
        assertNull(p.image("boot.img")!!.sha256)
    }

    @Test fun truncatedZipIsBlocking() {
        val z = ZipBuilder.build(tmp.root, "trunc.zip", listOf("boot.img" to boot))
        ZipBuilder.truncate(z, 30)
        val p = FirmwareLoader.loadZip(z)
        assertTrue(p.hasBlockingProblems)
        assertTrue(p.images.isEmpty())
    }

    @Test fun zipWithoutImagesIsNotAFastbootPackage() {
        val z = ZipBuilder.build(tmp.root, "docs.zip", listOf("readme.txt" to "hi".toByteArray()))
        assertTrue(FirmwareLoader.loadZip(z).hasBlockingProblems)
    }

    @Test fun traversalEntriesBlockTheWholePackage() {
        val z = ZipBuilder.build(tmp.root, "evil.zip", listOf("../boot.img" to boot, "ok.img" to vboot))
        assertTrue(FirmwareLoader.loadZip(z).hasBlockingProblems)
    }

    @Test fun invalidOtgManifestIsBlocking() {
        val z = ZipBuilder.build(tmp.root, "m.zip", listOf("boot.img" to boot, "otg-manifest.txt" to "garbage".toByteArray()))
        assertTrue(FirmwareLoader.loadZip(z).hasBlockingProblems)
    }

    @Test fun otgManifestHashMismatchIsBlocking() {
        val wrong = "0".repeat(64)
        val z = ZipBuilder.build(tmp.root, "m2.zip", listOf(
            "boot.img" to boot,
            "otg-manifest.txt" to "manifest-format: 1\nproduct: testprod\nimage: boot.img -> boot sha256=$wrong\n".toByteArray(),
        ))
        val p = FirmwareLoader.loadZip(z)
        assertTrue(p.hasBlockingProblems)
        assertEquals(Integrity.CORRUPT, p.image("boot.img")!!.integrity)
    }

    @Test fun otgManifestWithCorrectHashLoadsCleanly() {
        val z = ZipBuilder.build(tmp.root, "m3.zip", listOf(
            "boot.img" to boot,
            "otg-manifest.txt" to "manifest-format: 1\nproduct: testprod\nimage: boot.img -> boot sha256=${Sha256.hex(boot)}\n".toByteArray(),
        ))
        val p = FirmwareLoader.loadZip(z)
        assertFalse(p.problems.toString(), p.hasBlockingProblems)
        assertEquals("boot", p.image("boot.img")!!.declaredPartition)
    }

    @Test fun directoryLoadsImagesIgnoresScriptsAndSymlinks() {
        val d = tmp.newFolder("fw")
        java.io.File(d, "boot.img").writeBytes(boot)
        java.io.File(d, "flash-all.sh").writeText("echo hi")
        java.io.File(d, "android-info.txt").writeText("require board=testprod")
        val outside = tmp.newFile("secret.img").also { it.writeBytes(vboot) }
        try { Files.createSymbolicLink(java.io.File(d, "link.img").toPath(), outside.toPath()) } catch (_: Exception) { /* symlinks unsupported here */ }
        val p = FirmwareLoader.loadDirectory(d)
        assertFalse(p.problems.toString(), p.hasBlockingProblems)
        assertEquals(listOf("boot.img"), p.images.map { it.name })
        assertEquals(listOf("flash-all.sh"), p.ignoredExecutables)
        assertEquals(setOf("testprod"), p.compatibility.declaredProducts)
        assertNull(p.packageSha256)
    }

    @Test fun duplicateNamesFromSourcesAreBlocking() {
        val p = Fixtures.pkg(listOf(Fixtures.image("boot.img"), Fixtures.image("BOOT.img", seed = 3)))
        assertTrue(p.hasBlockingProblems)
    }

    @Test fun singleImageFromASourceUsesTheImageHashAsThePackageHash() {
        val img = Fixtures.image("boot.img")
        val p = FirmwareLoader.loadSources("boot.img", PackageKind.SINGLE_IMAGE, listOf(img), emptyMap())
        assertEquals(Sha256.hex(img.bytes), p.packageSha256)
    }

    @Test fun emptyDirectoryIsBlocking() {
        assertTrue(FirmwareLoader.loadDirectory(tmp.newFolder("empty")).hasBlockingProblems)
    }
}
