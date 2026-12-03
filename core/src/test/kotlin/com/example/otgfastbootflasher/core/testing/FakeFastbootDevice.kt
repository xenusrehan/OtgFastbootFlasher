package com.example.otgfastbootflasher.core.testing

import com.example.otgfastbootflasher.core.operations.ConnectionSession
import com.example.otgfastbootflasher.core.transport.BulkTransport
import com.example.otgfastbootflasher.core.transport.TransportDisconnectedException
import com.example.otgfastbootflasher.core.transport.TransportTimeoutException
import java.io.ByteArrayOutputStream

/**
 * A scriptable in-memory Fastboot device. It speaks the real wire protocol (INFO/OKAY/FAIL/DATA packets), records every
 * command it receives, and can be told to fail, time out, send garbage or disconnect at chosen moments.
 */
class FakeFastbootDevice(vars: Map<String, String> = DEFAULT_VARS) : BulkTransport, ConnectionSession {
    val vars: MutableMap<String, String> = vars.toMutableMap()

    /** Every command string received, in order (download payload bytes are not listed). */
    val commands = mutableListOf<String>()
    /** Partition -> bytes that were flashed. */
    val flashed = mutableMapOf<String, ByteArray>()
    /** Every successful flash, in order: partition and the bytes of that download (for multi-piece flashes). */
    val flashLog = mutableListOf<Pair<String, ByteArray>>()
    /** Every completed download payload, in order, whether or not a `flash:` followed (the cable test never flashes). */
    val downloads = mutableListOf<ByteArray>()
    val downloadWriteLengths = mutableListOf<Int>()
    /** Logical partition name -> current size in bytes inside simulated `super`. */
    val logicalPartitions = mutableMapOf<String, Long>()
    /** Fail every `flash:` command from this 0-based count onwards (-1 = never). */
    var failFlashFromCount: Int = -1
    /** Drop off the bus right after answering the n-th (0-based) successful `flash:` command (-1 = never). */
    var dropAfterFlashNumber: Int = -1
    private var flashCount = 0

    // ---- behaviours
    var failFlash: String? = null
    var failErase: String? = null
    var failUnlock: String? = null
    var failReboot: String? = null
    var failLogicalCommand: String? = null
    /** When true, `delete-logical-partition:<name>` replies FAIL "Could not find partition" if `<name>` is not in [logicalPartitions]. */
    var failDeleteWhenMissingLogicalPartition = false
    /** `flashing unlock` answers OKAY but the device keeps reporting `unlocked: no`. */
    var unlockDoesNotTakeEffect = false
    /** Disconnect when a command starting with this prefix arrives (before answering). */
    var disconnectOnCommandPrefix: String? = null
    /** Disconnect right after the whole download payload was received (before `flash:` arrives). */
    var disconnectAfterDownload = false
    /** Answer this command prefix with garbage instead of a valid packet. */
    var garbageForCommandPrefix: String? = null
    /** Never answer this command prefix (the host sees a timeout). */
    var silentForCommandPrefix: String? = null
    /** How `getvar:all` answers: "normal", "empty" (OKAY only), "fail" (FAIL text) or "nospace" (`INFOkey:value`). */
    var getvarAllStyle: String = "normal"
    /** After this many getvar:product answers, report [flipProductTo] instead. */
    var flipProductAfter: Int = -1
    var flipProductTo: String = "other"
    var rebootLeavesBusOpen = false
    /** `getvar:all` lists this as the product while `getvar:product` still answers the real one. */
    var getvarAllProductOverride: String? = null
    /** If set, the device reports DATA with this length instead of the requested one. */
    var dataLengthOverride: Long? = null

    // ---- state
    private var productAnswers = 0
    private val outgoing = ArrayDeque<ByteArray>()
    private var downloadExpected = -1L
    private val downloadBuf = ByteArrayOutputStream()
    private var downloaded: ByteArray? = null
    @Volatile private var connected = true
    private var dropAfterNextRead = false

    override var sessionId: Long = 1
    override val isConnected: Boolean get() = connected

    fun disconnect() { connected = false }

    // ---- BulkTransport
    override fun write(data: ByteArray, offset: Int, length: Int, timeoutMs: Int) {
        if (!connected) throw TransportDisconnectedException("fake device is gone")
        if (downloadExpected >= 0) {
            downloadWriteLengths += length
            downloadBuf.write(data, offset, length)
            if (downloadBuf.size().toLong() >= downloadExpected) {
                downloaded = downloadBuf.toByteArray()
                downloads += downloaded!!
                downloadExpected = -1
                downloadBuf.reset()
                if (disconnectAfterDownload) { connected = false; return }
                outgoing.addLast("OKAY".toByteArray())
            }
            return
        }
        handle(String(data, offset, length, Charsets.US_ASCII))
    }

    override fun read(buffer: ByteArray, timeoutMs: Int): Int {
        if (outgoing.isEmpty()) {
            if (!connected) throw TransportDisconnectedException("fake device is gone")
            throw TransportTimeoutException("no data from fake device")
        }
        val pkt = outgoing.removeFirst()
        System.arraycopy(pkt, 0, buffer, 0, minOf(pkt.size, buffer.size))
        if (dropAfterNextRead && outgoing.isEmpty()) { connected = false; dropAfterNextRead = false }
        return minOf(pkt.size, buffer.size)
    }

    override fun close() { connected = false }

    // ---- protocol
    private fun reply(s: String) = outgoing.addLast(s.toByteArray(Charsets.UTF_8))

