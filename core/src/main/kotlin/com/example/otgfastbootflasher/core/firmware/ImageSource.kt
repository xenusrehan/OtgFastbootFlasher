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
