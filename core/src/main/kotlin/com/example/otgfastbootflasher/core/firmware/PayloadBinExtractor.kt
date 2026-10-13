package com.example.otgfastbootflasher.core.firmware

import org.apache.commons.compress.compressors.bzip2.BZip2CompressorInputStream
import org.tukaani.xz.XZInputStream
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.io.InputStream
import java.io.RandomAccessFile
import java.security.MessageDigest
import java.util.zip.ZipFile

/**
 * Conservative extractor for Android OTA payload.bin files.
 *
 * Supports full-image payload operations REPLACE, REPLACE_BZ, REPLACE_XZ, ZERO and DISCARD.
 * Incremental operations that require source-device blocks, and unknown/new operations, are rejected before output
 * files are created. This class extracts images only; it does not decide which images are safe to flash.
 */
object PayloadBinExtractor {
    data class PartitionResult(val name: String, val image: File, val size: Long, val sha256: String)
    data class Result(val payloadVersion: Long, val blockSize: Int, val partitions: List<PartitionResult>, val warnings: List<String>)

    data class Limits(
        val maxManifestBytes: Long = 64L * 1024 * 1024,
        val maxPartitions: Int = 128,
        val maxOperationsPerPartition: Int = 200_000,
        val maxOutputBytes: Long = 128L shl 30,
    )

    fun extractFromZip(zipFile: File, outputDirectory: File, limits: Limits = Limits(), progress: (String, Long, Long) -> Unit = { _, _, _ -> }): Result {
        val payloadFile = File(outputDirectory.parentFile ?: outputDirectory, "payload-${System.nanoTime()}.bin")
        try {
            ZipFile(zipFile).use { zip ->
                val matches = zip.entries().asSequence().filter { !it.isDirectory && it.name.substringAfterLast('/') == "payload.bin" }.toList()
                if (matches.size != 1) throw PayloadException(if (matches.isEmpty()) "ZIP does not contain payload.bin" else "ZIP contains multiple payload.bin entries; refusing to guess")
                val entry = matches.single()
                if (entry.size <= 0) throw PayloadException("payload.bin has an invalid size")
                zip.getInputStream(entry).use { input -> payloadFile.outputStream().buffered().use { output ->
                    val buffer = ByteArray(256 * 1024)
                    var copied = 0L
                    while (true) {
                        val n = input.read(buffer)
                        if (n < 0) break
                        copied += n
                        if (copied > entry.size) throw PayloadException("payload.bin exceeds its declared ZIP size")
                        output.write(buffer, 0, n)
                        progress("Extracting payload.bin from ZIP", copied, entry.size)
                    }
                    if (copied != entry.size) throw PayloadException("payload.bin is truncated (${copied} of ${entry.size} bytes)")
                } }
            }
            return extract(payloadFile, outputDirectory, limits, progress)
        } finally {
            payloadFile.delete()
        }
    }

