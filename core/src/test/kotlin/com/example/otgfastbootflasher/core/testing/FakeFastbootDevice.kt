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
            downloadBuf.write(data, offset, length)
            if (downloadBuf.size().toLong() >= downloadExpected) {
                downloaded = downloadBuf.toByteArray()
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
        get() = commands.filter { it.startsWith("download:") || it.startsWith("flash:") || it.startsWith("erase:") || it == "flashing unlock" || it.startsWith("set_active:") }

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
