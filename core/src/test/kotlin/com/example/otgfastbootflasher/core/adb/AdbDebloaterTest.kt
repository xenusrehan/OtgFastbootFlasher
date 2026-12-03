package com.example.otgfastbootflasher.core.adb

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AdbDebloaterTest {

    @Test fun catalogReturnsHumanReadableNamesAndSafetyTiers() {
        val bloat = AdbDebloaterCatalog.lookup("com.heytap.market")
        assertEquals("HeyTap App Market", bloat.appName)
        assertEquals(DebloatSafety.RECOMMENDED, bloat.safety)

        val fb = AdbDebloaterCatalog.lookup("com.facebook.appmanager")
        assertEquals("Meta App Manager", fb.appName)
        assertEquals(DebloatSafety.RECOMMENDED, fb.safety)

        for (critical in listOf("android", "com.android.systemui", "com.oplus.launcher", "com.google.android.gms", "com.android.shell")) {
            val info = AdbDebloaterCatalog.lookup(critical)
            assertEquals("$critical must be UNSAFE", DebloatSafety.UNSAFE, info.safety)
            assertTrue(info.description.contains("DANGEROUS"))
        }
    }

    @Test fun unknownPackageGetsReadableFallbackNameAndUnknownTier() {
        val info = AdbDebloaterCatalog.lookup("com.example.my_custom_tool")
        assertEquals("My Custom Tool", info.appName)
        assertEquals(DebloatSafety.UNKNOWN, info.safety)
    }

    @Test fun packageNameValidatorRejectsShellInjection() {
        assertTrue(AdbDebloaterCatalog.isValidPackageName("com.heytap.market"))
        assertTrue(AdbDebloaterCatalog.isValidPackageName("android"))
        assertFalse(AdbDebloaterCatalog.isValidPackageName("com.foo;rm -rf /"))
        assertFalse(AdbDebloaterCatalog.isValidPackageName("com.foo && reboot"))
        assertFalse(AdbDebloaterCatalog.isValidPackageName(""))
        assertFalse(AdbDebloaterCatalog.isValidPackageName("a"))
    }

    @Test fun parsePackageListExtractsCleanNames() {
        val parsed = AdbDebloaterCatalog.parsePackageList(
            "package:com.heytap.market\r\npackage:com.android.systemui\nnot-a-package\npackage:bad;cmd\n",
        )
        assertEquals(setOf("com.heytap.market", "com.android.systemui"), parsed)
    }
}
