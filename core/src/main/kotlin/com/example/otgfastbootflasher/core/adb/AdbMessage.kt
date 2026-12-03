package com.example.otgfastbootflasher.core.adb

import com.example.otgfastbootflasher.core.transport.BulkTransport
import java.nio.ByteBuffer
import java.nio.ByteOrder

class AdbProtocolException(message: String) : Exception(message)

class AdbMessage(val command: Int, val arg0: Int, val arg1: Int, val payload: ByteArray = ByteArray(0)) {
    override fun toString() = "AdbMessage(${AdbProtocol.name(command)}, arg0=$arg0, arg1=$arg1, payload=${payload.size}B)"
}

/** Constants and framing for the ADB wire protocol (system/core/adb/protocol.txt). */
object AdbProtocol {
    const val A_SYNC = 0x434e5953
    const val A_CNXN = 0x4e584e43
    const val A_AUTH = 0x48545541
    const val A_OPEN = 0x4e45504f
    const val A_OKAY = 0x59414b4f
    const val A_CLSE = 0x45534c43
    const val A_WRTE = 0x45545257

    const val A_VERSION = 0x01000001
    /** Largest payload we are willing to accept or announce. */
    const val MAX_PAYLOAD = 256 * 1024
    const val HEADER_SIZE = 24

    const val AUTH_TOKEN = 1
    const val AUTH_SIGNATURE = 2
    const val AUTH_RSAPUBLICKEY = 3

    fun name(command: Int): String = when (command) {
        A_SYNC -> "SYNC"; A_CNXN -> "CNXN"; A_AUTH -> "AUTH"; A_OPEN -> "OPEN"; A_OKAY -> "OKAY"; A_CLSE -> "CLSE"; A_WRTE -> "WRTE"
        else -> "0x%08x".format(command)
    }

    fun checksum(payload: ByteArray): Int {
        var sum = 0
        for (b in payload) sum += b.toInt() and 0xFF
        return sum
    }

    fun encodeHeader(m: AdbMessage): ByteArray =
        ByteBuffer.allocate(HEADER_SIZE).order(ByteOrder.LITTLE_ENDIAN)
            .putInt(m.command).putInt(m.arg0).putInt(m.arg1)
            .putInt(m.payload.size).putInt(checksum(m.payload)).putInt(m.command xor -1)
            .array()

    class Header(val command: Int, val arg0: Int, val arg1: Int, val length: Int, val checksum: Int)

    fun decodeHeader(bytes: ByteArray): Header {
        if (bytes.size != HEADER_SIZE) throw AdbProtocolException("Bad header size ${bytes.size}")
        val b = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        val command = b.int; val arg0 = b.int; val arg1 = b.int; val length = b.int; val check = b.int; val magic = b.int
        if (magic != (command xor -1)) throw AdbProtocolException("Bad ADB magic")
        if (length < 0 || length > MAX_PAYLOAD) throw AdbProtocolException("Bad ADB payload length $length")
        return Header(command, arg0, arg1, length, check)
    }
}

/** Sends and receives whole ADB messages over a [BulkTransport]. */
class AdbConnection(private val transport: BulkTransport, private val writeTimeoutMs: Int = 5_000) {
    val isConnected: Boolean get() = transport.isConnected

    fun send(m: AdbMessage) {
        val header = AdbProtocol.encodeHeader(m)
        transport.write(header, 0, header.size, writeTimeoutMs)
        if (m.payload.isNotEmpty()) transport.write(m.payload, 0, m.payload.size, writeTimeoutMs)
    }

    fun receive(timeoutMs: Int): AdbMessage {
        val h = AdbProtocol.decodeHeader(readFully(AdbProtocol.HEADER_SIZE, timeoutMs))
        val payload = if (h.length == 0) ByteArray(0) else readFully(h.length, timeoutMs)
        if (h.length > 0 && AdbProtocol.checksum(payload) != h.checksum && h.checksum != 0) {
            throw AdbProtocolException("ADB payload checksum mismatch")
        }
        return AdbMessage(h.command, h.arg0, h.arg1, payload)
    }

    private fun readFully(n: Int, timeoutMs: Int): ByteArray {
        val out = ByteArray(n)
        var got = 0
        while (got < n) {
            val chunk = ByteArray(n - got)
            val r = transport.read(chunk, timeoutMs)
            if (r > chunk.size) throw AdbProtocolException("Transport returned more bytes than requested")
            System.arraycopy(chunk, 0, out, got, r)
            got += r
        }
        return out
    }
}
