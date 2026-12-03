package com.example.otgfastbootflasher.core.testing

import java.io.File
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

object ZipBuilder {
    /** Writes a ZIP. STORED entries make byte-level corruption of file data easy to craft. */
    fun build(dir: File, name: String, entries: List<Pair<String, ByteArray>>, stored: Boolean = true): File {
        val f = File(dir, name)
        ZipOutputStream(f.outputStream()).use { z ->
            for ((n, data) in entries) {
                val e = ZipEntry(n)
                if (stored) {
                    e.method = ZipEntry.STORED
                    e.size = data.size.toLong()
                    e.compressedSize = data.size.toLong()
                    e.crc = CRC32().also { it.update(data) }.value
                }
                z.putNextEntry(e)
                z.write(data)
                z.closeEntry()
            }
        }
        return f
    }

    fun indexOf(haystack: ByteArray, needle: ByteArray): Int {
        outer@ for (i in 0..haystack.size - needle.size) {
            for (j in needle.indices) if (haystack[i + j] != needle[j]) continue@outer
            return i
        }
        return -1
    }

    /** Flips one bit inside the stored data of the first occurrence of [marker]. */
    fun corruptData(file: File, marker: ByteArray) {
        val b = file.readBytes()
        val i = indexOf(b, marker)
        require(i >= 0) { "marker not found" }
        b[i + marker.size / 2] = (b[i + marker.size / 2].toInt() xor 0x01).toByte()
        file.writeBytes(b)
    }

    fun truncate(file: File, bytesToCut: Int) {
        val b = file.readBytes()
        file.writeBytes(b.copyOf(b.size - bytesToCut))
    }

    /** Renames every occurrence of [from] to [to] (same length) in the raw ZIP bytes, e.g. to create duplicate entry names. */
    fun renameEverywhere(file: File, from: String, to: String) {
        require(from.length == to.length)
        val b = file.readBytes()
        val f = from.toByteArray(); val t = to.toByteArray()
        var i = 0
        while (true) {
            val at = indexOf(b.copyOfRange(i, b.size), f)
            if (at < 0) break
            System.arraycopy(t, 0, b, i + at, t.size)
            i += at + f.size
        }
        file.writeBytes(b)
    }
}