    fun extract(payloadFile: File, outputDirectory: File, limits: Limits = Limits(), progress: (String, Long, Long) -> Unit = { _, _, _ -> }): Result {
        if (!payloadFile.isFile || payloadFile.length() < 24) throw PayloadException("payload.bin is missing or too small")
        val parsed = parsePayload(payloadFile, limits)
        if (parsed.partitions.isEmpty()) throw PayloadException("Payload manifest has no partitions")
        if (parsed.partitions.size > limits.maxPartitions) throw PayloadException("Payload contains too many partitions (${parsed.partitions.size})")

        // Validate every operation before creating any partition image, so delta payloads fail without partial output.
        val duplicateNames = parsed.partitions.groupBy { it.name.lowercase() }.filterValues { it.size > 1 }.keys
        if (duplicateNames.isNotEmpty()) throw PayloadException("Payload contains duplicate partition names: ${duplicateNames.joinToString()}")
        var totalOutput = 0L
        parsed.partitions.forEach { p ->
            if (p.name.isBlank() || !PARTITION_NAME.matches(p.name)) throw PayloadException("Invalid partition name in payload manifest")
            if (p.size <= 0L) throw PayloadException("Partition ${p.name} has invalid new size ${p.size}")
            totalOutput = checkedAdd(totalOutput, p.size, "Total output size overflow")
            if (totalOutput > limits.maxOutputBytes) throw PayloadException("Payload output exceeds configured limit of ${limits.maxOutputBytes} bytes")
            if (p.operations.size > limits.maxOperationsPerPartition) throw PayloadException("Partition ${p.name} has too many operations")
            p.operations.forEach { op ->
                if (op.type !in SUPPORTED_TYPES) throw PayloadException("Partition ${p.name} uses unsupported/delta operation ${op.type}; this payload cannot be safely reconstructed without source images")
                if (op.type in DATA_TYPES && (op.dataOffset < 0 || op.dataLength <= 0)) throw PayloadException("Partition ${p.name} has invalid operation data range")
                val dstBytes = op.extents.fold(0L) { sum, extent -> checkedAdd(sum, checkedMultiply(extent.numBlocks, parsed.blockSize.toLong(), "Extent size overflow"), "Extent total overflow") }
                if (dstBytes <= 0 && op.type !in setOf(OP_ZERO, OP_DISCARD)) throw PayloadException("Partition ${p.name} contains an empty data operation")
                if (op.type in DATA_TYPES && op.extents.isEmpty()) throw PayloadException("Partition ${p.name} has a data operation without destination extents")
                if (op.dstLength > 0 && op.dstLength != dstBytes) throw PayloadException("Partition ${p.name} operation dst_length does not match its destination extents")
                if (dstBytes > p.size) throw PayloadException("Partition ${p.name} operation exceeds declared partition size")
                op.extents.forEach { extent ->
                    val end = checkedAdd(checkedMultiply(extent.startBlock, parsed.blockSize.toLong(), "Extent offset overflow"), checkedMultiply(extent.numBlocks, parsed.blockSize.toLong(), "Extent size overflow"), "Extent end overflow")
                    if (end > p.size) throw PayloadException("Partition ${p.name} has an extent outside its declared size")
                }
                if (op.type in DATA_TYPES && checkedAdd(op.dataOffset, op.dataLength, "Operation data range overflow") > parsed.dataLength) throw PayloadException("Partition ${p.name} operation points outside payload data")
            }
        }

        if (!outputDirectory.exists() && !outputDirectory.mkdirs()) throw PayloadException("Cannot create output directory")
        if (!outputDirectory.isDirectory) throw PayloadException("Output path is not a directory")
        val usable = outputDirectory.usableSpace
        val requiredWithMargin = checkedAdd(totalOutput, 256L * 1024 * 1024, "Required storage size overflow")
        if (usable < requiredWithMargin) throw PayloadException("Insufficient free storage: need approximately ${requiredWithMargin / (1 shl 20)} MiB, have ${usable / (1 shl 20)} MiB")
        val results = ArrayList<PartitionResult>()
        try {
            var completed = 0L
            parsed.partitions.forEach { partition ->
                val out = File(outputDirectory, "${partition.name}.img")
                if (out.exists() && !out.delete()) throw PayloadException("Cannot replace existing output ${out.name}")
                RandomAccessFile(out, "rw").use { target ->
                    target.setLength(partition.size) // unwritten ranges are zero-filled by the filesystem.
                    partition.operations.forEach operationLoop@{ op ->
                        if (op.type == OP_ZERO || op.type == OP_DISCARD) {
                            // setLength created zero-filled holes for the whole image.
                            return@operationLoop
                        }
                        verifyOperationDataHash(payloadFile, parsed.dataOffset + op.dataOffset, op)
                        val bounded = BoundedFileInputStream(payloadFile, parsed.dataOffset + op.dataOffset, op.dataLength)
                        val decoded = when (op.type) {
                            OP_REPLACE -> bounded
                            OP_REPLACE_BZ -> BZip2CompressorInputStream(BufferedInputStream(bounded), true)
                            OP_REPLACE_XZ -> XZInputStream(BufferedInputStream(bounded))
                            else -> throw PayloadException("Unsupported operation ${op.type}")
                        }
                        decoded.use { input -> writeOperation(input, target, op.extents, parsed.blockSize, partition.size) }
                        completed += op.dataLength
                        progress("Extracting ${partition.name}", completed, parsed.dataLength)
                    }
                }
                val digest = FileInputStream(out).use { Sha256.digest(it) { bytes -> progress("Hashing ${out.name}", bytes, out.length()) }.first }
                results += PartitionResult(partition.name, out, out.length(), digest)
            }
        } catch (e: Exception) {
            // Never leave apparently complete output files after a failed extraction.
            outputDirectory.listFiles()?.filter { it.isFile && it.name.endsWith(".img") }?.forEach { it.delete() }
            if (e is PayloadException) throw e
            throw PayloadException("Payload extraction failed: ${e.message ?: e.javaClass.simpleName}", e)
        }
        return Result(parsed.version, parsed.blockSize, results, listOf("Extracted partition images only. Device compatibility and flashing order still require separate validation."))
    }