    private fun handle(cmd: String) {
        commands += cmd
        disconnectOnCommandPrefix?.let { if (cmd.startsWith(it)) { connected = false; return } }
        garbageForCommandPrefix?.let { if (cmd.startsWith(it)) { outgoing.addLast(byteArrayOf(1, 2, 3)); return } }
        silentForCommandPrefix?.let { if (cmd.startsWith(it)) return }
        when {
            cmd == "getvar:all" && getvarAllStyle == "empty" -> reply("OKAY")
            cmd == "getvar:all" && getvarAllStyle == "fail" -> reply("FAILnot supported here")
            cmd == "getvar:all" && getvarAllStyle == "nospace" -> {
                vars.forEach { (k, v) -> reply("INFO$k:$v") }
                reply("OKAY")
            }
            cmd == "getvar:all" -> {
                vars.forEach { (k, v) -> reply("INFO$k: ${if (k == "product" && getvarAllProductOverride != null) getvarAllProductOverride else v}") }
                reply("OKAY")
            }
            cmd.startsWith("getvar:") -> {
                val name = cmd.removePrefix("getvar:")
                var value = vars[name]
                if (name == "product" && value != null) {
                    productAnswers++
                    if (flipProductAfter in 0 until productAnswers) value = flipProductTo
                }
                if (value == null) reply("FAILunknown variable") else reply("OKAY$value")
            }
            cmd.startsWith("download:") -> {
                val size = cmd.removePrefix("download:").toLong(16)
                downloadExpected = size
                downloadBuf.reset()
                reply("DATA%08x".format(dataLengthOverride ?: size))
            }
            cmd.startsWith("flash:") -> {
                val part = cmd.removePrefix("flash:")
                val data = downloaded
                val nth = flashCount++
                when {
                    failFlashFromCount in 0..nth -> reply("FAILsimulated write failure")
                    failFlash != null -> reply("FAIL$failFlash")
                    data == null -> reply("FAILno data downloaded")
                    else -> { flashed[part] = data; flashLog += part to data; reply("INFOwriting $part"); reply("OKAY"); if (nth == dropAfterFlashNumber) dropAfterNextRead = true }
                }
                downloaded = null
            }
            cmd.startsWith("delete-logical-partition:") -> {
                val part = cmd.removePrefix("delete-logical-partition:")
                when {
                    failLogicalCommand != null -> reply("FAIL$failLogicalCommand")
                    failDeleteWhenMissingLogicalPartition && part !in logicalPartitions ->
                        reply("FAILCould not find partition: $part")
                    else -> {
                        logicalPartitions.remove(part)
                        reply("OKAY")
                    }
                }
            }
            cmd.startsWith("create-logical-partition:") -> {
                val rest = cmd.removePrefix("create-logical-partition:")
                val idx = rest.lastIndexOf(':')
                val part = if (idx > 0) rest.substring(0, idx) else rest
                val size = if (idx > 0) rest.substring(idx + 1).toLongOrNull() ?: -1L else -1L
                when {
                    failLogicalCommand != null -> reply("FAIL$failLogicalCommand")
                    size <= 0L -> reply("FAILinvalid size")
                    part in logicalPartitions -> reply("FAILPartition $part already exists")
                    else -> {
                        logicalPartitions[part] = size
                        reply("OKAY")
                    }
                }
            }
            cmd.startsWith("resize-logical-partition:") -> {
                val rest = cmd.removePrefix("resize-logical-partition:")
                val idx = rest.lastIndexOf(':')
                val part = if (idx > 0) rest.substring(0, idx) else rest
                val size = if (idx > 0) rest.substring(idx + 1).toLongOrNull() ?: -1L else -1L
                when {
                    failLogicalCommand != null -> reply("FAIL$failLogicalCommand")
                    size < 0L -> reply("FAILinvalid size")
                    part !in logicalPartitions -> reply("FAILCould not find partition: $part")
                    else -> {
                        logicalPartitions[part] = size
                        reply("OKAY")
                    }
                }
            }
            cmd.startsWith("erase:") -> if (failErase != null) reply("FAIL$failErase") else reply("OKAY")
            cmd == "flashing unlock" -> when {
                failUnlock != null -> reply("FAIL$failUnlock")
                else -> { if (!unlockDoesNotTakeEffect) vars["unlocked"] = "yes"; reply("OKAY") }
            }
            cmd.startsWith("set_active:") -> { vars["current-slot"] = cmd.removePrefix("set_active:"); reply("OKAY") }
            cmd == "reboot" || cmd == "reboot-bootloader" || cmd == "reboot-fastboot" || cmd == "reboot-recovery" -> {
                if (failReboot != null) reply("FAIL$failReboot") else {
                    reply("OKAY")
                    if (!rebootLeavesBusOpen) dropAfterNextRead = true
                }
            }
            else -> reply("FAILunknown command")
        }
    }

    val destructiveCommands: List<String>
        get() = commands.filter {
            it.startsWith("download:") ||
                it.startsWith("flash:") ||
                it.startsWith("delete-logical-partition:") ||
                it.startsWith("create-logical-partition:") ||
                it.startsWith("resize-logical-partition:") ||
                it.startsWith("erase:") ||
                it == "flashing unlock" ||
                it.startsWith("set_active:")
        }

    companion object {
        val DEFAULT_VARS = mapOf(
            "product" to "testprod",
            "variant" to "TV1",
            "serialno" to "ABC123456789",
            "is-userspace" to "no",
            "unlocked" to "no",
            "current-slot" to "a",
            "slot-count" to "2",
            "max-download-size" to "0x10000000",
            "version-bootloader" to "BL-1.0",
        )
    }
}
