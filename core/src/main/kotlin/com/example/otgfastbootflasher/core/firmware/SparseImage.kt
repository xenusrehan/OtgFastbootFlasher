package com.example.otgfastbootflasher.core.firmware

import java.io.IOException
import java.io.InputStream

/**
 * Android sparse-image support, used only to send an image that is larger than the phone's `max-download-size`
 * as several smaller downloads (what the standard `fastboot` tool does).
 *
 * The planner never loads image data into memory: it produces a [SparsePlan], a list of pieces, each described as
 * small generated headers plus byte ranges that are copied from the source stream in order. Every piece is a valid
 * sparse file that declares the whole partition size, begins with a DONT_CARE chunk that skips to where its data goes
 * and ends with a DONT_CARE chunk, so pieces can be flashed one after another to the same partition.
 *
 * Nothing here talks to a device and nothing here is a safety decision: the policy and the engine decide whether a
 * chunked transfer is allowed at all.
 */
class SparseFormatException(message: String) : Exception(message)

object AndroidSparse {
    const val MAGIC = 0xED26FF3A.toInt()
    const val FILE_HEADER_SIZE = 28
    const val CHUNK_HEADER_SIZE = 12
    const val BLOCK_SIZE = 4096

    const val CHUNK_RAW = 0xCAC1
    const val CHUNK_FILL = 0xCAC2
    const val CHUNK_DONT_CARE = 0xCAC3
    const val CHUNK_CRC32 = 0xCAC4

    /** Upper bounds that keep a hostile or damaged file from causing huge plans. */
    const val MAX_PIECES = 1024
    const val MAX_INPUT_CHUNKS = 2_000_000L
    private const val MIN_PIECE_BYTES = 1L shl 20

    fun looksSparse(first4: ByteArray): Boolean =
        first4.size >= 4 && le32(first4, 0) == MAGIC

    /**
     * Reads the first 28 bytes of [input] and returns the uncompressed raw byte size if it is an Android sparse v1
     * image, or null if the stream is not sparse (or too short).
     */
    fun sparseRawSize(input: InputStream): Long? {
        val hdr = ByteArray(FILE_HEADER_SIZE)
        if (!readFully(input, hdr, FILE_HEADER_SIZE)) return null
        if (le32(hdr, 0) != MAGIC) return null
        if (le16(hdr, 4) != 1) return null
        val blkSz = le32(hdr, 12).toLong() and 0xFFFF_FFFFL
        val totalBlks = le32(hdr, 16).toLong() and 0xFFFF_FFFFL
        if (blkSz < 512 || totalBlks <= 0) return null
        return blkSz * totalBlks
    }

    /**
     * Plans how to send [source] in pieces of at most [maxPieceBytes] each.
     * A raw image must be a multiple of the 4096-byte block size; a sparse image is parsed and re-split.
     * Throws [IOException] if the source cannot be read and [SparseFormatException] if it cannot be split safely.
     */
    fun plan(source: ImageSource, maxPieceBytes: Long): SparsePlan {
        if (maxPieceBytes < MIN_PIECE_BYTES) {
            throw SparseFormatException("The device's download limit ($maxPieceBytes bytes) is too small to split an image")
        }
        val sparse = source.open().use { input ->
            val head = ByteArray(4)
            readFully(input, head, 4) && looksSparse(head)
        }
        return if (sparse) planSparse(source.open(), maxPieceBytes) else planRaw(source.size, maxPieceBytes)
    }

    // -------------------------------------------------------------------------------- raw input

    private fun planRaw(size: Long, max: Long): SparsePlan {
        if (size <= 0 || size % BLOCK_SIZE != 0L) {
            throw SparseFormatException("A raw image must be a multiple of $BLOCK_SIZE bytes to be sent in pieces (this one is $size bytes)")
        }
        val blocks = size / BLOCK_SIZE
        if (blocks > 0xFFFF_FFFFL) throw SparseFormatException("Image is too large for the sparse format")
        val b = Builder(BLOCK_SIZE, blocks, max)
        b.raw(blocks)
        return b.finish()
    }

    // -------------------------------------------------------------------------------- sparse input

