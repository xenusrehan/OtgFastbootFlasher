package com.example.otgfastbootflasher.core.firmware

import java.io.ByteArrayInputStream
import java.io.InputStream

class VbmetaFormatException(message: String) : Exception(message)

/**
 * Patches Android Verified Boot 2.0 (`AVB0`) `vbmeta` image headers in memory to implement
 * `fastboot --disable-verity` and `fastboot --disable-verification`.
 *
 * Matches AOSP `libavb` (`AvbVBMetaImageHeader`, 256 bytes):
 * - Bytes `0..3`: magic `"AVB0"` (`0x41 0x56 0x42 0x30`)
 * - Bytes `120..123` (`0x78..0x7B`): big-endian `uint32` flags
 *   - Bit 0 (`0x01`): `AVB_VBMETA_IMAGE_FLAGS_HASHTREE_DISABLED` (`--disable-verity`)
 *   - Bit 1 (`0x02`): `AVB_VBMETA_IMAGE_FLAGS_VERIFICATION_DISABLED` (`--disable-verification`)
 *
 * Never mutates the original file on disk; always returns a fresh in-memory copy.
 */
object VbmetaPatcher {
    const val AVB_HEADER_SIZE = 256
    const val FLAGS_OFFSET = 120
    const val FLAG_HASHTREE_DISABLED = 0x01
    const val FLAG_VERIFICATION_DISABLED = 0x02

    /** Safety cap (16 MiB): real vbmeta images are 4 KiB to 8 MiB. */
    const val MAX_VBMETA_BYTES = 16L * 1024 * 1024

    private val AVB_MAGIC = byteArrayOf(0x41, 0x56, 0x42, 0x30) // "AVB0"

    /** True for `vbmeta`, `vbmeta_a`, `vbmeta_b`, `vbmeta_system`, `vbmeta_vendor`, etc. */
    fun isVbmetaPartition(partition: String): Boolean =
        partition.trim().lowercase().startsWith("vbmeta")

    /** Formats active AVB flags for UI/logs, e.g. `"--disable-verity --disable-verification"`. */
    fun formatFlags(disableVerity: Boolean, disableVerification: Boolean): String =
        listOfNotNull(
            if (disableVerity) "--disable-verity" else null,
            if (disableVerification) "--disable-verification" else null,
        ).joinToString(" ")

    /**
     * Returns a patched copy of [raw] with the requested AVB2 header flags OR-ed in.
     * Throws [VbmetaFormatException] if [raw] is smaller than 256 bytes or does not start with `"AVB0"`.
     */
    fun patchBytes(
        raw: ByteArray,
        disableVerity: Boolean,
        disableVerification: Boolean,
    ): ByteArray {
        if (!disableVerity && !disableVerification) return raw
        if (raw.size < AVB_HEADER_SIZE) {
            throw VbmetaFormatException("Image is too small (${raw.size} bytes) to be an AVB2 vbmeta image (minimum $AVB_HEADER_SIZE bytes).")
        }
        for (i in AVB_MAGIC.indices) {
            if (raw[i] != AVB_MAGIC[i]) {
                throw VbmetaFormatException("Image does not have an AVB0 vbmeta header — refusing to patch --disable-verity / --disable-verification.")
            }
        }
        val out = raw.copyOf()
        val currentFlags = ((out[FLAGS_OFFSET].toInt() and 0xFF) shl 24) or
            ((out[FLAGS_OFFSET + 1].toInt() and 0xFF) shl 16) or
            ((out[FLAGS_OFFSET + 2].toInt() and 0xFF) shl 8) or
            (out[FLAGS_OFFSET + 3].toInt() and 0xFF)
        var newFlags = currentFlags
        if (disableVerity) newFlags = newFlags or FLAG_HASHTREE_DISABLED
        if (disableVerification) newFlags = newFlags or FLAG_VERIFICATION_DISABLED
        out[FLAGS_OFFSET] = ((newFlags ushr 24) and 0xFF).toByte()
        out[FLAGS_OFFSET + 1] = ((newFlags ushr 16) and 0xFF).toByte()
        out[FLAGS_OFFSET + 2] = ((newFlags ushr 8) and 0xFF).toByte()
        out[FLAGS_OFFSET + 3] = (newFlags and 0xFF).toByte()
        return out
    }

    /**
     * Reads [source], verifies [partition] is a `vbmeta*` partition and the header is valid `AVB0`,
     * and returns an in-memory [ImageSource] with the requested AVB flags set.
     */
    fun patchSource(
        partition: String,
        source: ImageSource,
        disableVerity: Boolean,
        disableVerification: Boolean,
    ): ImageSource {
        if (!disableVerity && !disableVerification) return source
        if (!isVbmetaPartition(partition)) {
            throw VbmetaFormatException("AVB flags (--disable-verity / --disable-verification) only apply to vbmeta* partitions, not '$partition'.")
        }
        if (source.size < AVB_HEADER_SIZE || source.size > MAX_VBMETA_BYTES) {
            throw VbmetaFormatException(
                "Image '${source.name}' (${source.size} bytes) is outside the valid vbmeta size range ($AVB_HEADER_SIZE..$MAX_VBMETA_BYTES bytes).",
            )
        }
        val raw = source.open().use { it.readBytes() }
        val patched = patchBytes(raw, disableVerity, disableVerification)
        return object : ImageSource {
            override val name: String = source.name
            override val size: Long = patched.size.toLong()
            override fun open(): InputStream = ByteArrayInputStream(patched)
        }
    }
}
