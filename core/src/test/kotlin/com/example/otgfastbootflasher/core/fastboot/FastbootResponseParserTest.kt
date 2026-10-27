package com.example.otgfastbootflasher.core.fastboot

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class FastbootResponseParserTest {
    private fun parse(s: String) = s.toByteArray().let { FastbootResponseParser.parse(it, it.size) }

    @Test fun parsesOkayWithAndWithoutPayload() {
        assertEquals(FastbootResponse.Okay(""), parse("OKAY"))
        assertEquals(FastbootResponse.Okay("avalon"), parse("OKAYavalon"))
    }

    @Test fun parsesInfoAndFail() {
        assertEquals(FastbootResponse.Info("erasing"), parse("INFOerasing"))
        assertEquals(FastbootResponse.Fail("unknown command"), parse("FAILunknown command"))
    }

    @Test fun parsesDataLengthAsHex() {
        assertEquals(FastbootResponse.Data(0x1000), parse("DATA00001000"))
        assertEquals(FastbootResponse.Data(0xFFFFFFFFL), parse("DATAffffffff"))
    }

    @Test fun dataWithTrailingPaddingIsAccepted() {
        val padded = "DATA06400000".toByteArray(Charsets.US_ASCII) + ByteArray(4)
        assertEquals(FastbootResponse.Data(0x06400000), FastbootResponseParser.parse(padded, padded.size))
        val spaced = "DATA00001000  ".toByteArray(Charsets.US_ASCII)
        assertEquals(FastbootResponse.Data(0x1000), FastbootResponseParser.parse(spaced, spaced.size))
    }

    @Test fun malformedDataErrorShowsTheRawBytes() {
        val bytes = "DATA123".toByteArray(Charsets.US_ASCII)
        val e = assertThrows(FastbootProtocolException::class.java) { FastbootResponseParser.parse(bytes, bytes.size) }
        assertTrue(e.message!!, e.message!!.contains("44 41 54 41 31 32 33"))
    }

    @Test fun rejectsMalformedData() {
        assertThrows(FastbootProtocolException::class.java) { parse("DATA123") }
        assertThrows(FastbootProtocolException::class.java) { parse("DATAzzzzzzzz") }
        assertThrows(FastbootProtocolException::class.java) { parse("DATA000010000") }
    }

    @Test fun rejectsUnknownPrefixAndShortOrLongPackets() {
        assertThrows(FastbootProtocolException::class.java) { parse("WHAT") }
        assertThrows(FastbootProtocolException::class.java) { parse("OK") }
        assertThrows(FastbootProtocolException::class.java) { parse("") }
        assertThrows(FastbootProtocolException::class.java) { parse("OKAY" + "x".repeat(61)) }
    }

    @Test fun acceptsMaximumLengthResponse() {
        assertEquals(60, (parse("OKAY" + "x".repeat(60)) as FastbootResponse.Okay).message.length)
    }

    @Test fun stripsTrailingNulBytes() {
        val raw = "OKAYvalue".toByteArray() + byteArrayOf(0, 0)
        assertEquals(FastbootResponse.Okay("value"), FastbootResponseParser.parse(raw, raw.size))
    }

    @Test fun lengthLargerThanBufferIsRejected() {
        assertThrows(FastbootProtocolException::class.java) { FastbootResponseParser.parse(ByteArray(4), 10) }
    }
}