    private fun planSparse(input: InputStream, max: Long): SparsePlan = input.use {
        val hdr = ByteArray(FILE_HEADER_SIZE)
        if (!readFully(input, hdr, FILE_HEADER_SIZE)) throw SparseFormatException("Sparse image header is truncated")
        if (le32(hdr, 0) != MAGIC) throw SparseFormatException("Not a sparse image")
        val major = le16(hdr, 4)
        val fileHdrSz = le16(hdr, 8)
        val chunkHdrSz = le16(hdr, 10)
        val blkSz = le32(hdr, 12).toLong() and 0xFFFF_FFFFL
        val totalBlks = le32(hdr, 16).toLong() and 0xFFFF_FFFFL
        val totalChunks = le32(hdr, 20).toLong() and 0xFFFF_FFFFL
        if (major != 1) throw SparseFormatException("Unsupported sparse format version $major")
        if (fileHdrSz < FILE_HEADER_SIZE || fileHdrSz > 256) throw SparseFormatException("Unexpected sparse file header size $fileHdrSz")
        if (chunkHdrSz < CHUNK_HEADER_SIZE || chunkHdrSz > 256) throw SparseFormatException("Unexpected sparse chunk header size $chunkHdrSz")
        if (blkSz < 512 || blkSz % 4 != 0L || blkSz > (1L shl 20)) throw SparseFormatException("Unsupported sparse block size $blkSz")
        if (totalBlks <= 0) throw SparseFormatException("Sparse image declares no blocks")
        if (totalChunks <= 0 || totalChunks > MAX_INPUT_CHUNKS) throw SparseFormatException("Sparse image declares an unreasonable number of chunks ($totalChunks)")
        skipFully(input, (fileHdrSz - FILE_HEADER_SIZE).toLong())

        val b = Builder(blkSz.toInt(), totalBlocks = totalBlks, max = max)
        b.skip(fileHdrSz.toLong())
        var blocksSeen = 0L
        val ch = ByteArray(CHUNK_HEADER_SIZE)
        for (i in 0 until totalChunks) {
            if (!readFully(input, ch, CHUNK_HEADER_SIZE)) throw SparseFormatException("Sparse image ends inside chunk header ${i + 1}")
            skipFully(input, (chunkHdrSz - CHUNK_HEADER_SIZE).toLong())
            val type = le16(ch, 0)
            val chunkBlocks = le32(ch, 4).toLong() and 0xFFFF_FFFFL
            val totalSz = le32(ch, 8).toLong() and 0xFFFF_FFFFL
            val payload = totalSz - chunkHdrSz
            b.skip(chunkHdrSz.toLong())
            when (type) {
                CHUNK_RAW -> {
                    if (payload != chunkBlocks * blkSz) throw SparseFormatException("Chunk ${i + 1}: RAW size does not match its block count")
                    if (chunkBlocks > 0) b.raw(chunkBlocks)
                    skipFully(input, payload)
                }
                CHUNK_FILL -> {
                    if (payload != 4L) throw SparseFormatException("Chunk ${i + 1}: FILL payload must be 4 bytes")
                    val fill = ByteArray(4)
                    if (!readFully(input, fill, 4)) throw SparseFormatException("Sparse image ends inside a FILL chunk")
                    b.skip(4)
                    if (chunkBlocks > 0) b.fill(chunkBlocks, fill)
                }
                CHUNK_DONT_CARE -> {
                    if (payload != 0L) throw SparseFormatException("Chunk ${i + 1}: DONT_CARE must have no payload")
                    b.dontCare(chunkBlocks)
                }
                CHUNK_CRC32 -> {
                    if (payload != 4L) throw SparseFormatException("Chunk ${i + 1}: CRC32 payload must be 4 bytes")
                    skipFully(input, 4)
                    b.skip(4)
                }
                else -> throw SparseFormatException("Chunk ${i + 1}: unknown chunk type 0x${type.toString(16)}")
            }
            if (type != CHUNK_CRC32) blocksSeen += chunkBlocks
            if (blocksSeen > totalBlks) throw SparseFormatException("Chunks cover more blocks than the header declares")
        }
        if (blocksSeen != totalBlks) throw SparseFormatException("Chunks cover $blocksSeen blocks but the header declares $totalBlks")
        if (input.read() != -1) throw SparseFormatException("Unexpected data after the last sparse chunk")
        b.finish()
    }

    // -------------------------------------------------------------------------------- piece builder

    private class Builder(val blk: Int, val totalBlocks: Long, val max: Long) {
        private val pieces = ArrayList<SparsePiece>()
        private var segs = ArrayList<Segment>()
        private var size = FILE_HEADER_SIZE.toLong()
        private var chunks = 0L
        private var cursor = 0L      // block position reached inside the current piece
        private var pos = 0L         // block position of the next input item
        private var pendingSkip = 0L // source bytes to discard before the next copied data
        private var hasData = false

