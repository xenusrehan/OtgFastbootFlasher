package com.example.otgfastbootflasher.core.device

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class DeviceProfileParserTest {
    private val base = """
        profile-format: 1
        id: example
        marketing-name: Example Phone
        fastboot-product: exprod
        verification: unverified
    """.trimIndent()

    @Test fun parsesMinimalUnverifiedProfileWithSafeDefaults() {
        val p = DeviceProfileParser.parse(base)
        assertFalse(p.isVerified)
        assertTrue(p.flashAllowlist.isEmpty())
        assertTrue(p.eraseAllowlist.isEmpty())
        assertFalse(p.allowUnlock)
        assertFalse(p.allowSlotChange)
        assertEquals(setOf("exprod"), p.fastbootProducts)
    }

    @Test fun parsesFullProfile() {
        val p = DeviceProfileParser.parse(
            base.replace("unverified", "verified") + """
            evidence: vendor docs v3, page 4; confirmed on a spare unit
            model: EX-1
            fastboot-variant: A, B
            flash-allowlist: boot, vendor_boot
            erase-allowlist: cache
            critical-partitions-permitted: modem
            allow-unlock: true
            allow-slot-change: true
            # a comment
            notes: hello
            """.trimIndent().let { "\n$it" },
        )
        assertTrue(p.isVerified)
        assertEquals(setOf("boot", "vendor_boot"), p.flashAllowlist)
        assertEquals(setOf("A", "B"), p.fastbootVariants)
        assertEquals(setOf("modem"), p.criticalPermitted)
        assertTrue(p.allowUnlock && p.allowSlotChange)
    }

    @Test fun verifiedProfileWithoutEvidenceIsRejected() {
        assertThrows(ProfileFormatException::class.java) { DeviceProfileParser.parse(base.replace("unverified", "verified")) }
    }

    @Test fun unknownKeysDuplicateKeysAndBadValuesAreRejected() {
        assertThrows(ProfileFormatException::class.java) { DeviceProfileParser.parse(base + "\nwhatever: 1") }
        assertThrows(ProfileFormatException::class.java) { DeviceProfileParser.parse(base + "\nid: other") }
        assertThrows(ProfileFormatException::class.java) { DeviceProfileParser.parse(base + "\nflash-allowlist: bo ot") }
        assertThrows(ProfileFormatException::class.java) { DeviceProfileParser.parse(base + "\nallow-unlock: yes") }
        assertThrows(ProfileFormatException::class.java) { DeviceProfileParser.parse(base.replace("profile-format: 1", "profile-format: 2")) }
        assertThrows(ProfileFormatException::class.java) { DeviceProfileParser.parse(base.replace("exprod", "ex prod")) }
        assertThrows(ProfileFormatException::class.java) { DeviceProfileParser.parse(base.replace("unverified", "probably")) }
    }

    @Test fun missingProductIsRejectedSoNothingCanMatchEverything() {
        assertThrows(ProfileFormatException::class.java) { DeviceProfileParser.parse(base.replace("fastboot-product: exprod", "fastboot-product:")) }
    }

    @Test fun productsAreKeptExactlyWithoutAliasingOrCaseFolding() {
        val p = DeviceProfileParser.parse(base.replace("exprod", "Avalon"))
        assertTrue("Avalon" in p.fastbootProducts)
        assertFalse("avalon" in p.fastbootProducts)
    }

    @Test fun partitionClassificationIgnoresSlotSuffix() {
        assertTrue(PartitionClasses.isCritical("xbl_a"))
        assertTrue(PartitionClasses.isCritical("userdata"))
        assertTrue(PartitionClasses.isCritical("modem_b"))
        assertFalse(PartitionClasses.isCritical("boot"))
        assertFalse(PartitionClasses.isCritical("vendor_boot_a"))
    }
}
