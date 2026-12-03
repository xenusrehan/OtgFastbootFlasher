package com.example.otgfastbootflasher.core.fastboot

/** One response packet from a Fastboot device (protocol: https://android.googlesource.com/platform/system/core/+/refs/heads/main/fastboot/README.md). */
sealed class FastbootResponse {
    /** Informational text; more packets follow. */
    data class Info(val message: String) : FastbootResponse()

    /** Command succeeded. [message] is the value for getvar. */
    data class Okay(val message: String) : FastbootResponse()

    /** Command failed. */
    data class Fail(val message: String) : FastbootResponse()

    /** Device is ready to receive [length] bytes (answer to `download:`). */
    data class Data(val length: Long) : FastbootResponse()
}

/** The device sent something that is not valid Fastboot. */
class FastbootProtocolException(message: String) : Exception(message)

object FastbootResponseParser {
    /**
     * A response packet is at most 256 bytes: a 4-byte prefix plus up to 252 bytes of text. The original protocol limit
     * was 64 bytes, but AOSP raised it to 256 (`FB_RESPONSE_SZ`, "Increases fastbootd response message size", and
     * `fastboot/README.md`) because userspace fastbootd answers things like `system-fingerprint` with ~100 bytes. A
     * 64-byte limit here made the app reject ordinary FastbootD replies.
     */
    const val MAX_RESPONSE_BYTES = 256

    fun parse(buffer: ByteArray, length: Int): FastbootResponse {
        if (length < 4) throw FastbootProtocolException("Response too short ($length bytes)")
        if (length > MAX_RESPONSE_BYTES) {
            // Show what arrived so the next bug report is diagnosable (printable ASCII only, first 48 bytes).
            val preview = (0 until minOf(length, buffer.size, 48))
                .map { buffer[it].toInt() and 0xFF }
                .joinToString("") { if (it in 0x20..0x7E) it.toChar().toString() else "." }
            throw FastbootProtocolException("Response too long ($length bytes, limit $MAX_RESPONSE_BYTES): \"$preview\"")
        }
        if (length > buffer.size) throw FastbootProtocolException("Declared length exceeds buffer")
        val prefix = String(buffer, 0, 4, Charsets.US_ASCII)
        val text = String(buffer, 4, length - 4, Charsets.UTF_8).trimEnd('\u0000')
        return when (prefix) {
            "INFO" -> FastbootResponse.Info(text)
            "OKAY" -> FastbootResponse.Okay(text)
            "FAIL" -> FastbootResponse.Fail(text)
            "DATA" -> {
                // Exactly 8 hex digits. Trailing NUL/space/newline padding is tolerated because some bootloaders pad
                // the packet; anything else (wrong digit count, non-hex, leading junk) is still rejected.
                val digits = text.trimEnd(' ', '\n', '\r')
                if (digits.length != 8 || !digits.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }) {
                    // The raw bytes make the next bug report diagnosable instead of "malformed".
                    val raw = (0 until minOf(length, 32)).joinToString(" ") { "%02x".format(buffer[it].toInt() and 0xFF) }
                    throw FastbootProtocolException("Malformed DATA response ($length bytes: $raw)")
                }
                FastbootResponse.Data(digits.toLong(16))
            }
            else -> throw FastbootProtocolException("Unknown response prefix")
        }
    }
}