        /** Reserve: the trailing DONT_CARE chunk that may be added when the piece is closed. */
        private val reserve = CHUNK_HEADER_SIZE.toLong()

        fun skip(n: Long) { pendingSkip += n }

        fun dontCare(blocks: Long) { pos += blocks }

        fun fill(blocks: Long, value: ByteArray) {
            val need = gapCost() + CHUNK_HEADER_SIZE + 4
            if (hasData && size + need + reserve > max) closePiece()
            emitGap()
            segs += Segment.Bytes(chunkHeader(CHUNK_FILL, blocks, CHUNK_HEADER_SIZE + 4L) + value)
            size += CHUNK_HEADER_SIZE + 4; chunks++
            cursor += blocks; pos += blocks; hasData = true
        }

        fun raw(blocks: Long) {
            var left = blocks
            while (left > 0) {
                val overhead = gapCost() + CHUNK_HEADER_SIZE + reserve
                val room = max - size - overhead
                val fit = room / blk
                if (fit <= 0) {
                    if (!hasData) throw SparseFormatException("The device's download limit is too small for this image")
                    closePiece()
                    continue
                }
                val take = minOf(fit, left)
                emitGap()
                segs += Segment.Bytes(chunkHeader(CHUNK_RAW, take, CHUNK_HEADER_SIZE + take * blk))
                flushSkip()
                segs += Segment.Copy(take * blk)
                size += CHUNK_HEADER_SIZE + take * blk; chunks++
                cursor += take; pos += take; left -= take; hasData = true
            }
        }

        fun finish(): SparsePlan {
            if (!hasData) throw SparseFormatException("The image contains no data to write")
            closePiece()
            if (pieces.size > MAX_PIECES) throw SparseFormatException("The image would need ${pieces.size} downloads (limit $MAX_PIECES)")
            return SparsePlan(blk, totalBlocks, pieces)
        }

        private fun gapCost(): Long = if (pos > cursor) CHUNK_HEADER_SIZE.toLong() else 0L

        private fun emitGap() {
            if (pos > cursor) {
                segs += Segment.Bytes(chunkHeader(CHUNK_DONT_CARE, pos - cursor, CHUNK_HEADER_SIZE.toLong()))
                size += CHUNK_HEADER_SIZE; chunks++
                cursor = pos
            }
        }

        private fun flushSkip() {
            if (pendingSkip > 0) { segs += Segment.Skip(pendingSkip); pendingSkip = 0 }
        }

        private fun closePiece() {
            if (!hasData) return
            if (cursor < totalBlocks) {
                segs += Segment.Bytes(chunkHeader(CHUNK_DONT_CARE, totalBlocks - cursor, CHUNK_HEADER_SIZE.toLong()))
                size += CHUNK_HEADER_SIZE; chunks++
            }
            val header = fileHeader(blk, totalBlocks, chunks)
            val all = ArrayList<Segment>(segs.size + 1)
            all += Segment.Bytes(header)
            all += segs
            check(size <= max) { "internal error: piece exceeds the download limit" }
            pieces += SparsePiece(all, size)
            if (pieces.size > MAX_PIECES) throw SparseFormatException("The image would need more than $MAX_PIECES downloads")
            segs = ArrayList(); size = FILE_HEADER_SIZE.toLong(); chunks = 0; cursor = 0; hasData = false
        }
    }

    // -------------------------------------------------------------------------------- encoding helpers

    internal fun fileHeader(blk: Int, totalBlocks: Long, chunks: Long): ByteArray {
        val h = ByteArray(FILE_HEADER_SIZE)
        put32(h, 0, MAGIC)
        put16(h, 4, 1)               // major
        put16(h, 6, 0)               // minor
        put16(h, 8, FILE_HEADER_SIZE)
        put16(h, 10, CHUNK_HEADER_SIZE)
        put32(h, 12, blk)
        put32(h, 16, totalBlocks.toInt())
        put32(h, 20, chunks.toInt())
        put32(h, 24, 0)              // no image checksum
        return h
    }

    internal fun chunkHeader(type: Int, blocks: Long, totalSize: Long): ByteArray {
        val h = ByteArray(CHUNK_HEADER_SIZE)
        put16(h, 0, type)
        put16(h, 2, 0)
        put32(h, 4, blocks.toInt())
        put32(h, 8, totalSize.toInt())
        return h
    }

