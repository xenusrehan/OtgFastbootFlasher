package com.example.otgfastbootflasher.core.adb

import com.example.otgfastbootflasher.core.fastboot.CancelSignal
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile

/**
 * Random-access block reader for `sideload-host:<file_size>:<block_size>`.
 *
 * Recovery's `fuse_sideload` driver mounts the ZIP over ADB and reads the central directory at the end of the file
 * before reading entries near the beginning, so blocks are requested out of order by 0-based index.
 */
interface SideloadBlockSource : AutoCloseable {
    val size: Long

    /** Reads exactly [length] bytes starting at byte [offset]. Throws [IOException] if fewer bytes are available. */
    @Throws(IOException::class)
    fun readBlock(offset: Long, length: Int): ByteArray
}

class FileSideloadBlockSource(private val file: File) : SideloadBlockSource {
    private val raf = RandomAccessFile(file, "r")
    override val size: Long = raf.length()

    override fun readBlock(offset: Long, length: Int): ByteArray {
        if (offset < 0 || length < 0 || offset + length > size) {
            throw IOException("Requested block range ($offset..${offset + length}) is outside file size $size")
        }
        val out = ByteArray(length)
        raf.seek(offset)
        raf.readFully(out)
        return out
    }

    override fun close() {
        raf.close()
    }
}

class ByteArraySideloadBlockSource(private val bytes: ByteArray) : SideloadBlockSource {
    override val size: Long get() = bytes.size.toLong()

    override fun readBlock(offset: Long, length: Int): ByteArray {
        if (offset < 0 || length < 0 || offset + length > bytes.size) {
            throw IOException("Requested block range ($offset..${offset + length}) is outside buffer size ${bytes.size}")
        }
        return bytes.copyOfRange(offset.toInt(), offset.toInt() + length)
    }

    override fun close() = Unit
}

/** Thrown when an ADB sideload transfer is cancelled before recovery finishes installing. */
class AdbSideloadCancelledException(message: String) : Exception(message)

/** Live callbacks from the ADB sideload protocol. */
interface SideloadActivityListener {
    fun onPhase(phase: String) {}
    fun onTransfer(
        bytesSent: Long,
        uniqueBytesSent: Long,
        totalBytes: Long,
        blockIndex: Long,
        totalBlocks: Long,
    ) {}
    fun onRecoveryMessage(message: String) {}
    /** Called once all blocks have been transferred or recovery enters final commit (`DONEDONE`). */
    fun onPointOfNoReturn() {}
}

sealed class AdbSideloadResult {
    abstract val bytesSent: Long
    abstract val blocksSent: Int
    abstract val recoveryMessages: List<String>

    data class Succeeded(
        override val bytesSent: Long,
        override val blocksSent: Int,
        override val recoveryMessages: List<String>,
    ) : AdbSideloadResult()

    data class Failed(
        val reason: String,
        override val bytesSent: Long,
        override val blocksSent: Int,
        override val recoveryMessages: List<String>,
    ) : AdbSideloadResult()
}

/**
 * Implements the AOSP ADB sideload host protocol (`sideload-host:<file_size>:<block_size>`).
 *
 * SAFETY DESIGN: [sideloadUnchecked] is `internal` to the `core` module so the Android UI cannot invoke it directly.
 * The only caller is [com.example.otgfastbootflasher.core.operations.SideloadEngine], which runs
 * [com.example.otgfastbootflasher.core.safety.SideloadSafetyPolicy] and re-hashes the ROM ZIP beforehand.
 */
