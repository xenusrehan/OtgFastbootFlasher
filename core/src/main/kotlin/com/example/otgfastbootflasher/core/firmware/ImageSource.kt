package com.example.otgfastbootflasher.core.firmware

import java.io.File
import java.io.FileInputStream
import java.io.FilterInputStream
import java.io.InputStream
import java.util.zip.ZipFile

/** A readable image. Streams only; never loads the whole image into memory. */
interface ImageSource {
    val name: String
    val size: Long

    /** Opens a fresh stream positioned at the start. The caller closes it. */
    fun open(): InputStream
}

class FileImageSource(private val file: File, override val name: String = file.name) : ImageSource {
    override val size: Long get() = file.length()
    override fun open(): InputStream = FileInputStream(file)
}

/** An entry of a ZIP file, streamed on demand (no extraction to disk). */
class ZipEntryImageSource(private val zip: File, private val entryName: String, override val size: Long) : ImageSource {
    override val name: String get() = entryName.substringAfterLast('/')

    override fun open(): InputStream {
        val zf = ZipFile(zip)
        val entry = zf.getEntry(entryName)
        if (entry == null) {
            zf.close()
            throw java.io.FileNotFoundException("Entry vanished from archive")
        }
        val inner = zf.getInputStream(entry)
        return object : FilterInputStream(inner) {
            override fun close() {
                try { super.close() } finally { zf.close() }
            }
        }
    }
}

/**
 * On-demand image source backed by an Android OTA `payload.bin` file.
 *
 * At most ONE partition image is extracted into [stagingDirectory] at any time. Before extracting [partitionName], any
 * previously staged `.img` file for another partition in [stagingDirectory] is deleted. Consecutive reads of the same
 * partition (pre-flash SHA-256 verification, sparse planning, and USB transfer) reuse the staged file, and
 * [evictStaged] removes it immediately after the step completes.
 */
class PayloadPartitionImageSource(
    private val payloadFile: File,
    val partitionName: String,
    override val size: Long,
    private val stagingDirectory: File,
    private val expectedSha256: String? = null,
    override val name: String = "$partitionName.img",
) : ImageSource {
    @Synchronized
    override fun open(): InputStream {
        if (!stagingDirectory.exists() && !stagingDirectory.mkdirs()) {
            throw java.io.IOException("Cannot create payload staging directory")
        }
        val target = File(stagingDirectory, "$partitionName.img")
        stagingDirectory.listFiles()?.forEach { existing ->
            if (existing.isFile && existing.name.endsWith(".img") && existing.name != target.name) {
                existing.delete()
            }
        }
        if (!target.isFile || target.length() != size) {
            val extracted = PayloadBinExtractor.extractPartition(payloadFile, partitionName, target)
            if (expectedSha256 != null && !extracted.sha256.equals(expectedSha256, ignoreCase = true)) {
                target.delete()
                throw java.io.IOException("Extracted partition $partitionName SHA-256 differs from payload manifest")
            }
        }
        return FileInputStream(target)
    }

    /** Deletes the staged `.img` file for this partition once the flash step finishes. */
    @Synchronized
    fun evictStaged() {
        val target = File(stagingDirectory, "$partitionName.img")
        if (target.exists()) target.delete()
    }
}
