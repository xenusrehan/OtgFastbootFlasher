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
    /**
     * The device acknowledged this reboot request (it sent OKAY for the stream we opened). It then drops off the bus,
     * which is expected and not treated as a problem.
     */
    data object Accepted : AdbRebootResult()
    /**
     * The request was sent but the device never acknowledged it (the connection dropped or went quiet first). This is
     * usually a reboot already under way, but it is not confirmed. It is NOT a failure.
     */
    data object Unconfirmed : AdbRebootResult()
    /** Definite failure: the request could not be sent, or the device explicitly refused it. */
    data class Failed(val reason: String) : AdbRebootResult()
}

/** How far one service request got, so callers can tell "never sent" from "sent, then the device went away". */
internal class ServiceProgress {
    /** The A_OPEN message was written to the device. */
    var requestSent = false
    /** The device answered OKAY for the stream we opened. */
    var acknowledged = false
    /** The device answered CLSE for the stream we opened before any OKAY: it refused the service. */
    var refused = false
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
        val progress = ServiceProgress()
        return try {
            runService(service, progress)
            AdbRebootResult.Accepted
        } catch (e: Exception) {
            // A reboot makes the phone drop off the bus, so what matters is how far THIS request got, not what error
            // ended the conversation. Only definite failures are reported as failures.
            when {
                e is TransportException && !progress.requestSent -> AdbRebootResult.Failed("USB error before the request was sent: ${e.message}")
                progress.acknowledged -> AdbRebootResult.Accepted
                progress.refused -> AdbRebootResult.Failed("The phone refused the reboot request")
                e is TransportException || e is AdbProtocolException -> AdbRebootResult.Unconfirmed
                else -> throw e
            }
        }
    }

    /** Lists packages using only fixed, safe `pm list packages` flags. */
    fun listPackages(flag: String = ""): Set<String> {
        require(flag in ALLOWED_PM_LIST_FLAGS) { "Unsupported pm list flag '$flag'" }
        val cmd = if (flag.isEmpty()) "shell:pm list packages" else "shell:pm list packages $flag"
        return AdbDebloaterCatalog.parsePackageList(runService(cmd))
    }

    /**
     * Queries installed, disabled, uninstalled-for-user-0, and system packages via ADB and enriches each
     * entry with common app name, vendor, and safety tier from [AdbDebloaterCatalog].
     */
    fun listInstalledApps(): List<InstalledAppEntry> {
        val allIncludingUninstalled = listPackages("-u")
        val currentlyInstalled = listPackages("")
        val disabled = listPackages("-d")
        val systemApps = listPackages("-s")
        val union = allIncludingUninstalled + currentlyInstalled + disabled
        return union.map { pkg ->
            val info = AdbDebloaterCatalog.lookup(pkg)
            val state = when {
                pkg !in currentlyInstalled -> PackageInstallState.UNINSTALLED
                pkg in disabled -> PackageInstallState.DISABLED
                else -> PackageInstallState.ENABLED
            }
            InstalledAppEntry(
                packageName = pkg,
                appName = info.appName,
                vendor = info.vendor,
                safety = info.safety,
                description = info.description,
                state = state,
                isSystemApp = pkg in systemApps,
            )
        }.sortedWith(compareBy<InstalledAppEntry> { it.safety.sortRank }.thenBy { it.appName.lowercase() }.thenBy { it.packageName })
    }

    /** Reversible user-0 uninstall (`pm uninstall -k --user 0 <pkg>`). Never modifies `/system`. */
    fun uninstallPackageForUser0(packageName: String): AdbPackageOpResult {
        require(AdbDebloaterCatalog.isValidPackageName(packageName)) { "Invalid package name '$packageName'" }
        return runPackageCommand("shell:pm uninstall -k --user 0 $packageName")
    }

    /** Disables a package for user 0 (`pm disable-user --user 0 <pkg>`). */
    fun disablePackageForUser0(packageName: String): AdbPackageOpResult {
        require(AdbDebloaterCatalog.isValidPackageName(packageName)) { "Invalid package name '$packageName'" }
        return runPackageCommand("shell:pm disable-user --user 0 $packageName")
    }

    /** Restores a previously uninstalled or disabled system package for user 0. */
    fun restorePackageForUser0(packageName: String): AdbPackageOpResult {
        require(AdbDebloaterCatalog.isValidPackageName(packageName)) { "Invalid package name '$packageName'" }
        val r1 = runPackageCommand("shell:cmd package install-existing $packageName")
        val r2 = runPackageCommand("shell:pm enable $packageName")
        return when {
            r1 is AdbPackageOpResult.Succeeded -> r1
            r2 is AdbPackageOpResult.Succeeded -> r2
            else -> r1
        }
    }

    /** Runs a single ADB service string for the opt-in Command Terminal (e.g. `shell:...` or `reboot:...`). */
    fun runTerminalService(service: String): String = runService(service).replace("\r\n", "\n")

    private fun runPackageCommand(service: String): AdbPackageOpResult {
        return try {
            val out = runService(service).replace("\r\n", "\n").trim()
            val lower = out.lowercase()
            val ok = lower.contains("success") || lower.contains("installed for user") || lower.contains("new state:")
            if (ok) AdbPackageOpResult.Succeeded(out.ifEmpty { "Success" })
            else AdbPackageOpResult.Failed(out.ifEmpty { "Device returned an empty response" })
        } catch (e: Exception) {
            AdbPackageOpResult.Failed(e.message ?: e.javaClass.simpleName)
        }
    }

    /**
     * Opens one service stream and collects its output until the device closes it.
     *
     * Messages that belong to some OTHER stream are leftovers of earlier requests that were abandoned (refused, timed
     * out or failed). They are skipped, never mistaken for the answer to this request; before this guard one abandoned
     * request made the next one fail with "OKAY/WRTE for a stream we did not open" even though the device had accepted it.
     */
    private fun runService(service: String, progress: ServiceProgress = ServiceProgress()): String {
        val local = nextLocalId++
        conn.send(AdbMessage(AdbProtocol.A_OPEN, local, 0, (service + "\u0000").toByteArray()))
        progress.requestSent = true
        var remote = -1
        var skipped = 0
        val out = java.io.ByteArrayOutputStream()
        while (true) {
            val m = conn.receive(config.readTimeoutMs)
            val streamMessage = m.command == AdbProtocol.A_OKAY || m.command == AdbProtocol.A_WRTE || m.command == AdbProtocol.A_CLSE
            if (streamMessage && m.arg1 != local) {
                if (++skipped > MAX_SKIPPED_MESSAGES) throw AdbProtocolException("Too many messages for other streams while running '${service.substringBefore(' ')}'")
                // Tell the device we are no longer interested in that old stream so it stops writing to it. This is a
                // courtesy only: if the phone is already restarting the send can fail, and that must not throw away the
                // real answer to this request that may still be waiting to be read.
                if (m.command == AdbProtocol.A_WRTE) {
                    try {
                        conn.send(AdbMessage(AdbProtocol.A_CLSE, m.arg1, m.arg0))
                    } catch (_: TransportException) {
                        // ignored on purpose; the next receive() reports a genuinely lost connection
                    }
                }
                continue
            }
            when (m.command) {
                AdbProtocol.A_OKAY -> {
                    remote = m.arg0
                    progress.acknowledged = true
                }
                AdbProtocol.A_WRTE -> {
                    if (out.size() + m.payload.size > config.maxOutputBytes) throw AdbProtocolException("Service output too large")
                    out.write(m.payload)
                    conn.send(AdbMessage(AdbProtocol.A_OKAY, local, m.arg0))
                }
                AdbProtocol.A_CLSE -> {
                    // A CLSE for our stream before any OKAY means the device refused to open the service (e.g. unauthorised).
                    if (remote == -1) {
                        progress.refused = true
                        throw AdbProtocolException("The device refused the request '${service.substringBefore(' ')}'")
                    }
                    conn.send(AdbMessage(AdbProtocol.A_CLSE, local, remote))
                    return String(out.toByteArray(), Charsets.UTF_8)
                }
                else -> throw AdbProtocolException("Unexpected ${AdbProtocol.name(m.command)} while running a service")
            }
        }
    }

    companion object {
        private val ALLOWED_PM_LIST_FLAGS = setOf("", "-u", "-d", "-s", "-e", "-3")
        private val RO_PROP = Regex("ro\\.[A-Za-z0-9_.\\-]{1,80}")

        /** Upper bound on leftover messages skipped per request, so a misbehaving device cannot keep us looping. */
        private const val MAX_SKIPPED_MESSAGES = 64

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