    private fun put16(b: ByteArray, o: Int, v: Int) { b[o] = v.toByte(); b[o + 1] = (v ushr 8).toByte() }
    private fun put32(b: ByteArray, o: Int, v: Int) {
        b[o] = v.toByte(); b[o + 1] = (v ushr 8).toByte(); b[o + 2] = (v ushr 16).toByte(); b[o + 3] = (v ushr 24).toByte()
    }
    internal fun le16(b: ByteArray, o: Int): Int = (b[o].toInt() and 0xFF) or ((b[o + 1].toInt() and 0xFF) shl 8)
    internal fun le32(b: ByteArray, o: Int): Int =
        (b[o].toInt() and 0xFF) or ((b[o + 1].toInt() and 0xFF) shl 8) or ((b[o + 2].toInt() and 0xFF) shl 16) or ((b[o + 3].toInt() and 0xFF) shl 24)

    private fun readFully(input: InputStream, buf: ByteArray, len: Int): Boolean {
        var n = 0
        while (n < len) {
            val r = input.read(buf, n, len - n)
            if (r < 0) return false
            n += r
        }
        return true
    }

    internal fun skipFully(input: InputStream, count: Long) {
        if (count <= 0L) return
        var left = count
        // Use fast O(1) seeking when supported by the underlying stream (e.g. FileInputStream / SAF), leaving the
        // final byte to read() so truncated files are still detected even if skip() seeks past EOF.
        while (left > 1L) {
            // A pipe-backed stream (some document providers) cannot seek and may throw; read through it instead.
            val skipped = try { input.skip(left - 1L) } catch (_: java.io.IOException) { 0L }
            if (skipped <= 0L) break
            left -= skipped
        }
        if (left <= 0L) return
        val scratch = ByteArray(minOf(left, 256L * 1024L).toInt())
        while (left > 0L) {
            val r = input.read(scratch, 0, minOf(scratch.size.toLong(), left).toInt())
            if (r < 0) throw SparseFormatException("Image ended unexpectedly")
            left -= r
        }
    }
}

/** One step of building a piece: generated bytes, bytes copied from the source, or source bytes to discard. */
sealed class Segment {
    class Bytes(val data: ByteArray) : Segment()
    class Copy(val length: Long) : Segment()
    class Skip(val length: Long) : Segment()
}

/** One download: [size] bytes in total (generated headers plus copied data). */
class SparsePiece(val segments: List<Segment>, val size: Long)

class SparsePlan(val blockSize: Int, val totalBlocks: Long, val pieces: List<SparsePiece>) {
    /** Total bytes that will be sent over USB across all pieces. */
    val totalBytes: Long get() = pieces.sumOf { it.size }
}

/**
 * Serves the bytes of one [SparsePiece], reading the shared [source] strictly forward. Pieces must be served in
 * order, each fully, on the same stream.
 */
class SparsePieceStream(private val piece: SparsePiece, private val source: InputStream) : InputStream() {
    private var index = 0
    private var inSegment = 0L
    private var served = 0L

    override fun read(): Int {
        val one = ByteArray(1)
        val n = read(one, 0, 1)
        return if (n <= 0) -1 else one[0].toInt() and 0xFF
    }

    override fun read(b: ByteArray, off: Int, len: Int): Int {
        if (len == 0) return 0
        while (index < piece.segments.size) {
            when (val s = piece.segments[index]) {
                is Segment.Skip -> {
                    AndroidSparseIo.skipForward(source, s.length)
                    index++; inSegment = 0
                }
                is Segment.Bytes -> {
                    val left = s.data.size - inSegment.toInt()
                    if (left <= 0) { index++; inSegment = 0; continue }
                    val n = minOf(left, len)
                    System.arraycopy(s.data, inSegment.toInt(), b, off, n)
                    inSegment += n; served += n
                    return n
                }
                is Segment.Copy -> {
                    val left = s.length - inSegment
                    if (left <= 0) { index++; inSegment = 0; continue }
                    val n = source.read(b, off, minOf(left, len.toLong()).toInt())
                    if (n < 0) throw IOException("Image ended unexpectedly while sending a piece")
                    inSegment += n; served += n
                    return n
                }
            }
        }
        return -1
    }
}

internal object AndroidSparseIo {
    fun skipForward(input: InputStream, count: Long) {
        try {
            AndroidSparse.skipFully(input, count)
        } catch (e: SparseFormatException) {
            throw IOException(e.message, e)
        }
    }
}
