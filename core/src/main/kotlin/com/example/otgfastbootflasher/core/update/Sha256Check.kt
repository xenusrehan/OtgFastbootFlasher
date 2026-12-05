package com.example.otgfastbootflasher.core.update

import java.io.File
import java.security.MessageDigest

/**
 * Checks a downloaded update file against the SHA-256 published in the release notes.
 *
 * The hash is published in the same release as the APK, so this catches a corrupted or truncated file, not someone who
 * can edit the release. Android's same-signing-key check on install is the protection against a tampered update.
 */
object Sha256Check {
    enum class Result {
        /** The file's SHA-256 equals the published one. */
        VERIFIED,

        /** A hash was published and the file does not match it. */
        MISMATCH,

        /** The release notes carried no (or a blank) hash, so nothing could be checked. */
        NO_HASH_PUBLISHED,
    }

    fun hexOf(file: File): String {
        val md = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buf = ByteArray(64 * 1024)
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                md.update(buf, 0, n)
            }
        }
        return md.digest().joinToString("") { "%02x".format(it) }
    }

    fun check(file: File, expectedHex: String?): Result {
        val expected = expectedHex?.trim().orEmpty()
        if (expected.isEmpty()) return Result.NO_HASH_PUBLISHED
        return if (hexOf(file).equals(expected, ignoreCase = true)) Result.VERIFIED else Result.MISMATCH
    }
}
