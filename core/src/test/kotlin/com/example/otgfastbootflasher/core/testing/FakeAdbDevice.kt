package com.example.otgfastbootflasher.core.testing

import com.example.otgfastbootflasher.core.adb.AdbMessage
import com.example.otgfastbootflasher.core.adb.AdbProtocol
import com.example.otgfastbootflasher.core.operations.ConnectionSession
import com.example.otgfastbootflasher.core.transport.BulkTransport
import com.example.otgfastbootflasher.core.transport.TransportDisconnectedException
import com.example.otgfastbootflasher.core.transport.TransportTimeoutException
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.KeyFactory
import java.security.Signature
import java.security.spec.X509EncodedKeySpec

/**
 * A fake adbd / recovery minadbd. It verifies the host's AUTH signature against the authorised public key, only trusts
 * a new key if [userTapsAllow] is set, and supports both read-only `shell:getprop` / `reboot:` services and the
 * `sideload-host:<file_size>:<block_size>` recovery sideload protocol.
 */
class FakeAdbDevice(
    props: Map<String, String> = mapOf("ro.product.model" to "TestPhone", "ro.product.device" to "testdev"),
    /** X.509 public key already authorised, or null for a phone that has never seen this host. */
    var authorisedPublicKey: ByteArray? = null,
    var userTapsAllow: Boolean = false,
    var requireAuth: Boolean = true,
    /** Banner state prefix before `::`, e.g. `"device"`, `"recovery"`, `"sideload"`, `"rescue"`. */
    var statePrefix: String = "device",
    /** Negotiated max payload announced in CNXN (arg1). */
    var maxPayload: Int = AdbProtocol.MAX_PAYLOAD,
) : BulkTransport, ConnectionSession {
    val props: MutableMap<String, String> = props.toMutableMap()
    private val outgoing = ArrayDeque<ByteArray>()
    private val inBuf = ByteArrayOutputStream()
    private var token = ByteArray(20) { (it * 7 + 3).toByte() }
    private var authenticated = !requireAuth
    @Volatile private var connected = true
    private var nextRemote = 100
    val received = mutableListOf<AdbMessage>()
    val services = mutableListOf<String>()
    var pendingKeyPayload: ByteArray? = null

    // ---- sideload-host simulation state
    var refuseSideloadService: Boolean = false
    var sideloadFailReason: String? = null
    var sideloadInfoMessages: List<String> = emptyList()
    var closePrematurelyAfterBlocks: Int = -1
    var disconnectAfterSideloadBlocks: Int = -1
    var invalidBlockToRequest: Long? = null
    /** Custom block request sequence; when null, requests the last block first (like fuse_sideload EOCD) and then 0..N-1. */
    var customBlockRequestOrder: List<Int>? = null
    /** When true, every `shell:getprop` is refused with a CLSE before any OKAY (seen on a real phone). */
    var refuseGetprop: Boolean = false
    /** When false, a `reboot:` request makes the device vanish from the bus WITHOUT sending OKAY first. */
    var rebootAcknowledges: Boolean = true
    var flipGetpropDeviceAfter: Int = -1
    var flipGetpropDeviceTo: String = "swapped"
    private var getpropDeviceCount = 0

    private var activeSideload: SideloadSession? = null
    var sideloadReassembled: ByteArray? = null
        private set
    val requestedSideloadBlocks = mutableListOf<Int>()

    override var sessionId: Long = 1
    override val isConnected: Boolean get() = connected
    override fun close() { connected = false }
    fun disconnect() { connected = false }

    private class SideloadSession(
        val localId: Int,
        val remoteId: Int,
        val totalSize: Int,
        val blockSize: Int,
        val blockOrder: ArrayDeque<Int>,
        val infoQueue: ArrayDeque<String>,
    ) {
        val output = ByteArray(totalSize)
        var currentBlock: Int = -1
        var currentBlockExpectedBytes: Int = 0
        val currentBlockBuffer = ByteArrayOutputStream()
        var blocksCompleted: Int = 0
        var waitingForFinalAck: Boolean = false
    }

    override fun write(data: ByteArray, offset: Int, length: Int, timeoutMs: Int) {
        if (!connected) throw TransportDisconnectedException("gone")
        inBuf.write(data, offset, length)
        drain()
    }

    override fun read(buffer: ByteArray, timeoutMs: Int): Int {
        if (outgoing.isEmpty()) {
            if (!connected) throw TransportDisconnectedException("gone")
            throw TransportTimeoutException("no data")
        }
        val head = outgoing.removeFirst()
        val n = minOf(head.size, buffer.size)
        System.arraycopy(head, 0, buffer, 0, n)
        if (n < head.size) outgoing.addFirst(head.copyOfRange(n, head.size))
        return n
    }

    /** Queues a raw message for the host, e.g. a leftover reply belonging to an earlier, abandoned stream. */
    fun injectRaw(command: Int, a0: Int, a1: Int, payload: ByteArray = ByteArray(0)) = send(command, a0, a1, payload)

    private fun send(command: Int, a0: Int, a1: Int, payload: ByteArray = ByteArray(0)) {
        val m = AdbMessage(command, a0, a1, payload)
        outgoing.addLast(AdbProtocol.encodeHeader(m))
        if (payload.isNotEmpty()) outgoing.addLast(payload)
    }

    private fun drain() {
        while (true) {
            val bytes = inBuf.toByteArray()
            if (bytes.size < AdbProtocol.HEADER_SIZE) return
            val h = AdbProtocol.decodeHeader(bytes.copyOfRange(0, AdbProtocol.HEADER_SIZE))
            if (bytes.size < AdbProtocol.HEADER_SIZE + h.length) return
            val payload = bytes.copyOfRange(AdbProtocol.HEADER_SIZE, AdbProtocol.HEADER_SIZE + h.length)
            val rest = bytes.copyOfRange(AdbProtocol.HEADER_SIZE + h.length, bytes.size)
            inBuf.reset(); inBuf.write(rest)
            handle(AdbMessage(h.command, h.arg0, h.arg1, payload))
        }
    }

    private fun banner(): String {
        val body = props.entries.joinToString(";") { "${it.key}=${it.value}" }
        val suffix = if (body.isEmpty()) "features=shell_v2" else "$body;features=shell_v2"
        return "$statePrefix::$suffix"
    }

    private fun handle(m: AdbMessage) {
        received += m
        when (m.command) {
            AdbProtocol.A_CNXN -> if (authenticated) send(AdbProtocol.A_CNXN, AdbProtocol.A_VERSION, maxPayload, banner().toByteArray())
                                  else send(AdbProtocol.A_AUTH, AdbProtocol.AUTH_TOKEN, 0, token)
            AdbProtocol.A_AUTH -> when (m.arg0) {
                AdbProtocol.AUTH_SIGNATURE -> {
                    if (signatureValid(m.payload)) { authenticated = true; send(AdbProtocol.A_CNXN, AdbProtocol.A_VERSION, maxPayload, banner().toByteArray()) }
                    else send(AdbProtocol.A_AUTH, AdbProtocol.AUTH_TOKEN, 0, token)
                }
                AdbProtocol.AUTH_RSAPUBLICKEY -> {
                    pendingKeyPayload = m.payload
                    if (userTapsAllow) { authenticated = true; send(AdbProtocol.A_CNXN, AdbProtocol.A_VERSION, maxPayload, banner().toByteArray()) }
                    // otherwise: the dialog stays on screen and the host just waits
                }
            }
            AdbProtocol.A_OPEN -> {
                if (!authenticated) { send(AdbProtocol.A_CLSE, 0, m.arg0); return }
                val service = String(m.payload, Charsets.UTF_8).trimEnd('\u0000')
                services += service
                val remote = nextRemote++
                when {
                    service.startsWith("sideload-host:") -> {
                        if (refuseSideloadService || statePrefix != "sideload") {
                            send(AdbProtocol.A_CLSE, 0, m.arg0)
                            return
                        }
                        val parts = service.removePrefix("sideload-host:").split(':')
                        val totalSize = parts.getOrNull(0)?.toIntOrNull() ?: 0
                        val blockSize = parts.getOrNull(1)?.toIntOrNull() ?: 65536
                        val numBlocks = if (totalSize <= 0) 0 else (totalSize + blockSize - 1) / blockSize
                        val order = ArrayDeque<Int>()
                        val custom = customBlockRequestOrder
                        if (custom != null) {
                            order.addAll(custom)
                        } else if (numBlocks > 0) {
                            // Emulate fuse_sideload: read last block (ZIP EOCD) first, then 0..numBlocks-1.
                            if (numBlocks > 1) order.addLast(numBlocks - 1)
                            for (b in 0 until numBlocks) order.addLast(b)
                        }
                        val sess = SideloadSession(
                            localId = m.arg0,
                            remoteId = remote,
                            totalSize = totalSize,
                            blockSize = blockSize,
                            blockOrder = order,
                            infoQueue = ArrayDeque(sideloadInfoMessages),
                        )
                        activeSideload = sess
                        send(AdbProtocol.A_OKAY, remote, m.arg0)
                        advanceSideload(sess)
                    }
                    service.startsWith("shell:getprop ") -> {
                        if (refuseGetprop) {
                            send(AdbProtocol.A_CLSE, 0, m.arg0)
                            return
                        }
                        if (statePrefix == "sideload") {
                            // minadbd in sideload mode does not provide a shell service.
                            send(AdbProtocol.A_CLSE, 0, m.arg0)
                            return
                        }
                        send(AdbProtocol.A_OKAY, remote, m.arg0)
                        val propName = service.removePrefix("shell:getprop ")
                        var v = props[propName].orEmpty()
                        if (propName == "ro.product.device" && v.isNotEmpty()) {
                            getpropDeviceCount++
                            if (flipGetpropDeviceAfter in 1 until getpropDeviceCount) {
                                v = flipGetpropDeviceTo
                            }
                        }
                        send(AdbProtocol.A_WRTE, remote, m.arg0, "$v\r\n".toByteArray())
                    }
                    service.startsWith("reboot:") -> {
                        if (rebootAcknowledges) send(AdbProtocol.A_OKAY, remote, m.arg0)
                        connected = false
                        return
                    }
                    else -> {
                        send(AdbProtocol.A_CLSE, 0, m.arg0)
                    }
                }
            }
            AdbProtocol.A_WRTE -> {
                val sess = activeSideload
                if (sess != null && m.arg1 == sess.remoteId) {
                    send(AdbProtocol.A_OKAY, sess.remoteId, sess.localId)
                    sess.currentBlockBuffer.write(m.payload)
                    if (sess.currentBlockBuffer.size() >= sess.currentBlockExpectedBytes) {
                        val blockBytes = sess.currentBlockBuffer.toByteArray()
                        val dstOffset = sess.currentBlock * sess.blockSize
                        System.arraycopy(blockBytes, 0, sess.output, dstOffset, sess.currentBlockExpectedBytes)
                        sess.currentBlockBuffer.reset()
                        sess.blocksCompleted++
                        if (disconnectAfterSideloadBlocks in 1..sess.blocksCompleted) {
                            connected = false
                            return
                        }
                        if (closePrematurelyAfterBlocks in 1..sess.blocksCompleted) {
                            activeSideload = null
                            send(AdbProtocol.A_CLSE, sess.remoteId, sess.localId)
                            return
                        }
                        advanceSideload(sess)
                    }
                }
            }
            AdbProtocol.A_OKAY -> {
                val sess = activeSideload
                if (sess != null && m.arg1 == sess.remoteId) {
                    if (sess.waitingForFinalAck) {
                        activeSideload = null
                        send(AdbProtocol.A_CLSE, sess.remoteId, sess.localId)
                    }
                    return
                }
                // After the host acknowledged our normal service WRTE, close the stream.
                send(AdbProtocol.A_CLSE, m.arg1, m.arg0)
            }
            AdbProtocol.A_CLSE -> {
                val sess = activeSideload
                if (sess != null && m.arg1 == sess.remoteId) {
                    activeSideload = null
                }
            }
        }
    }

    private fun advanceSideload(sess: SideloadSession) {
        while (sess.infoQueue.isNotEmpty()) {
            val info = sess.infoQueue.removeFirst()
            send(AdbProtocol.A_WRTE, sess.remoteId, sess.localId, "UI_PRINT:$info".toByteArray(Charsets.UTF_8))
        }
        invalidBlockToRequest?.let { bad ->
            invalidBlockToRequest = null
            send(AdbProtocol.A_WRTE, sess.remoteId, sess.localId, "%08d".format(bad).toByteArray(Charsets.US_ASCII))
            return
        }
        if (sess.blockOrder.isNotEmpty()) {
            val nextBlock = sess.blockOrder.removeFirst()
            requestedSideloadBlocks += nextBlock
            sess.currentBlock = nextBlock
            val offset = nextBlock * sess.blockSize
            sess.currentBlockExpectedBytes = minOf(sess.blockSize, sess.totalSize - offset)
            sess.currentBlockBuffer.reset()
            val req = "%08d".format(nextBlock).toByteArray(Charsets.US_ASCII)
            send(AdbProtocol.A_WRTE, sess.remoteId, sess.localId, req)
            return
        }
        // All blocks have been transferred.
        val fail = sideloadFailReason
        if (fail != null) {
            sess.waitingForFinalAck = true
            val msg = if (fail == "FAILFAIL") "FAILFAIL" else "FAIL:$fail"
            send(AdbProtocol.A_WRTE, sess.remoteId, sess.localId, msg.toByteArray(Charsets.UTF_8))
        } else {
            sideloadReassembled = sess.output.copyOf()
            sess.waitingForFinalAck = true
            send(AdbProtocol.A_WRTE, sess.remoteId, sess.localId, "DONEDONE".toByteArray(Charsets.US_ASCII))
        }
    }

    private fun signatureValid(sig: ByteArray): Boolean {
        val pub = authorisedPublicKey ?: return false
        return try {
            val key = KeyFactory.getInstance("RSA").generatePublic(X509EncodedKeySpec(pub))
            val v = Signature.getInstance("NONEwithRSA")
            v.initVerify(key)
            v.update(byteArrayOf(0x30, 0x21, 0x30, 0x09, 0x06, 0x05, 0x2b, 0x0e, 0x03, 0x02, 0x1a, 0x05, 0x00, 0x04, 0x14))
            v.update(token)
            v.verify(sig)
        } catch (_: Exception) { false }
    }

    @Suppress("unused") private fun le(i: Int) = ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(i).array()
}
