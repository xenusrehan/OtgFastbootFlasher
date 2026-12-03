package com.example.otgfastbootflasher.core.adb

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AdbCommandParserTest {

    private fun valid(input: String): ParsedAdbCommand =
        (AdbCommandParser.parse(input) as AdbCommandParseResult.Valid).command

    @Test fun parsesReadOnlyShellLogcatAndRebootCommands() {
        val prop = valid("adb shell getprop ro.build.display.id")
        assertEquals("shell:getprop ro.build.display.id", prop.service)
        assertFalse(prop.isDestructive)

        val bare = valid("pm path com.oplus.camera")
        assertEquals("shell:pm path com.oplus.camera", bare.service)
        assertFalse(bare.isDestructive)

        val logDefault = valid("adb logcat")
        assertTrue(logDefault.service.contains("-d"))
        assertFalse(logDefault.isDestructive)

        val logCrash = valid("adb logcat -b crash -d")
        assertEquals("shell:logcat -b crash -d", logCrash.service)
        assertFalse(logCrash.isDestructive)

        val rb = valid("adb reboot bootloader")
        assertEquals("reboot:bootloader", rb.service)
        assertTrue(rb.expectsDisconnect)
        assertFalse(rb.isDestructive)
    }

    @Test fun flagsDestructiveShellCommands() {
        assertTrue(valid("adb shell pm uninstall -k --user 0 com.heytap.market").isDestructive)
        assertTrue(valid("adb shell rm -rf /sdcard/tmp").isDestructive)
        assertTrue(valid("adb shell settings put global adb_enabled 0").isDestructive)
    }

    @Test fun rejectsFileTransferAndBlankCommands() {
        assertTrue(AdbCommandParser.parse("adb push a.txt /sdcard/") is AdbCommandParseResult.Invalid)
        assertTrue(AdbCommandParser.parse("adb pull /sdcard/a.txt") is AdbCommandParseResult.Invalid)
        assertTrue(AdbCommandParser.parse("adb install app.apk") is AdbCommandParseResult.Invalid)
        assertTrue(AdbCommandParser.parse("   ") is AdbCommandParseResult.Invalid)
    }

    @Test fun stripsSingleBalancedOuterQuotesInShellCommandsOnly() {
        val dbl = valid("adb shell \"mount | grep -E 'product/lib64|my_company|my_preload'\"")
        assertEquals("shell:mount | grep -E 'product/lib64|my_company|my_preload'", dbl.service)

        val sgl = valid("adb shell 'getprop ro.build.display.id'")
        assertEquals("shell:getprop ro.build.display.id", sgl.service)

        // Multiple separate quoted tokens must NOT be merged/stripped
        val multi = valid("adb shell \"echo a\" \"echo b\"")
        assertEquals("shell:\"echo a\" \"echo b\"", multi.service)

        // Unquoted command with trailing quoted arg stays untouched
        val normal = valid("adb shell echo \"hello world\"")
        assertEquals("shell:echo \"hello world\"", normal.service)
    }
}
