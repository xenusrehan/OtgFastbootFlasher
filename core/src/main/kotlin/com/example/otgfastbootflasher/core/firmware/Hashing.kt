package com.example.otgfastbootflasher.core.firmware

import java.io.InputStream
import java.security.MessageDigest

object Hex {
    private val DIGITS = "0123456789abcdef".toCharArray()

    fun encode(bytes: ByteArray): String {
        val out = CharArray(bytes.size * 2)
        for (i in bytes.indices) {
            val v = bytes[i].toInt() and 0xFF
            out[i * 2] = DIGITS[v ushr 4]
            out[i * 2 + 1] = DIGITS[v and 0x0F]
        }
        return String(out)
    }

    fun isSha256(s: String): Boolean = s.length == 64 && s.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }
}

object Sha256 {
    /** Streams [input] to the end and returns the lower-case hex digest plus the number of bytes read. Does not close [input]. */
    fun digest(input: InputStream, onProgress: ((Long) -> Unit)? = null): Pair<String, Long> {
        val md = MessageDigest.getInstance("SHA-256")
        val buf = ByteArray(64 * 1024)
        var total = 0L
        while (true) {
            val n = input.read(buf)
            if (n < 0) break
            md.update(buf, 0, n)
            total += n
            onProgress?.invoke(total)
        }
        return Hex.encode(md.digest()) to total
    }

    fun hex(bytes: ByteArray): String = Hex.encode(MessageDigest.getInstance("SHA-256").digest(bytes))
}

/** What a comparison against a user-supplied reference checksum established. */
enum class ChecksumState { NOT_PROVIDED, MATCHED, MISMATCH }

/**
 * A SHA-256 the user obtained *independently of the download* (e.g. the vendor's website).
 * A match shows the file is the one the reference describes; it says nothing about authenticity unless the
 * reference itself came from a source you trust.
 */
class ChecksumReference private constructor(val sha256: String) {
    fun compare(actualSha256: String): ChecksumState =
        if (sha256.equals(actualSha256, ignoreCase = true)) ChecksumState.MATCHED else ChecksumState.MISMATCH

    companion object {
        /** Accepts a bare digest or `sha256sum` output (`<digest>  <filename>`). Returns null if no valid digest is found. */
        fun parse(input: String): ChecksumReference? {
            val token = input.trim().split(Regex("\\s+")).firstOrNull().orEmpty().removePrefix("sha256:")
            return if (Hex.isSha256(token)) ChecksumReference(token.lowercase()) else null
        }
    }
}

/** Bounded reads that work on every supported Android version (InputStream.readNBytes needs Android 13+). */
object BoundedIo {
    /** Reads at most [max] bytes (fewer if the stream ends first). Does not close [input]. */
    fun readAtMost(input: java.io.InputStream, max: Int): ByteArray {
        require(max >= 0) { "max must not be negative" }
        val out = java.io.ByteArrayOutputStream(minOf(max, 8192))
        val buf = ByteArray(minOf(max, 8192).coerceAtLeast(1))
        var remaining = max
        while (remaining > 0) {
            val n = input.read(buf, 0, minOf(buf.size, remaining))
            if (n < 0) break
            out.write(buf, 0, n)
            remaining -= n
        }
        return out.toByteArray()
    }
}
