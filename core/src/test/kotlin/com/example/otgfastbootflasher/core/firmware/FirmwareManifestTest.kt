package com.example.otgfastbootflasher.core.firmware

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class FirmwareManifestTest {
    @Test fun androidInfoBoardBecomesDeclaredProducts() {
        val c = FirmwareManifestParser.parseAndroidInfo("require board=avalon|other\nrequire version-bootloader=BL-1|BL-2\n")
        assertEquals(CompatibilitySource.ANDROID_INFO, c.source)
        assertEquals(setOf("avalon", "other"), c.declaredProducts)
        assertEquals(setOf("BL-1", "BL-2"), c.bootloaderVersions)
        assertTrue(c.unverifiableRequirements.isEmpty())
    }

    @Test fun requirementsThatCannotBeCheckedAreReportedNotIgnored() {
        val c = FirmwareManifestParser.parseAndroidInfo("require board=x\nrequire version-baseband=1.2\nrequire weird")
        assertEquals(listOf("require version-baseband=1.2", "require weird"), c.unverifiableRequirements)
    }

    @Test fun androidInfoWithoutRequirementsDeclaresNothing() {
        val c = FirmwareManifestParser.parseAndroidInfo("# nothing\n")
        assertTrue(c.declaredProducts.isEmpty())
    }

    private val h1 = "a".repeat(64)

    @Test fun otgManifestParses() {
        val c = FirmwareManifestParser.parseOtgManifest(
            "manifest-format: 1\nproduct: avalon\nbootloader-version: 1,2\nimage: boot.img -> boot sha256=$h1\n",
        )
        assertEquals(setOf("avalon"), c.declaredProducts)
        assertEquals("boot", c.imagePartitions["boot.img"])
        assertEquals(h1, c.imageHashes["boot.img"])
    }

    @Test fun otgManifestIsStrict() {
        fun bad(text: String) = assertThrows(ManifestFormatException::class.java) { FirmwareManifestParser.parseOtgManifest(text) }
        bad("product: x")                                                                 // no format
        bad("manifest-format: 1")                                                         // no product
        bad("manifest-format: 1\nproduct: x\nsurprise: y")                                // unknown key
        bad("manifest-format: 1\nproduct: x\nimage: boot.img -> bo ot sha256=$h1")        // bad line
        bad("manifest-format: 1\nproduct: x\nimage: boot.img -> boot sha256=zz")          // bad hash
        bad("manifest-format: 1\nproduct: x\nimage: a.img -> boot sha256=$h1\nimage: a.img -> boot sha256=$h1") // duplicate
    }
}