    private fun writeOperation(input: InputStream, target: RandomAccessFile, extents: List<Extent>, blockSize: Int, partitionSize: Long) {
        val buffer = ByteArray(256 * 1024)
        var totalWritten = 0L
        var extentIndex = 0
        var extentRemaining = if (extents.isEmpty()) 0L else extents[0].numBlocks * blockSize.toLong()
        if (extents.isNotEmpty()) target.seek(extents[0].startBlock * blockSize.toLong())
        while (true) {
            val n = input.read(buffer)
            if (n < 0) break
            var offset = 0
            while (offset < n) {
                if (extentIndex >= extents.size) throw PayloadException("Decoded operation data is larger than its destination extents")
                val count = minOf((n - offset).toLong(), extentRemaining).toInt()
                if (count <= 0) throw PayloadException("Invalid destination extent")
                val currentPosition = target.filePointer
                if (currentPosition + count > partitionSize) throw PayloadException("Write exceeds partition image size")
                target.write(buffer, offset, count)
                offset += count
                totalWritten += count
                extentRemaining -= count
                if (extentRemaining == 0L && extentIndex + 1 < extents.size) {
                    extentIndex++
                    target.seek(extents[extentIndex].startBlock * blockSize.toLong())
                    extentRemaining = extents[extentIndex].numBlocks * blockSize.toLong()
                }
            }
        }
        val expected = extents.sumOf { checkedMultiply(it.numBlocks, blockSize.toLong(), "Extent size overflow") }
        if (totalWritten != expected) throw PayloadException("Decoded operation length $totalWritten does not match destination extents $expected")
    }

    private fun verifyOperationDataHash(file: File, absoluteOffset: Long, op: Operation) {
        if (op.dataSha256.isEmpty()) return
        if (op.dataSha256.size != 32) throw PayloadException("Operation data hash is not a SHA-256 digest")
        val digest = MessageDigest.getInstance("SHA-256")
        BoundedFileInputStream(file, absoluteOffset, op.dataLength).use { input ->
            val buffer = ByteArray(64 * 1024)
            while (true) { val n = input.read(buffer); if (n < 0) break; digest.update(buffer, 0, n) }
        }
        if (!digest.digest().contentEquals(op.dataSha256)) throw PayloadException("Operation data SHA-256 mismatch")
    }

