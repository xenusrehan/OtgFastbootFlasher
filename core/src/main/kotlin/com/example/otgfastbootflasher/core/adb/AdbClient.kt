package com.example.otgfastbootflasher.core.adb

import com.example.otgfastbootflasher.core.operations.RebootTarget
import com.example.otgfastbootflasher.core.transport.BulkTransport
import com.example.otgfastbootflasher.core.transport.TransportDisconnectedException
import com.example.otgfastbootflasher.core.transport.TransportException
import com.example.otgfastbootflasher.core.transport.TransportTimeoutException

/** The connection state announced by the device's `CNXN` banner prefix (`<state>::<props>`). */
enum class AdbConnectionState {
    /** Standard Android OS (`device::`). */
    DEVICE,
    /** Recovery mode ADB (`recovery::`). */
    RECOVERY,
    /** Recovery ADB sideload mode (`sideload::`). */
    SIDELOAD,
    /** Rescue party / minadbd rescue mode (`rescue::`). */
    RESCUE,
    /** Unrecognised or missing state prefix. */
    UNKNOWN,
}

sealed class AdbConnectResult {
    /** Authorised and connected. [properties] come from the device's own CNXN banner. */
    data class Connected(val banner: String, val properties: Map<String, String>) : AdbConnectResult() {
        val state: AdbConnectionState get() = AdbClient.parseState(banner)
        val isRecoveryOrSideload: Boolean
            get() = state == AdbConnectionState.RECOVERY || state == AdbConnectionState.SIDELOAD || state == AdbConnectionState.RESCUE
    }

    /** The device has not authorised this host key. The user must tap "Allow" on the phone; the app never does it for them. */
    data class Unauthorized(val reason: String) : AdbConnectResult()

    data class Failed(val reason: String) : AdbConnectResult()
}

sealed class AdbRebootResult {
    /** The device accepted the request (OKAY/CLSE). It will drop off the bus; that is not awaited here. */
    data object Accepted : AdbRebootResult()
    /** The connection dropped before any reply: usually a reboot, but not confirmed. */
    data object Unconfirmed : AdbRebootResult()
    data class Failed(val reason: String) : AdbRebootResult()
}

/**
 * Minimal ADB host over USB: connect with the standard AUTH handshake, run read-only property queries and request reboots.
 * It does not push arbitrary files, install APKs or open interactive shells. Recovery sideload transfers are handled by
 * [AdbSideloadClient] under [com.example.otgfastbootflasher.core.operations.SideloadEngine].
 */
