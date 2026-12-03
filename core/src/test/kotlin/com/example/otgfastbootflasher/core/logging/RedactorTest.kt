package com.example.otgfastbootflasher.core.logging

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RedactorTest {
    @Test fun knownSerialsAreMaskedToTheLastFourCharacters() {
        val r = Redactor(listOf("ABC123456789"))
        val out = r.redact("device ABC123456789 connected; again ABC123456789")
        assertFalse(out.contains("ABC123456789"))
        assertEquals("device …6789 connected; again …6789", out)
    }

    @Test fun serialLinesAreMaskedEvenWhenTheSerialIsUnknown() {
        val out = Redactor().redact("INFO serialno: XYZ987654321\nserial=QWERTY123456")
        assertFalse(out.contains("XYZ987654321") || out.contains("QWERTY123456"))
        assertTrue(out.contains("…4321") && out.contains("…3456"))
    }

    @Test fun imeiLikeNumbersAndMacAddressesAreMasked() {
        val out = Redactor().redact("imei 123456789012345 mac aa:bb:cc:dd:ee:ff")
        assertFalse(out.contains("123456789012345"))
        assertFalse(out.contains("aa:bb:cc:dd:ee:ff"))
        assertTrue(out.contains("IMEI(…2345)") && out.contains("xx:xx:xx:xx:xx:xx"))
    }

    @Test fun ordinaryTextIsUntouched() {
        assertEquals("Flashing boot: 4096 bytes in 3 chunks", Redactor().redact("Flashing boot: 4096 bytes in 3 chunks"))
    }

    @Test fun shortSerialsAreNotLeftIntact() {
        assertEquals("…abc", Redactor.mask("abc"))
        assertEquals("…6789", Redactor.mask("ABC123456789"))
    }

    @Test fun logKeepsOnlyRedactedTextAndRespectsCapacity() {
        val log = OperationLog(redactor = { Redactor(listOf("SECRET-SERIAL-1")) }, capacity = 3, clock = { 1L })
        repeat(5) { log.add("line $it SECRET-SERIAL-1") }
        val lines = log.snapshot()
        assertEquals(3, lines.size)
        assertEquals(listOf("line 2 …AL-1", "line 3 …AL-1", "line 4 …AL-1"), lines.map { it.text })
        assertTrue(lines.none { it.text.contains("SECRET-SERIAL-1") })
    }

    @Test fun listenersReceiveRedactedLinesOnly() {
        val log = OperationLog(redactor = { Redactor(listOf("ABCDEFGH")) })
        val seen = mutableListOf<String>()
        log.addListener { seen += it.text }
        log.add("serial ABCDEFGH")
        assertEquals(1, seen.size)
        assertFalse(seen[0].contains("ABCDEFGH"))
        log.clear()
        assertTrue(log.snapshot().isEmpty())
    }
}