    private data class ParsedPayload(val version: Long, val blockSize: Int, val dataOffset: Long, val dataLength: Long, val partitions: List<Partition>)
    private data class Partition(val name: String, val size: Long, val operations: List<Operation>)
    private data class Operation(val type: Int, val extents: List<Extent>, val dstLength: Long, val dataOffset: Long, val dataLength: Long, val dataSha256: ByteArray)
    private data class Extent(val startBlock: Long, val numBlocks: Long)

    private fun parsePayload(file: File, limits: Limits): ParsedPayload {
        RandomAccessFile(file, "r").use { raf ->
            val magic = ByteArray(4); raf.readFully(magic)
            if (!magic.contentEquals("CrAU".toByteArray(Charsets.US_ASCII))) throw PayloadException("Invalid payload magic; expected CrAU")
            val version = raf.readLong()
            val manifestSize = raf.readLong()
            if (version < 1 || version > 2) throw PayloadException("Unsupported payload version $version")
            if (manifestSize <= 0 || manifestSize > limits.maxManifestBytes) throw PayloadException("Manifest size is invalid or exceeds limit")
            val signatureSize = if (version >= 2) raf.readInt().toLong() and 0xffff_ffffL else 0L
            val headerSize = raf.filePointer
            val dataOffset = checkedAdd(checkedAdd(headerSize, manifestSize, "Payload offset overflow"), signatureSize, "Payload offset overflow")
            if (dataOffset > raf.length()) throw PayloadException("Payload metadata is truncated")
            val manifest = ByteArray(manifestSize.toInt())
            raf.readFully(manifest)
            val block = ProtoReader(manifest).readFields().firstOrNull { it.number == 3 && it.wire == 0 }?.varint?.toInt() ?: 4096
            if (block <= 0 || block > 1024 * 1024) throw PayloadException("Invalid payload block size $block")
            val partitions = ProtoReader(manifest).readFields().filter { it.number == 13 && it.wire == 2 }.map { parsePartition(it.bytes!!) }
            return ParsedPayload(version, block, dataOffset, raf.length() - dataOffset, partitions)
        }
    }

    private fun parsePartition(bytes: ByteArray): Partition {
        val fields = ProtoReader(bytes).readFields()

        val name = fields.firstOrNull {
            it.number == 1 && it.wire == 2
        }?.bytes?.toString(Charsets.UTF_8)
            ?: throw PayloadException("Partition manifest lacks a name")

        val infoBytes = fields.firstOrNull {
            it.number == 7 && it.wire == 2
        }?.bytes
            ?: throw PayloadException("Partition $name lacks new_partition_info")

        val size = ProtoReader(infoBytes).readFields()
            .firstOrNull { it.number == 1 && it.wire == 0 }
            ?.varint
            ?: throw PayloadException("Partition $name lacks new size")

        val ops = fields
            .filter { it.number == 8 && it.wire == 2 }
            .map { parseOperation(it.bytes!!) }

        return Partition(name, size, ops)
    }

    private fun parseOperation(bytes: ByteArray): Operation {
        val fields = ProtoReader(bytes).readFields()

        val type = fields.firstOrNull {
            it.number == 1 && it.wire == 0
        }?.varint?.toInt()
            ?: throw PayloadException("Install operation has no type")

        val extents = fields
            .filter { it.number == 6 && it.wire == 2 }
            .map { parseExtent(it.bytes!!) }

        val dstLength = fields.firstOrNull {
            it.number == 7 && it.wire == 0
        }?.varint ?: 0L

        val dataOffset = fields.firstOrNull {
            it.number == 2 && it.wire == 0
        }?.varint ?: 0L

        val dataLength = fields.firstOrNull {
            it.number == 3 && it.wire == 0
        }?.varint ?: 0L

        val hash = fields.firstOrNull {
            it.number == 8 && it.wire == 2
        }?.bytes ?: ByteArray(0)

        return Operation(type, extents, dstLength, dataOffset, dataLength, hash)
    }

