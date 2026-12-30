package com.example.otgfastbootflasher.core.fastboot

import com.example.otgfastbootflasher.core.transport.BulkTransport
import com.example.otgfastbootflasher.core.transport.TransportDisconnectedException
import com.example.otgfastbootflasher.core.transport.TransportException
import com.example.otgfastbootflasher.core.transport.TransportIoException
import com.example.otgfastbootflasher.core.transport.TransportTimeoutException
import com.example.otgfastbootflasher.core.firmware.AndroidSparse
import com.example.otgfastbootflasher.core.firmware.ImageSource
import com.example.otgfastbootflasher.core.firmware.VbmetaFormatException
import com.example.otgfastbootflasher.core.firmware.VbmetaPatcher
import com.example.otgfastbootflasher.core.firmware.SparseFormatException
import com.example.otgfastbootflasher.core.firmware.SparsePieceStream
import com.example.otgfastbootflasher.core.firmware.SparsePlan
import java.io.IOException
import java.io.InputStream
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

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

/** One round of the cable test: how many bytes the phone acknowledged and how long that took. */
data class LinkTestRound(val bytes: Long, val millis: Long)

/**
 * Outcome of [FastbootClient.linkTest]. A test that stopped early has [failure] set and lists only the rounds that
 * completed. After a failure or cancellation the phone may be mid-transfer, so [needsReconnect] is true.
 */
data class LinkTestResult(
    val rounds: List<LinkTestRound>,
    val failure: String?,
    val cancelled: Boolean = false,
    val needsReconnect: Boolean = false,
) {
    val passed: Boolean get() = failure == null && !cancelled && rounds.isNotEmpty()
    val totalBytes: Long get() = rounds.sumOf { it.bytes }
    val totalMillis: Long get() = rounds.sumOf { it.millis }

    /** Average speed over all completed rounds in MB/s (decimal megabytes), or null when nothing completed. */
    val averageMbPerSecond: Double?
        get() = if (totalMillis <= 0L) null else totalBytes / 1_000_000.0 / (totalMillis / 1000.0)

    /** Speed of the slowest completed round in MB/s, or null when nothing completed. */
    val slowestMbPerSecond: Double?
        get() = rounds.filter { it.millis > 0L }.minOfOrNull { it.bytes / 1_000_000.0 / (it.millis / 1000.0) }
}

