package com.example.otgfastbootflasher.core.device

import com.example.otgfastbootflasher.core.safety.IdentityVerdict
import com.example.otgfastbootflasher.core.safety.IdentityVerifier
import com.example.otgfastbootflasher.core.testing.Fixtures
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** The owner's import file for app versions that do not know the stock FastbootD name 'ossi' yet. */
class OwnerOssiImportProfileTest {
    private fun dir(name: String): File {
        var d: File? = File(System.getProperty("user.dir")).absoluteFile
        while (d != null) { File(d, name).takeIf { it.isDirectory }?.let { return it }; d = d.parentFile }
        error("$name not found")
    }
    private val bundled = DeviceProfileParser.parse(File(dir("profiles"), "oneplus-nord-4-cph2661.profile").readText())
    /** What 0.6.0 ships: the same profile before 'ossi' was added (the case this import file is for). */
    private val bundled060 = DeviceProfileParser.parse(
        File(dir("profiles"), "oneplus-nord-4-cph2661.profile").readText().replace("fastbootd-product: OP5E93L1, ossi", "fastbootd-product: OP5E93L1"),
    )
    private val imported = DeviceProfileParser.parse(File(dir("user-profiles"), "oneplus-nord-4-cph2661-ossi.profile").readText())

    @Test fun theImportFileHasItsOwnIdBecauseTheAppIgnoresAnImportedProfileWithABundledId() {
        assertNotEquals(bundled.id, imported.id)
    }

    @Test fun inFastbootdOssiOnlyTheImportedProfileMatchesSoItIsSelectedAutomaticallyAndVerifies() {
        assertEquals(setOf("OP5E93L1"), bundled060.fastbootdProducts)
        val all = listOf(bundled060, imported)
        val matches = ProfileMatcher.forFastbootProduct(all, "ossi")
        assertEquals(listOf(imported.id), matches.map { it.id })
        assertEquals(imported.id, ProfileMatcher.choose(matches, bundled060.id)?.id)
        val fastbootd = Fixtures.snapshot(product = "ossi", variant = "NA", mode = DeviceMode.FASTBOOTD)
        assertTrue(IdentityVerifier.verify(fastbootd, imported) is IdentityVerdict.Verified)
        val bootloader = Fixtures.snapshot(product = "ossi", variant = "NA", mode = DeviceMode.FASTBOOT_BOOTLOADER)
        assertTrue(IdentityVerifier.verify(bootloader, imported) !is IdentityVerdict.Verified)
    }

    @Test fun apartFromIdNameAndOssiTheImportFileGrantsExactlyWhatTheBundledProfileDoes() {
        assertEquals(setOf("pineapple"), imported.fastbootProducts)
        assertEquals(setOf("OP5E93L1", "ossi"), imported.fastbootdProducts)
        assertEquals(bundled.flashAllowlist, imported.flashAllowlist)
        assertEquals(bundled.eraseAllowlist, imported.eraseAllowlist)
        assertEquals(bundled.criticalPermitted, imported.criticalPermitted)
        assertEquals(bundled.allowUnlock, imported.allowUnlock)
        assertEquals(bundled.allowSlotChange, imported.allowSlotChange)
        assertTrue(imported.isVerified)
    }
}