    private fun parseExtent(bytes: ByteArray): Extent {
        val fields = ProtoReader(bytes).readFields()
        val start = fields.firstOrNull { it.number == 1 && it.wire == 0 }?.varint ?: throw PayloadException("Extent has no start_block")
        val count = fields.firstOrNull { it.number == 2 && it.wire == 0 }?.varint ?: throw PayloadException("Extent has no num_blocks")
        if (start < 0 || count <= 0) throw PayloadException("Invalid extent")
        return Extent(start, count)
    }

    private data class ProtoField(val number: Int, val wire: Int, val varint: Long = 0, val bytes: ByteArray? = null)
    private class ProtoReader(private val data: ByteArray) {
        private var pos = 0
        fun readFields(): List<ProtoField> {
            val out = ArrayList<ProtoField>()
            while (pos < data.size) {
                val tag = readVarint()
                val number = (tag ushr 3).toInt(); val wire = (tag and 7).toInt()
                if (number <= 0) throw PayloadException("Invalid protobuf field tag")
                when (wire) {
                    0 -> out += ProtoField(number, wire, readVarint())
                    1 -> { ensure(8); pos += 8; out += ProtoField(number, wire) }
                    2 -> { val len = readVarint(); if (len < 0 || len > data.size - pos) throw PayloadException("Invalid protobuf length"); val b = data.copyOfRange(pos, pos + len.toInt()); pos += len.toInt(); out += ProtoField(number, wire, bytes = b) }
                    5 -> { ensure(4); pos += 4; out += ProtoField(number, wire) }
                    else -> throw PayloadException("Unsupported protobuf wire type $wire")
                }
            }
            return out
        }
        private fun readVarint(): Long {
            var result = 0L; var shift = 0
            while (shift < 64) {
                if (pos >= data.size) throw EOFException("Truncated protobuf varint")
                val b = data[pos++].toInt() and 0xff
                result = result or ((b and 0x7f).toLong() shl shift)
                if (b and 0x80 == 0) return result
                shift += 7
            }
            throw PayloadException("Invalid protobuf varint")
        }
        private fun ensure(count: Int) { if (count > data.size - pos) throw PayloadException("Truncated protobuf field") }
    }

    private class BoundedFileInputStream(file: File, start: Long, length: Long) : InputStream() {
        private val raf = RandomAccessFile(file, "r")
        private var remaining = length
        init { if (start < 0 || length < 0 || start + length < start || start + length > file.length()) { raf.close(); throw PayloadException("Payload data range is invalid") }; raf.seek(start) }
        override fun read(): Int { if (remaining <= 0) return -1; val value = raf.read(); if (value >= 0) remaining--; return value }
        override fun read(b: ByteArray, off: Int, len: Int): Int { if (remaining <= 0) return -1; val n = raf.read(b, off, minOf(len.toLong(), remaining).toInt()); if (n > 0) remaining -= n; return n }
        override fun close() = raf.close()
    }

    class PayloadException(message: String, cause: Throwable? = null) : IOException(message, cause)

    private fun checkedAdd(a: Long, b: Long, message: String): Long { if (a < 0 || b < 0 || a > Long.MAX_VALUE - b) throw PayloadException(message); return a + b }
    private fun checkedMultiply(a: Long, b: Long, message: String): Long { if (a < 0 || b < 0 || (a != 0L && b > Long.MAX_VALUE / a)) throw PayloadException(message); return a * b }

    private val PARTITION_NAME = Regex("^[A-Za-z0-9_.-]{1,64}$")
    private const val OP_REPLACE = 0
    private const val OP_REPLACE_BZ = 1
    private const val OP_ZERO = 6
    private const val OP_DISCARD = 7
    private const val OP_REPLACE_XZ = 8
    private val DATA_TYPES = setOf(OP_REPLACE, OP_REPLACE_BZ, OP_REPLACE_XZ)
    private val SUPPORTED_TYPES = DATA_TYPES + setOf(OP_ZERO, OP_DISCARD)
}
