package com.example.otgfastbootflasher.core.fastboot

import com.example.otgfastbootflasher.core.transport.BulkTransport
import com.example.otgfastbootflasher.core.transport.TransportException
import com.example.otgfastbootflasher.core.firmware.SparsePieceStream
import com.example.otgfastbootflasher.core.firmware.SparsePlan
import java.io.IOException
import java.io.InputStream

/** Checked between download chunks. Once a `flash:`/`erase:` command has been sent there is no safe way to stop. */
fun interface CancelSignal {
    fun isCancelled(): Boolean

    companion object {
        val NEVER = CancelSignal { false }
    }
}

/** Thrown when a download was cancelled part-way. The device is left mid-transfer: reconnect before doing anything else. */
class FastbootCancelledException(message: String) : Exception(message)

/** Receives live protocol activity. All callbacks run on the calling thread. */
interface FastbootActivityListener {
    fun onInfo(message: String) {}
    fun onTransfer(bytesDone: Long, bytesTotal: Long) {}
    /** Called right after the last byte of the image was accepted and the destructive command is about to be sent. */
    fun onPointOfNoReturn() {}
}

sealed class FastbootResult {
    abstract val infos: List<String>

    data class Okay(val message: String, override val infos: List<String>) : FastbootResult()
    data class Failed(val message: String, override val infos: List<String>) : FastbootResult()
}

/**
 * A strict, dependency-free implementation of the documented Fastboot host protocol.
 *
 * SAFETY DESIGN: the public API of this class is read-only plus reboots. Destructive operations
 * (flash, erase, unlock, set-active, logical partition create/delete/resize) are `internal`, so code outside this
 * module (the Android app, UI) cannot reach them at compile time; the only caller is
 * [com.example.otgfastbootflasher.core.operations.OperationEngine], which runs
 * [com.example.otgfastbootflasher.core.safety.SafetyPolicy] immediately beforehand.
 *
 * Not thread-safe: use one instance from one thread at a time.
 */
