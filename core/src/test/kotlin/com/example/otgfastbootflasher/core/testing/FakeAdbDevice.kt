package com.example.otgfastbootflasher.core.testing

import com.example.otgfastbootflasher.core.adb.AdbMessage
import com.example.otgfastbootflasher.core.adb.AdbProtocol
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
 * A fake adbd. It really verifies the host's AUTH signature against the authorised public key, and only trusts a new
 * key if [userTapsAllow] is set (modelling the "Allow USB debugging?" dialog on the phone).
 */
class FakeAdbDevice(
    private val props: Map<String, String> = mapOf("ro.product.model" to "TestPhone", "ro.product.device" to "testdev"),
    /** X.509 public key already authorised, or null for a phone that has never seen this host. */
    var authorisedPublicKey: ByteArray? = null,
    var userTapsAllow: Boolean = false,
    var requireAuth: Boolean = true,
) : BulkTransport {
    private val outgoing = ArrayDeque<ByteArray>()
    private val inBuf = ByteArrayOutputStream()
    private var token = ByteArray(20) { (it * 7 + 3).toByte() }
    private var authenticated = !requireAuth
    @Volatile private var connected = true
    private var nextRemote = 100
    val received = mutableListOf<AdbMessage>()
    val services = mutableListOf<String>()
    var pendingKeyPayload: ByteArray? = null

    override val isConnected: Boolean get() = connected
    override fun close() { connected = false }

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

    private fun banner() = "device::" + props.entries.joinToString(";") { "${it.key}=${it.value}" } + ";features=shell_v2"

    private fun handle(m: AdbMessage) {
        received += m
        when (m.command) {
            AdbProtocol.A_CNXN -> if (authenticated) send(AdbProtocol.A_CNXN, AdbProtocol.A_VERSION, AdbProtocol.MAX_PAYLOAD, banner().toByteArray())
                                  else send(AdbProtocol.A_AUTH, AdbProtocol.AUTH_TOKEN, 0, token)
            AdbProtocol.A_AUTH -> when (m.arg0) {
                AdbProtocol.AUTH_SIGNATURE -> {
                    if (signatureValid(m.payload)) { authenticated = true; send(AdbProtocol.A_CNXN, AdbProtocol.A_VERSION, AdbProtocol.MAX_PAYLOAD, banner().toByteArray()) }
                    else send(AdbProtocol.A_AUTH, AdbProtocol.AUTH_TOKEN, 0, token)
                }
                AdbProtocol.AUTH_RSAPUBLICKEY -> {
                    pendingKeyPayload = m.payload
                    if (userTapsAllow) { authenticated = true; send(AdbProtocol.A_CNXN, AdbProtocol.A_VERSION, AdbProtocol.MAX_PAYLOAD, banner().toByteArray()) }
                    // otherwise: the dialog stays on screen and the host just waits
                }
            }
            AdbProtocol.A_OPEN -> {
                if (!authenticated) { send(AdbProtocol.A_CLSE, 0, m.arg0); return }
                val service = String(m.payload, Charsets.UTF_8).trimEnd('\u0000')
                services += service
                val remote = nextRemote++
                send(AdbProtocol.A_OKAY, remote, m.arg0)
                when {
                    service.startsWith("shell:getprop ") -> {
                        val v = props[service.removePrefix("shell:getprop ")].orEmpty()
                        send(AdbProtocol.A_WRTE, remote, m.arg0, "$v\r\n".toByteArray())
                    }
                    service.startsWith("reboot:") -> { connected = false; return }
                }
            }
            AdbProtocol.A_OKAY -> {
                // After the host acknowledged our WRTE, close the stream.
                send(AdbProtocol.A_CLSE, m.arg1, m.arg0)
            }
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
