package com.example.otgfastbootflasher.core.firmware

import com.example.otgfastbootflasher.core.testing.ZipBuilder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ZipInspectorTest {
    @get:Rule val tmp = TemporaryFolder()

    private val boot = ByteArray(4096) { (it * 31).toByte() }

    @Test fun safeNamesAcceptedUnsafeRejected() {
        assertTrue(ZipInspector.isSafeEntryName("boot.img"))
        assertTrue(ZipInspector.isSafeEntryName("images/boot.img"))
        listOf("../boot.img", "a/../../b.img", "/etc/passwd", "\\windows\\x.img", "C:\\x.img", "c:x.img", "a\\b.img", "x\u0000.img", "", "./x.img")
            .forEach { assertFalse("should reject '$it'", ZipInspector.isSafeEntryName(it)) }
        assertFalse(ZipInspector.isSafeEntryName("a".repeat(300)))
    }

    @Test fun classifiesEntries() {
        assertEquals(EntryKind.IMAGE, ZipInspector.classify("x/boot.IMG"))
        assertEquals(EntryKind.ANDROID_INFO, ZipInspector.classify("android-info.txt"))
        assertEquals(EntryKind.OTG_MANIFEST, ZipInspector.classify("sub/otg-manifest.txt"))
        listOf("flash-all.sh", "flash_all.bat", "tool.exe", "x.ps1", "lib.so", "evil.apk").forEach {
            assertEquals(it, EntryKind.EXECUTABLE_OR_SCRIPT, ZipInspector.classify(it))
        }
        assertEquals(EntryKind.OTHER, ZipInspector.classify("readme.txt"))
    }

    @Test fun listsAValidArchive() {
        val z = ZipBuilder.build(tmp.root, "ok.zip", listOf("boot.img" to boot, "android-info.txt" to "require board=x".toByteArray()))
        val r = ZipInspector.inspect(z)
        assertTrue(r.isUsable)
        assertEquals(2, r.entries.size)
        assertEquals(4096L, r.entries.first { it.name == "boot.img" }.size)
    }

    @Test fun pathTraversalEntriesAreFlaggedAndNeverListedAsUsable() {
        val z = ZipBuilder.build(tmp.root, "evil.zip", listOf("../../boot.img" to boot, "ok.img" to boot))
        val r = ZipInspector.inspect(z)
        assertFalse(r.isUsable)
        assertTrue(r.problems.any { it.code == ZipProblemCode.UNSAFE_PATH })
        assertNull(r.entries.firstOrNull { it.name.contains("..") })
    }

    @Test fun caseOnlyDuplicatesAreFlagged() {
        val z = ZipBuilder.build(tmp.root, "dup.zip", listOf("boot.img" to boot, "BOOT.img" to boot))
        assertTrue(ZipInspector.inspect(z).problems.any { it.code == ZipProblemCode.DUPLICATE_ENTRY })
    }

    @Test fun exactDuplicateNamesAreFlagged() {
        val z = ZipBuilder.build(tmp.root, "dup2.zip", listOf("a.img" to boot, "b.img" to boot))
        ZipBuilder.renameEverywhere(z, "b.img", "a.img")
        val r = ZipInspector.inspect(z)
        assertTrue("problems: ${r.problems}", r.problems.any { it.code == ZipProblemCode.DUPLICATE_ENTRY })
    }

    @Test fun truncatedArchiveIsCorrupt() {
        val z = ZipBuilder.build(tmp.root, "t.zip", listOf("boot.img" to boot))
        ZipBuilder.truncate(z, 40)
        val r = ZipInspector.inspect(z)
        assertTrue(r.problems.any { it.code == ZipProblemCode.CORRUPT_ARCHIVE })
        assertTrue(r.entries.isEmpty())
    }

    @Test fun garbageFileIsCorrupt() {
        val f = tmp.newFile("garbage.zip").also { it.writeText("this is not a zip") }
        assertTrue(ZipInspector.inspect(f).problems.any { it.code == ZipProblemCode.CORRUPT_ARCHIVE })
    }

    @Test fun tooManyEntriesIsRefused() {
        val z = ZipBuilder.build(tmp.root, "many.zip", (1..20).map { "f$it.img" to ByteArray(4) })
        val r = ZipInspector.inspect(z, ZipInspector.Limits(maxEntries = 10))
        assertTrue(r.problems.any { it.code == ZipProblemCode.TOO_MANY_ENTRIES })
    }

    @Test fun oversizedEntriesAndArchivesAreRefused() {
        val z = ZipBuilder.build(tmp.root, "big.zip", listOf("a.img" to ByteArray(1000), "b.img" to ByteArray(1000)))
        assertTrue(ZipInspector.inspect(z, ZipInspector.Limits(maxEntryBytes = 500)).problems.any { it.code == ZipProblemCode.ENTRY_TOO_LARGE })
        assertTrue(ZipInspector.inspect(z, ZipInspector.Limits(maxTotalBytes = 1500)).problems.any { it.code == ZipProblemCode.ARCHIVE_TOO_LARGE })
    }

    @Test fun verifyEntryReturnsShaForGoodData() {
        val z = ZipBuilder.build(tmp.root, "v.zip", listOf("boot.img" to boot))
        val info = ZipInspector.inspect(z).entries.single()
        val v = ZipInspector.verifyEntry(z, info)
        assertNull(v.problem)
        assertEquals(Sha256.hex(boot), v.sha256)
    }

    @Test fun verifyEntryDetectsCorruptedDataThatZipFileItselfWouldNotCatch() {
        val z = ZipBuilder.build(tmp.root, "c.zip", listOf("boot.img" to boot))
        ZipBuilder.corruptData(z, boot.copyOfRange(100, 200))
        val info = ZipInspector.inspect(z).entries.single()
        val v = ZipInspector.verifyEntry(z, info)
        assertEquals(ZipProblemCode.CRC_MISMATCH, v.problem?.code)
        assertNull(v.sha256)
    }

    @Test fun readSmallTextHonoursSizeLimit() {
        val z = ZipBuilder.build(tmp.root, "t2.zip", listOf("android-info.txt" to "hello".toByteArray(), "otg-manifest.txt" to ByteArray(2000) { 'a'.code.toByte() }))
        val entries = ZipInspector.inspect(z).entries
        assertEquals("hello", ZipInspector.readSmallText(z, entries.first { it.name == "android-info.txt" }))
        assertNull(ZipInspector.readSmallText(z, entries.first { it.name == "otg-manifest.txt" }, maxBytes = 100))
        assertNotNull(ZipInspector.readSmallText(z, entries.first { it.name == "otg-manifest.txt" }, maxBytes = 4000))
    }
}
