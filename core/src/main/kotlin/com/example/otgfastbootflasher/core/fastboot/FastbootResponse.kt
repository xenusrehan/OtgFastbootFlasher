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
    /** Fastboot responses are at most 64 bytes: a 4-byte prefix plus up to 60 bytes of text. */
    const val MAX_RESPONSE_BYTES = 64

    fun parse(buffer: ByteArray, length: Int): FastbootResponse {
        if (length < 4) throw FastbootProtocolException("Response too short ($length bytes)")
        if (length > MAX_RESPONSE_BYTES) throw FastbootProtocolException("Response too long ($length bytes)")
        if (length > buffer.size) throw FastbootProtocolException("Declared length exceeds buffer")
        val prefix = String(buffer, 0, 4, Charsets.US_ASCII)
        val text = String(buffer, 4, length - 4, Charsets.UTF_8).trimEnd('\u0000')
        return when (prefix) {
            "INFO" -> FastbootResponse.Info(text)
            "OKAY" -> FastbootResponse.Okay(text)
            "FAIL" -> FastbootResponse.Fail(text)
            "DATA" -> {
                if (length != 12 || !text.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }) {
                    throw FastbootProtocolException("Malformed DATA response")
                }
                FastbootResponse.Data(text.toLong(16))
            }
            else -> throw FastbootProtocolException("Unknown response prefix")
        }
    }
}