class AdbSideloadClient(
    private val adbClient: AdbClient,
    private val config: Config = Config(),
) {
    data class Config(
        val blockSize: Int = DEFAULT_BLOCK_SIZE,
        val commandTimeoutMs: Int = 10_000,
        val installTimeoutMs: Int = 180_000,
        val maxBlocksRequested: Int = 2_000_000,
    ) {
        init {
            require(blockSize in 4096..(1 shl 20)) { "blockSize out of range" }
        }
    }

    val isConnected: Boolean get() = adbClient.isConnected

    internal fun sideloadUnchecked(
        source: SideloadBlockSource,
        cancel: CancelSignal,
        listener: SideloadActivityListener = object : SideloadActivityListener {},
    ): AdbSideloadResult {
        val totalSize = source.size
        require(totalSize > 0) { "Sideload package size must be positive" }
        val blockSize = config.blockSize
        val totalBlocks = (totalSize + blockSize - 1) / blockSize

        if (cancel.isCancelled()) {
            throw AdbSideloadCancelledException("Cancelled before opening sideload session; nothing was sent")
        }

        val conn = adbClient.conn
        val localId = adbClient.allocateLocalId()
        val openService = "sideload-host:$totalSize:$blockSize\u0000"
        listener.onPhase("Opening sideload session ($totalSize bytes, block size $blockSize)")
        conn.send(AdbMessage(AdbProtocol.A_OPEN, localId, 0, openService.toByteArray(Charsets.US_ASCII)))

        var remoteId = -1
        val messages = ArrayList<String>()
        var bytesSent = 0L
        var blocksSent = 0
        val seenBlocks = HashSet<Long>()
        var uniqueBytesSent = 0L
        var pointOfNoReturnReached = false

        // 1. Wait for A_OKAY opening the sideload-host stream.
        val first = conn.receive(config.commandTimeoutMs)
        when (first.command) {
            AdbProtocol.A_OKAY -> {
                if (first.arg1 != localId) throw AdbProtocolException("OKAY for unexpected local stream ${first.arg1}")
                remoteId = first.arg0
            }
            AdbProtocol.A_CLSE -> {
                return AdbSideloadResult.Failed(
                    "Recovery refused 'sideload-host' service (ensure recovery is waiting in 'Apply update from ADB' mode)",
                    0L,
                    0,
                    messages,
                )
            }
            else -> throw AdbProtocolException("Unexpected ${AdbProtocol.name(first.command)} when opening sideload-host")
        }

        listener.onTransfer(0L, 0L, totalSize, 0L, totalBlocks)

        // 2. Serve block requests until recovery sends DONEDONE, FAILFAIL, or closes the stream.
        while (true) {
            if (!pointOfNoReturnReached && cancel.isCancelled()) {
                try {
                    conn.send(AdbMessage(AdbProtocol.A_CLSE, localId, remoteId))
                } catch (_: Exception) {
                    // Best-effort stream close on cancel.
                }
                throw AdbSideloadCancelledException("Sideload cancelled after $bytesSent bytes ($blocksSent block(s)); reconnect and check recovery before continuing")
            }

            val waitTimeout = if (uniqueBytesSent >= totalSize || blocksSent > 0) config.installTimeoutMs else config.commandTimeoutMs
            val m = conn.receive(waitTimeout)
            when (m.command) {
                AdbProtocol.A_WRTE -> {
                    if (m.arg1 != localId) throw AdbProtocolException("WRTE for unexpected local stream ${m.arg1}")
                    remoteId = m.arg0
                    // Acknowledge recovery's WRTE packet.
                    conn.send(AdbMessage(AdbProtocol.A_OKAY, localId, remoteId))

                    val text = String(m.payload, Charsets.UTF_8).trimEnd('\u0000').trim()
                    when {
                        text == "DONEDONE" -> {
                            if (!pointOfNoReturnReached) {
                                pointOfNoReturnReached = true
                                listener.onPointOfNoReturn()
                            }
                            messages += "DONEDONE"
                            listener.onRecoveryMessage("DONEDONE")
                            closeStreamGracefully(conn, localId, remoteId)
                            return AdbSideloadResult.Succeeded(bytesSent, blocksSent, messages)
                        }
                        text == "FAILFAIL" || text.startsWith("FAIL") -> {
                            val detail = text.removePrefix("FAILFAIL").removePrefix("FAIL").trim(':', ' ')
                                .ifEmpty { "Recovery aborted sideload installation (FAILFAIL)" }
                            messages += text
                            listener.onRecoveryMessage(text)
                            closeStreamGracefully(conn, localId, remoteId)
                            return AdbSideloadResult.Failed(detail, bytesSent, blocksSent, messages)
                        }
                        text.startsWith("INFO:") || text.startsWith("UI_PRINT:") -> {
                            val clean = text.substringAfter(':').trim()
                            if (clean.isNotEmpty()) {
                                messages += clean
                                listener.onRecoveryMessage(clean)
                            }
                        }
                        else -> {
                            val blockIndex = text.toLongOrNull()
                                ?: throw AdbProtocolException("Unexpected sideload control message from recovery: '${text.take(48)}'")
                            if (blockIndex < 0 || blockIndex >= totalBlocks) {
                                throw AdbProtocolException("Recovery requested out-of-range block $blockIndex (valid: 0 until $totalBlocks)")
                            }
                            if (blocksSent >= config.maxBlocksRequested) {
                                throw AdbProtocolException("Recovery requested more than ${config.maxBlocksRequested} blocks; aborting")
                            }
                            val offset = blockIndex * blockSize.toLong()
                            val length = minOf(blockSize.toLong(), totalSize - offset).toInt()
                            val data = source.readBlock(offset, length)
                            if (data.size != length) {
                                throw IOException("Block read returned ${data.size} bytes, expected $length at offset $offset")
                            }

                            sendBlockPayload(conn, localId, remoteId, data)
                            bytesSent += length
                            blocksSent++
                            if (seenBlocks.add(blockIndex)) {
                                uniqueBytesSent = (uniqueBytesSent + length).coerceAtMost(totalSize)
                            }
                            listener.onTransfer(bytesSent, uniqueBytesSent, totalSize, blockIndex, totalBlocks)
                            if (!pointOfNoReturnReached && uniqueBytesSent >= totalSize) {
                                pointOfNoReturnReached = true
                                listener.onPointOfNoReturn()
                                listener.onPhase("All package blocks read; waiting for recovery to finish verification and installation...")
                            }
                        }
                    }
                }
                AdbProtocol.A_CLSE -> {
                    if (m.arg1 != localId) throw AdbProtocolException("CLSE for unexpected local stream ${m.arg1}")
                    try {
                        conn.send(AdbMessage(AdbProtocol.A_CLSE, localId, remoteId))
                    } catch (_: Exception) {
                    }
                    return AdbSideloadResult.Failed(
                        "Recovery closed the sideload stream before reporting DONEDONE (after $bytesSent bytes / $blocksSent block(s))",
                        bytesSent,
                        blocksSent,
                        messages,
                    )
                }
                AdbProtocol.A_OKAY -> {
                    // Stray OKAY on the same stream is ignored; on another stream it is a protocol error.
                    if (m.arg1 != localId) throw AdbProtocolException("OKAY for unexpected local stream ${m.arg1}")
                }
                else -> throw AdbProtocolException("Unexpected ${AdbProtocol.name(m.command)} during sideload transfer")
            }
        }
    }

    private fun sendBlockPayload(conn: AdbConnection, localId: Int, remoteId: Int, data: ByteArray) {
        val maxChunk = adbClient.negotiatedMaxPayload.coerceIn(4096, AdbProtocol.MAX_PAYLOAD)
        var offset = 0
        while (offset < data.size) {
            val end = minOf(offset + maxChunk, data.size)
            val slice = if (offset == 0 && end == data.size) data else data.copyOfRange(offset, end)
            conn.send(AdbMessage(AdbProtocol.A_WRTE, localId, remoteId, slice))
            val ack = conn.receive(config.commandTimeoutMs)
            when (ack.command) {
                AdbProtocol.A_OKAY -> {
                    if (ack.arg1 != localId) throw AdbProtocolException("OKAY for unexpected local stream ${ack.arg1}")
                }
                AdbProtocol.A_CLSE -> throw AdbProtocolException("Recovery closed sideload stream while receiving block data")
                else -> throw AdbProtocolException("Expected OKAY after block WRTE, got ${AdbProtocol.name(ack.command)}")
            }
            offset = end
        }
    }

    private fun closeStreamGracefully(conn: AdbConnection, localId: Int, remoteId: Int) {
        try {
            conn.send(AdbMessage(AdbProtocol.A_CLSE, localId, remoteId))
            // Drain trailing CLSE from recovery if it is already queued; ignore timeouts if recovery already closed.
            val reply = conn.receive(250)
            if (reply.command != AdbProtocol.A_CLSE && reply.arg1 != localId) {
                // Ignore unrelated trailing frame on close.
            }
        } catch (_: Exception) {
            // Normal when recovery closes or reboots immediately after DONEDONE/FAILFAIL.
        }
    }

    companion object {
        const val DEFAULT_BLOCK_SIZE = 64 * 1024
    }
}