class FastbootClient(
    private val transport: BulkTransport,
    private val config: Config = Config(),
) {
    data class Config(
        val commandTimeoutMs: Int = 5_000,
        val longCommandTimeoutMs: Int = 120_000,
        val writeTimeoutMs: Int = 5_000,
        val downloadChunkBytes: Int = 16 * 1024,
        val maxInfoMessages: Int = 100_000,
    ) {
        init {
            require(downloadChunkBytes in 512..(1 shl 20)) { "downloadChunkBytes out of range" }
        }
    }

    val isConnected: Boolean get() = transport.isConnected

    // ---------------------------------------------------------------- read-only

    /** Returns the value of a Fastboot variable, or null if the device does not support it (FAIL). */
    fun getVar(name: String): String? {
        require(VAR_NAME.matches(name)) { "Invalid variable name" }
        return when (val r = execute("getvar:$name", config.commandTimeoutMs)) {
            is FastbootResult.Okay -> r.message
            is FastbootResult.Failed -> null
        }
    }

    /** `getvar:all`: parses the `key: value` INFO lines. Lines that do not parse are skipped. */
    fun getVarAll(): List<Pair<String, String>> {
        return when (val r = execute("getvar:all", config.longCommandTimeoutMs)) {
            is FastbootResult.Failed -> emptyList()
            is FastbootResult.Okay -> parseVarLines(r.infos)
        }
    }

    // ---------------------------------------------------------------- reboots (not data-destructive)

    fun reboot(): FastbootResult = execute("reboot", config.commandTimeoutMs)
    fun rebootBootloader(): FastbootResult = execute("reboot-bootloader", config.commandTimeoutMs)
    fun rebootFastbootd(): FastbootResult = execute("reboot-fastboot", config.commandTimeoutMs)
    fun rebootRecovery(): FastbootResult = execute("reboot-recovery", config.commandTimeoutMs)

    // ---------------------------------------------------------------- destructive (module-internal)

    internal fun flashUnchecked(
        partition: String,
        size: Long,
        source: InputStream,
        cancel: CancelSignal,
        listener: FastbootActivityListener,
    ): FastbootResult {
        requirePartitionName(partition)
        val dl = downloadUnchecked(size, source, cancel, listener)
        if (dl is FastbootResult.Failed) return dl
        listener.onPointOfNoReturn()
        return execute("flash:$partition", config.longCommandTimeoutMs, listener)
    }

    /**
     * Sends an image that is larger than the device's download limit as several sparse pieces, each followed by its own
     * `flash:` command. Only the first piece can be cancelled: once it has been flashed the partition is partly written
     * and stopping would leave it in a worse state than finishing. A failure after the first piece says so.
     */
    internal fun flashSparseUnchecked(
        partition: String,
        plan: SparsePlan,
        source: InputStream,
        cancel: CancelSignal,
        listener: FastbootActivityListener,
    ): FastbootResult {
        requirePartitionName(partition)
        val total = plan.totalBytes
        var done = 0L
        val infos = ArrayList<String>()
        for ((i, piece) in plan.pieces.withIndex()) {
            val label = "piece ${i + 1} of ${plan.pieces.size}"
            val base = done
            val shifted = object : FastbootActivityListener {
                override fun onInfo(message: String) = listener.onInfo(message)
                override fun onTransfer(bytesDone: Long, bytesTotal: Long) = listener.onTransfer(base + bytesDone, total)
                override fun onPointOfNoReturn() = listener.onPointOfNoReturn()
            }
            val signal = if (i == 0) cancel else CancelSignal.NEVER
            val dl = downloadUnchecked(piece.size, SparsePieceStream(piece, source), signal, shifted)
            if (dl is FastbootResult.Failed) return partial(i, label, dl, infos)
            if (i == 0) listener.onPointOfNoReturn()
            val fl = execute("flash:$partition", config.longCommandTimeoutMs, listener)
            if (fl is FastbootResult.Failed) return partial(i, label, fl, infos)
            infos += fl.infos
            done += piece.size
        }
        return FastbootResult.Okay("flashed in ${plan.pieces.size} pieces", infos)
    }

    private fun partial(index: Int, label: String, failed: FastbootResult.Failed, infos: List<String>): FastbootResult.Failed {
        val note = if (index == 0) "" else
            " The partition is now PARTLY written (earlier pieces were flashed). Do not reboot into it; flash the whole image again."
        return FastbootResult.Failed("$label: ${failed.message}.$note".replace("..", "."), infos + failed.infos)
    }

    internal fun eraseUnchecked(partition: String, listener: FastbootActivityListener): FastbootResult {
        requirePartitionName(partition)
        listener.onPointOfNoReturn()
        return execute("erase:$partition", config.longCommandTimeoutMs, listener)
    }

    internal fun deleteLogicalPartitionUnchecked(partition: String, listener: FastbootActivityListener): FastbootResult {
        requirePartitionName(partition)
        listener.onPointOfNoReturn()
        val res = execute("delete-logical-partition:$partition", config.longCommandTimeoutMs, listener)
        if (res is FastbootResult.Failed && isMissingLogicalPartitionError(res.message)) {
            return FastbootResult.Okay("logical partition was already absent", res.infos)
        }
        return res
    }

    internal fun createLogicalPartitionUnchecked(partition: String, sizeBytes: Long, listener: FastbootActivityListener): FastbootResult {
        requirePartitionName(partition)
        require(sizeBytes > 0) { "Logical partition size must be positive" }
        listener.onPointOfNoReturn()
        return execute("create-logical-partition:$partition:$sizeBytes", config.longCommandTimeoutMs, listener)
    }

    internal fun resizeLogicalPartitionUnchecked(partition: String, sizeBytes: Long, listener: FastbootActivityListener): FastbootResult {
        requirePartitionName(partition)
        require(sizeBytes >= 0) { "Logical partition size must not be negative" }
        listener.onPointOfNoReturn()
        return execute("resize-logical-partition:$partition:$sizeBytes", config.longCommandTimeoutMs, listener)
    }

    private fun isMissingLogicalPartitionError(message: String): Boolean {
        val m = message.lowercase()
        return m.contains("not found") || m.contains("does not exist") || m.contains("could not find partition") || m.contains("no such partition")
    }

    internal fun unlockUnchecked(listener: FastbootActivityListener): FastbootResult {
        listener.onPointOfNoReturn()
        return execute("flashing unlock", config.longCommandTimeoutMs, listener)
    }

    internal fun setActiveSlotUnchecked(slot: String, listener: FastbootActivityListener): FastbootResult {
        require(SLOT.matches(slot)) { "Invalid slot" }
        listener.onPointOfNoReturn()
        return execute("set_active:$slot", config.commandTimeoutMs, listener)
    }

    /**
     * `download:<size>` followed by the payload. Success means the device acknowledged exactly [size] bytes
     * with OKAY. Throws [FastbootCancelledException] if cancelled mid-transfer.
     */
    internal fun downloadUnchecked(
        size: Long,
        source: InputStream,
        cancel: CancelSignal,
        listener: FastbootActivityListener,
    ): FastbootResult {
        require(size in 1..0xFFFF_FFFFL) { "Download size out of range" }
        sendCommand("download:%08x".format(size))
        val infos = ArrayList<String>()
        // Wait for DATA (device may send INFO first).
        while (true) {
            when (val r = readResponse(config.commandTimeoutMs)) {
                is FastbootResponse.Info -> { infos += r.message; listener.onInfo(r.message) }
                is FastbootResponse.Fail -> return FastbootResult.Failed(r.message, infos)
                is FastbootResponse.Okay -> throw FastbootProtocolException("OKAY received where DATA was expected")
                is FastbootResponse.Data -> {
                    if (r.length != size) {
                        throw FastbootProtocolException("Device accepted ${r.length} bytes but ${size} were announced")
                    }
                    break
                }
            }
            if (infos.size > config.maxInfoMessages) throw FastbootProtocolException("Too many INFO messages")
        }
        val buf = ByteArray(config.downloadChunkBytes)
        var sent = 0L
        listener.onTransfer(0, size)
        while (sent < size) {
            if (cancel.isCancelled()) {
                throw FastbootCancelledException("Download cancelled after $sent of $size bytes; reconnect the device before continuing")
            }
            val want = minOf(buf.size.toLong(), size - sent).toInt()
            val n = try {
                source.read(buf, 0, want)
            } catch (e: IOException) {
                throw IOException("Could not read the image after $sent of $size bytes: ${e.message}", e)
            }
            if (n < 0) throw IOException("Image ended after $sent of $size bytes (file shorter than announced)")
            if (n == 0) continue
            transport.write(buf, 0, n, config.writeTimeoutMs)
            sent += n
            listener.onTransfer(sent, size)
        }
        return awaitFinal(config.longCommandTimeoutMs, listener, infos)
    }

    // ---------------------------------------------------------------- plumbing

    private fun execute(command: String, timeoutMs: Int, listener: FastbootActivityListener? = null): FastbootResult {
        sendCommand(command)
        if (!command.startsWith("getvar:")) return awaitFinal(timeoutMs, listener, ArrayList())
        // Read-only query: if the reply is not valid Fastboot, do not walk away from a stream the device is still
        // writing. FastbootD stops reading commands while it has unread output, so every later write would time out.
        lastPacketWasFinal = false
        return try {
            awaitFinal(timeoutMs, listener, ArrayList())
        } catch (e: FastbootProtocolException) {
            if (!lastPacketWasFinal) drainAfterProtocolError()
            throw FastbootProtocolException("${command.take(24)}: ${e.message}")
        }
    }

    /** Reads and discards the rest of an abandoned `getvar` reply (bounded) up to its final OKAY/FAIL packet. */
    private fun drainAfterProtocolError() {
        val buf = ByteArray(512)
        val perReadMs = minOf(500, config.commandTimeoutMs)
        repeat(MAX_DRAIN_PACKETS) {
            val n = try { transport.read(buf, perReadMs) } catch (_: TransportException) { return }
            if (n >= 4) {
                val prefix = String(buf, 0, 4, Charsets.US_ASCII)
                if (prefix == "OKAY" || prefix == "FAIL") return
            }
        }
    }

    private fun awaitFinal(timeoutMs: Int, listener: FastbootActivityListener?, infos: MutableList<String>): FastbootResult {
        while (true) {
            when (val r = readResponse(timeoutMs)) {
                is FastbootResponse.Info -> { infos += r.message; listener?.onInfo(r.message) }
                is FastbootResponse.Okay -> return FastbootResult.Okay(r.message, infos)
                is FastbootResponse.Fail -> return FastbootResult.Failed(r.message, infos)
                is FastbootResponse.Data -> throw FastbootProtocolException("Unexpected DATA response")
            }
            if (infos.size > config.maxInfoMessages) throw FastbootProtocolException("Too many INFO messages")
        }
    }

    private fun sendCommand(command: String) {
        require(command.length <= MAX_COMMAND_BYTES) { "Fastboot commands are limited to $MAX_COMMAND_BYTES bytes" }
        require(command.all { it.code in 0x20..0x7E }) { "Fastboot commands must be printable ASCII" }
        val bytes = command.toByteArray(Charsets.US_ASCII)
        transport.write(bytes, 0, bytes.size, config.writeTimeoutMs)
    }

    private fun readResponse(timeoutMs: Int): FastbootResponse {
        val buf = ByteArray(512)
        val n = transport.read(buf, timeoutMs)
        lastPacketWasFinal = n >= 4 && String(buf, 0, 4, Charsets.US_ASCII).let { it == "OKAY" || it == "FAIL" }
        return FastbootResponseParser.parse(buf, n)
    }

    /** True when the most recent packet read was an OKAY/FAIL, i.e. the device has nothing more to say for that command. */
    private var lastPacketWasFinal = false

    companion object {
        const val MAX_COMMAND_BYTES = 64
        /** A fastbootd `getvar:all` lists hundreds of lines; this bounds how many are discarded after a protocol error. */
        private const val MAX_DRAIN_PACKETS = 5_000
        private val VAR_NAME = Regex("[A-Za-z0-9_.:\\-]{1,48}")
        private val SLOT = Regex("[a-z]")
        private val PARTITION = Regex("[A-Za-z0-9_\\-]{1,36}")

        fun isValidPartitionName(name: String) = PARTITION.matches(name)

        internal fun requirePartitionName(name: String) {
            require(isValidPartitionName(name)) { "Invalid partition name" }
        }

        /** Parses `key: value` INFO lines as sent for `getvar:all`. */
        fun parseVarLines(lines: List<String>): List<Pair<String, String>> =
            lines.mapNotNull { raw ->
                val line = raw.removePrefix("(bootloader) ")
                val idx = line.indexOf(": ")
                if (idx <= 0) null else line.substring(0, idx) to line.substring(idx + 2)
            }
    }
}