/** Receives live progress of a cable test. Called on the calling thread. */
fun interface LinkTestListener {
    fun onProgress(bytesDone: Long, bytesTotal: Long)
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
        /** Per USB write call (up to 256 KiB). A healthy link finishes in milliseconds; 20 s only tolerates a phone that is briefly busy. */
        val writeTimeoutMs: Int = 20_000,
        val downloadChunkBytes: Int = 256 * 1024,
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

    /**
     * Why the last [getVarAll] returned nothing, in the phone's own terms (its FAIL text, or how many INFO lines it sent
     * and what the first ones looked like). Null when it returned variables. Read it right after [getVarAll].
     */
    var lastVarAllNote: String? = null
        private set

    /** `getvar:all`: parses the INFO lines (`key: value`, or `key:value` as some FastbootD builds send). Others are skipped. */
    fun getVarAll(): List<Pair<String, String>> {
        lastVarAllNote = null
        return when (val r = execute("getvar:all", config.longCommandTimeoutMs)) {
            is FastbootResult.Failed -> {
                lastVarAllNote = "the phone answered FAIL: ${r.message.ifBlank { "(no text)" }}"
                emptyList()
            }
            is FastbootResult.Okay -> {
                val parsed = parseVarLines(r.infos)
                if (parsed.isEmpty()) {
                    lastVarAllNote = if (r.infos.isEmpty()) {
                        "the phone sent 0 INFO lines before OKAY${if (r.message.isBlank()) "" else " (\"${r.message.take(60)}\")"}"
                    } else {
                        "the phone sent ${r.infos.size} INFO lines but none looked like 'key: value'; first: " +
                            r.infos.take(3).joinToString(" | ") { it.take(60) }
                    }
                }
                parsed
            }
        }
    }

    // ---------------------------------------------------------------- reboots (not data-destructive)

    fun reboot(): FastbootResult = execute("reboot", config.commandTimeoutMs)
    fun rebootBootloader(): FastbootResult = execute("reboot-bootloader", config.commandTimeoutMs)
    fun rebootFastbootd(): FastbootResult = execute("reboot-fastboot", config.commandTimeoutMs)
    fun rebootRecovery(): FastbootResult = execute("reboot-recovery", config.commandTimeoutMs)

    /**
     * Sends a single Fastboot wire command (used by the opt-in Expert Fastboot Terminal).
     * Callers are responsible for user confirmation; this method never bypasses [OperationEngine] for file flashes.
     */
    fun runCommand(
        command: String,
        timeoutMs: Int = config.longCommandTimeoutMs,
        listener: FastbootActivityListener? = null,
    ): FastbootResult = execute(command, timeoutMs, listener)

    /**
     * Flashes a single image directly to [partition] (used by the opt-in Expert Fastboot Terminal).
     * Automatically splits large images into sparse pieces when they exceed the download limit
     * (capped at 64 MiB per piece in FastbootD for USB stability).
     * Callers are responsible for user confirmation before invoking this method.
     */
    fun runFlashImage(
        partition: String,
        source: ImageSource,
        maxDownloadBytes: Long? = null,
        fastbootdMode: Boolean = false,
        disableVerity: Boolean = false,
        disableVerification: Boolean = false,
        cancel: CancelSignal = CancelSignal.NEVER,
        listener: FastbootActivityListener = object : FastbootActivityListener {},
    ): FastbootResult {
        requirePartitionName(partition)
        val effectiveSource = if (disableVerity || disableVerification) {
            try {
                val flagsText = VbmetaPatcher.formatFlags(disableVerity, disableVerification)
                listener.onInfo("Patching AVB0 header in memory ($flagsText) for '$partition'...")
                VbmetaPatcher.patchSource(partition, source, disableVerity, disableVerification)
            } catch (e: VbmetaFormatException) {
                return FastbootResult.Failed(e.message ?: "Invalid vbmeta image", emptyList())
            }
        } else {
            source
        }
        val maxDl = maxDownloadBytes?.takeIf { it > 0L }
        val fastbootdCap = 64L * 1024 * 1024
        val capped = maxDl != null && fastbootdMode && fastbootdCap in 4096L..maxDl
        val pieceLimit = if (capped) fastbootdCap else maxDl
        if (maxDl != null && pieceLimit != null && effectiveSource.size > pieceLimit) {
            val plan = try {
                AndroidSparse.plan(effectiveSource, pieceLimit)
            } catch (e: SparseFormatException) {
                if (capped && effectiveSource.size <= maxDl) {
                    null
                } else {
                    return FastbootResult.Failed(
                        "Image (${effectiveSource.size} bytes) exceeds download limit ($pieceLimit bytes) and cannot be split: ${e.message}",
                        emptyList(),
                    )
                }
            }
            if (plan != null) {
                listener.onInfo("Splitting ${effectiveSource.name} into ${plan.pieces.size} sparse piece(s) (limit $pieceLimit bytes)...")
                return effectiveSource.open().use { flashSparseUnchecked(partition, plan, it, cancel, listener) }
            }
        }
        return effectiveSource.open().use { flashUnchecked(partition, effectiveSource.size, it, cancel, listener) }
    }

    // ---------------------------------------------------------------- cable test (writes nothing to the phone)

    /**
     * Cable test: sends [totalBytes] of throw-away data to the phone in rounds of at most [roundBytes] using only the
     * `download:` command, which loads data into the phone's RAM buffer. No `flash:`, `erase:` or any other command that
     * writes to storage is ever sent, so nothing on the phone changes. The next real flash starts with its own download,
     * which replaces whatever this left in the buffer.
     *
     * Fastboot has no checksum for downloads, so this cannot prove that every byte arrived intact. What it does show is
     * whether a sustained transfer completes without timeouts or the phone dropping off the bus, which is how a bad cable,
     * port or hub usually shows itself, and how fast the link really is. USB itself checks each packet and re-sends bad ones.
     *
     * Never throws for transport problems: they come back as [LinkTestResult.failure].
     */
    fun linkTest(
        totalBytes: Long,
        roundBytes: Long,
        cancel: CancelSignal = CancelSignal.NEVER,
        listener: LinkTestListener = LinkTestListener { _, _ -> },
        nanoClock: () -> Long = System::nanoTime,
    ): LinkTestResult {
        require(totalBytes > 0) { "totalBytes must be positive" }
        require(roundBytes in 4096..0xFFFF_FFFFL) { "roundBytes out of range" }
        val rounds = ArrayList<LinkTestRound>()
        var done = 0L
        try {
            while (done < totalBytes) {
                if (cancel.isCancelled()) return LinkTestResult(rounds, null, cancelled = true)
                val size = minOf(roundBytes, totalBytes - done)
                val start = nanoClock()
                val base = done
                val progress = object : FastbootActivityListener {
                    override fun onTransfer(bytesDone: Long, bytesTotal: Long) = listener.onProgress(base + bytesDone, totalBytes)
                }
                val r = downloadUnchecked(size, TestPatternStream(size), cancel, progress)
                if (r is FastbootResult.Failed) {
                    return LinkTestResult(rounds, "The phone refused the test data: ${r.message.ifBlank { "(no text)" }}", needsReconnect = false)
                }
                rounds += LinkTestRound(size, (nanoClock() - start) / 1_000_000L)
                done += size
            }
        } catch (e: FastbootCancelledException) {
            return LinkTestResult(rounds, null, cancelled = true, needsReconnect = true)
        } catch (e: TransportException) {
            return LinkTestResult(rounds, "USB transfer failed after ${done / 1_000_000} MB: ${e.message}", needsReconnect = true)
        } catch (e: FastbootProtocolException) {
            return LinkTestResult(rounds, "Unexpected reply from the phone after ${done / 1_000_000} MB: ${e.message}", needsReconnect = true)
        } catch (e: IOException) {
            return LinkTestResult(rounds, "Test data could not be produced: ${e.message}", needsReconnect = true)
        }
        return LinkTestResult(rounds, null)
    }

    /** Deterministic, incompressible test bytes (xorshift). Nothing is stored in memory. */
    private class TestPatternStream(private val length: Long) : InputStream() {
        private var produced = 0L
        private var state = -7046029254386353131L
        private fun next(): Long {
            var x = state
            x = x xor (x shl 13); x = x xor (x ushr 7); x = x xor (x shl 17)
            state = x
            return x
        }
        override fun read(): Int {
            if (produced >= length) return -1
            produced++
            return (next() and 0xFF).toInt()
        }
        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (produced >= length) return -1
            val n = minOf(len.toLong(), length - produced).toInt()
            var i = 0
            while (i + 8 <= n) {
                val v = next()
                for (k in 0 until 8) b[off + i + k] = (v ushr (8 * k)).toByte()
                i += 8
            }
            while (i < n) { b[off + i] = (next() and 0xFF).toByte(); i++ }
            produced += n
            return n
        }
    }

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
        checkNotCancelledBeforeFlash(cancel, size)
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
            val dl = try {
                downloadUnchecked(piece.size, SparsePieceStream(piece, source), signal, shifted)
            } catch (e: TransportException) {
                throw annotateTransport(e, "during $label")
            }
            if (dl is FastbootResult.Failed) return partial(i, label, dl, infos)
            if (i == 0) {
                checkNotCancelledBeforeFlash(signal, piece.size)
                listener.onPointOfNoReturn()
            }
            val fl = execute("flash:$partition", config.longCommandTimeoutMs, listener)
            if (fl is FastbootResult.Failed) return partial(i, label, fl, infos)
            infos += fl.infos
            done += piece.size
        }
        return FastbootResult.Okay("flashed in ${plan.pieces.size} pieces", infos)
    }

    /**
     * The chunk loop only looks at [cancel] before each chunk, so a Cancel pressed while the last (or only) chunk was in
     * flight would otherwise be ignored. This is the last moment at which stopping still leaves the partition untouched.
     */
    private fun checkNotCancelledBeforeFlash(cancel: CancelSignal, size: Long) {
        if (cancel.isCancelled()) {
            throw FastbootCancelledException("Cancelled after $size bytes were sent; nothing was flashed. Reconnect the device before continuing")
        }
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
        val chunkBytes = config.downloadChunkBytes
        if (size <= chunkBytes.toLong() * 2L) {
            streamDownloadDirect(size, source, cancel, listener, chunkBytes)
        } else {
            streamDownloadPipelined(size, source, cancel, listener, chunkBytes)
        }
        return awaitFinal(config.longCommandTimeoutMs, listener, infos)
    }

    private fun streamDownloadDirect(
        size: Long,
        source: InputStream,
        cancel: CancelSignal,
        listener: FastbootActivityListener,
        chunkBytes: Int,
    ) {
        val buf = ByteArray(chunkBytes)
        var sent = 0L
        var lastReportedAtMs = System.currentTimeMillis()
        var lastReportedBytes = 0L
        listener.onTransfer(0, size)
        while (sent < size) {
            if (cancel.isCancelled()) {
                throw FastbootCancelledException("Download cancelled after $sent of $size bytes; reconnect the device before continuing")
            }
            val want = minOf(buf.size.toLong(), size - sent).toInt()
            readExactChunk(source, buf, want, sent, size)
            try {
                transport.write(buf, 0, want, config.writeTimeoutMs)
            } catch (e: TransportException) {
                throw annotateTransport(e, "at $sent of $size bytes")
            }
            sent += want
            val now = System.currentTimeMillis()
            if (sent == size || now - lastReportedAtMs >= PROGRESS_INTERVAL_MS || sent - lastReportedBytes >= PROGRESS_STEP_BYTES) {
                listener.onTransfer(sent, size)
                lastReportedAtMs = now
                lastReportedBytes = sent
            }
        }
    }

    /**
     * Overlaps storage/SAF/ZIP reads with USB bulk writes using a bounded pool of recycled buffers so the USB pipe
     * stays saturated on large transfers (e.g. `super.img`) without extra GC pressure.
     */
    private fun streamDownloadPipelined(
        size: Long,
        source: InputStream,
        cancel: CancelSignal,
        listener: FastbootActivityListener,
        chunkBytes: Int,
    ) {
        class FilledChunk(val buf: ByteArray, val length: Int)

        val emptyPool = ArrayBlockingQueue<ByteArray>(PIPELINE_BUFFERS)
        val readyQueue = ArrayBlockingQueue<FilledChunk>(PIPELINE_BUFFERS)
        repeat(PIPELINE_BUFFERS) { emptyPool.put(ByteArray(chunkBytes)) }

        val stop = AtomicBoolean(false)
        val readerError = AtomicReference<Throwable?>(null)
        val reader = Thread({
            var readTotal = 0L
            try {
                while (readTotal < size && !stop.get() && !cancel.isCancelled()) {
                    val buf = emptyPool.poll(50, TimeUnit.MILLISECONDS) ?: continue
                    val want = minOf(buf.size.toLong(), size - readTotal).toInt()
                    readExactChunk(source, buf, want, readTotal, size)
                    readTotal += want
                    val item = FilledChunk(buf, want)
                    while (!stop.get()) {
                        if (readyQueue.offer(item, 50, TimeUnit.MILLISECONDS)) break
                    }
                }
            } catch (t: Throwable) {
                if (!stop.get()) readerError.compareAndSet(null, t)
            }
        }, "otg-fastboot-readahead").apply {
            isDaemon = true
            start()
        }

        var sent = 0L
        var lastReportedAtMs = System.currentTimeMillis()
        var lastReportedBytes = 0L
        listener.onTransfer(0, size)
        try {
            while (sent < size) {
                if (cancel.isCancelled()) {
                    throw FastbootCancelledException("Download cancelled after $sent of $size bytes; reconnect the device before continuing")
                }
                val item = readyQueue.poll(50, TimeUnit.MILLISECONDS)
                if (item == null) {
                    readerError.get()?.let { rethrowReaderError(it) }
                    if (!reader.isAlive) {
                        readerError.get()?.let { rethrowReaderError(it) }
                        if (cancel.isCancelled()) {
                            throw FastbootCancelledException("Download cancelled after $sent of $size bytes; reconnect the device before continuing")
                        }
                        throw IOException("Image reader stopped unexpectedly after $sent of $size bytes")
                    }
                    continue
                }
                try {
                    transport.write(item.buf, 0, item.length, config.writeTimeoutMs)
                } catch (e: TransportException) {
                    throw annotateTransport(e, "at $sent of $size bytes")
                } finally {
                    emptyPool.offer(item.buf)
                }
                sent += item.length
                val now = System.currentTimeMillis()
                if (sent == size || now - lastReportedAtMs >= PROGRESS_INTERVAL_MS || sent - lastReportedBytes >= PROGRESS_STEP_BYTES) {
                    listener.onTransfer(sent, size)
                    lastReportedAtMs = now
                    lastReportedBytes = sent
                }
            }
        } finally {
            stop.set(true)
            readyQueue.clear()
            reader.interrupt()
            try {
                reader.join(2_000)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            }
        }
    }

    private fun readExactChunk(source: InputStream, buf: ByteArray, want: Int, baseOffset: Long, totalSize: Long) {
        var filled = 0
        while (filled < want) {
            val n = try {
                source.read(buf, filled, want - filled)
            } catch (e: IOException) {
                throw IOException("Could not read the image after ${baseOffset + filled} of $totalSize bytes: ${e.message}", e)
            }
            if (n < 0) throw IOException("Image ended after ${baseOffset + filled} of $totalSize bytes (file shorter than announced)")
            if (n == 0) continue
            filled += n
        }
    }

    private fun rethrowReaderError(t: Throwable): Nothing {
        when (t) {
            is IOException -> throw t
            is RuntimeException -> throw t
            is Error -> throw t
            else -> throw IOException("Image read failed: ${t.message}", t)
        }
    }

    private fun annotateTransport(e: TransportException, detail: String): TransportException {
        val msg = "${e.message ?: e.javaClass.simpleName} ($detail)"
        return when (e) {
            is TransportTimeoutException -> TransportTimeoutException(msg)
            is TransportDisconnectedException -> TransportDisconnectedException(msg)
            is TransportIoException -> TransportIoException(msg, e)
        }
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
        private const val PIPELINE_BUFFERS = 4
        private const val PROGRESS_INTERVAL_MS = 80L
        private const val PROGRESS_STEP_BYTES = 1L shl 20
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
                if (idx > 0) {
                    line.substring(0, idx) to line.substring(idx + 2)
                } else {
                    // `key:value` without a space (seen in some FastbootD builds): the value is what follows the LAST colon,
                    // so `partition-size:system_a:0x1000` becomes key `partition-size:system_a`, value `0x1000`.
                    val last = line.lastIndexOf(':')
                    if (last <= 0 || last == line.length - 1) null else line.substring(0, last) to line.substring(last + 1)
                }
            }
    }
}