class AdbClient(
    transport: BulkTransport,
    private val keys: AdbKeyProvider,
    private val config: Config = Config(),
) {
    data class Config(
        val readTimeoutMs: Int = 5_000,
        /** How long to wait for the user to tap "Allow" on the phone after the public key was offered. */
        val userApprovalTimeoutMs: Int = 30_000,
        val maxOutputBytes: Int = 1 shl 20,
    )

    internal val conn = AdbConnection(transport)
    private var nextLocalId = 1

    val isConnected: Boolean get() = conn.isConnected

    var negotiatedMaxPayload: Int = AdbProtocol.MAX_PAYLOAD
        private set

    var lastBanner: String? = null
        private set

    var lastBannerProperties: Map<String, String> = emptyMap()
        private set

    var connectionState: AdbConnectionState = AdbConnectionState.UNKNOWN
        private set

    internal fun allocateLocalId(): Int = nextLocalId++

    fun connect(): AdbConnectResult {
        try {
            conn.send(AdbMessage(AdbProtocol.A_CNXN, AdbProtocol.A_VERSION, AdbProtocol.MAX_PAYLOAD, "host::\u0000".toByteArray()))
            var signed = false
            var offeredKey = false
            while (true) {
                val timeout = if (offeredKey) config.userApprovalTimeoutMs else config.readTimeoutMs
                val m = try {
                    conn.receive(timeout)
                } catch (e: TransportTimeoutException) {
                    return if (offeredKey) AdbConnectResult.Unauthorized("No approval was given on the phone (waited ${timeout / 1000}s). Unlock the phone and tap \"Allow\" in the USB debugging dialog.")
                    else AdbConnectResult.Failed("The device did not answer")
                }
                when (m.command) {
                    AdbProtocol.A_CNXN -> {
                        val banner = String(m.payload, Charsets.UTF_8).trimEnd('\u0000')
                        val parsedProps = parseBanner(banner)
                        if (m.arg1 in 4096..AdbProtocol.MAX_PAYLOAD) {
                            negotiatedMaxPayload = m.arg1
                        }
                        lastBanner = banner
                        lastBannerProperties = parsedProps
                        connectionState = parseState(banner)
                        return AdbConnectResult.Connected(banner, parsedProps)
                    }
                    AdbProtocol.A_AUTH -> {
                        if (m.arg0 != AdbProtocol.AUTH_TOKEN) return AdbConnectResult.Failed("Unexpected AUTH type ${m.arg0}")
                        if (m.payload.size != 20) return AdbConnectResult.Failed("Unexpected AUTH token size ${m.payload.size}")
                        when {
                            !signed -> {
                                signed = true
                                conn.send(AdbMessage(AdbProtocol.A_AUTH, AdbProtocol.AUTH_SIGNATURE, 0, keys.signToken(m.payload)))
                            }
                            !offeredKey -> {
                                offeredKey = true
                                conn.send(AdbMessage(AdbProtocol.A_AUTH, AdbProtocol.AUTH_RSAPUBLICKEY, 0, keys.publicKeyPayload()))
                            }
                            else -> return AdbConnectResult.Unauthorized("The device rejected the key. Revoke USB debugging authorisations on the phone and try again.")
                        }
                    }
                    else -> return AdbConnectResult.Failed("Unexpected ${AdbProtocol.name(m.command)} during connection setup")
                }
            }
        } catch (e: TransportException) {
            return AdbConnectResult.Failed("USB error: ${e.message}")
        } catch (e: AdbProtocolException) {
            return AdbConnectResult.Failed("Protocol error: ${e.message}")
        }
    }

    /** Reads one `ro.*` system property. Only read-only properties are accepted. */
    fun getReadOnlyProperty(name: String): String? {
        require(RO_PROP.matches(name)) { "Only ro.* properties can be queried" }
        val out = runService("shell:getprop $name").replace("\r\n", "\n").trim()
        return out.ifEmpty { null }
    }

    /** Reads the fixed set of identity-related properties used for diagnostics. */
    fun readDiagnosticProperties(): Map<String, String> =
        DIAGNOSTIC_PROPERTIES.mapNotNull { p -> getReadOnlyProperty(p)?.let { p to it } }.toMap()

    fun reboot(target: RebootTarget): AdbRebootResult {
        val service = when (target) {
            RebootTarget.NORMAL -> "reboot:"
            RebootTarget.BOOTLOADER -> "reboot:bootloader"
            RebootTarget.FASTBOOTD -> "reboot:fastboot"
            RebootTarget.RECOVERY -> "reboot:recovery"
            RebootTarget.SIDELOAD -> "reboot:sideload"
        }
        return try {
            runService(service)
            AdbRebootResult.Accepted
        } catch (e: TransportDisconnectedException) {
            AdbRebootResult.Unconfirmed
        } catch (e: TransportException) {
            AdbRebootResult.Failed("USB error: ${e.message}")
        } catch (e: AdbProtocolException) {
            AdbRebootResult.Failed("Protocol error: ${e.message}")
        }
    }

    /** Opens one service stream, collects its output until the device closes it. */
    private fun runService(service: String): String {
        val local = nextLocalId++
        conn.send(AdbMessage(AdbProtocol.A_OPEN, local, 0, (service + "\u0000").toByteArray()))
        var remote = -1
        val out = java.io.ByteArrayOutputStream()
        while (true) {
            val m = conn.receive(config.readTimeoutMs)
            when (m.command) {
                AdbProtocol.A_OKAY -> {
                    if (m.arg1 != local) throw AdbProtocolException("OKAY for a stream we did not open")
                    remote = m.arg0
                }
                AdbProtocol.A_WRTE -> {
                    if (m.arg1 != local) throw AdbProtocolException("WRTE for a stream we did not open")
                    if (out.size() + m.payload.size > config.maxOutputBytes) throw AdbProtocolException("Service output too large")
                    out.write(m.payload)
                    conn.send(AdbMessage(AdbProtocol.A_OKAY, local, m.arg0))
                }
                AdbProtocol.A_CLSE -> {
                    // A CLSE before any OKAY means the device refused to open the service (e.g. unauthorised).
                    if (remote == -1) throw AdbProtocolException("The device refused the request '${service.substringBefore(' ')}'")
                    conn.send(AdbMessage(AdbProtocol.A_CLSE, local, remote))
                    return String(out.toByteArray(), Charsets.UTF_8)
                }
                else -> throw AdbProtocolException("Unexpected ${AdbProtocol.name(m.command)} while running a service")
            }
        }
    }

    companion object {
        private val RO_PROP = Regex("ro\\.[A-Za-z0-9_.\\-]{1,80}")

        /** Properties that help a person judge which device they have. They are information, never an authorisation. */
        val DIAGNOSTIC_PROPERTIES = listOf(
            "ro.product.model", "ro.product.device", "ro.product.name", "ro.product.board",
            "ro.board.platform", "ro.hardware", "ro.boot.hardware.sku", "ro.build.version.release",
        )

        /** Parses the connection state prefix before `::` in an ADB `CNXN` banner. */
        fun parseState(banner: String): AdbConnectionState =
            when (banner.substringBefore("::", "").trim().lowercase()) {
                "device" -> AdbConnectionState.DEVICE
                "recovery" -> AdbConnectionState.RECOVERY
                "sideload" -> AdbConnectionState.SIDELOAD
                "rescue" -> AdbConnectionState.RESCUE
                else -> AdbConnectionState.UNKNOWN
            }

        /** `device::ro.product.name=x;ro.product.model=y;features=...` */
        fun parseBanner(banner: String): Map<String, String> {
            val body = banner.substringAfter("::", "")
            return body.split(';').mapNotNull { kv ->
                val i = kv.indexOf('=')
                if (i <= 0) null else kv.substring(0, i) to kv.substring(i + 1)
            }.toMap()
        }
    }
}
