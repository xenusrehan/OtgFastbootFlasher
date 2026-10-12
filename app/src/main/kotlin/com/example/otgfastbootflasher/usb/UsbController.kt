package com.example.otgfastbootflasher.usb

import android.app.Application
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbInterface
import android.hardware.usb.UsbManager
import androidx.core.content.ContextCompat
import com.example.otgfastbootflasher.core.usb.EndpointDescriptor
import com.example.otgfastbootflasher.core.usb.EndpointDirection
import com.example.otgfastbootflasher.core.usb.EndpointType
import com.example.otgfastbootflasher.core.usb.InterfaceDescriptor
import com.example.otgfastbootflasher.core.usb.InterfaceKind
import com.example.otgfastbootflasher.core.usb.UsbInterfaceSelector
import kotlinx.coroutines.suspendCancellableCoroutine
import java.util.concurrent.ConcurrentHashMap
import kotlin.coroutines.resume

/** A Fastboot or ADB interface found on an attached USB device. */
class UsbCandidate(
    val device: UsbDevice,
    val usbInterface: UsbInterface,
    val kind: InterfaceKind,
    val bulkInAddress: Int,
    val bulkOutAddress: Int,
) {
    val label: String
        get() = "${if (kind == InterfaceKind.FASTBOOT) "Fastboot" else "ADB"} - " +
            "%04x:%04x".format(device.vendorId, device.productId) + " (${device.deviceName})"
}

data class UsbScan(val candidates: List<UsbCandidate>, val notes: List<String>)

sealed class OpenResult {
    class Opened(val transport: UsbBulkTransport, val candidate: UsbCandidate) : OpenResult()
    class Failed(val reason: String) : OpenResult()
}

/** Device discovery, permission requests and attach/detach notifications for the USB host API. */
class UsbController(private val app: Application) {
    private val usbManager = app.getSystemService(Context.USB_SERVICE) as UsbManager
    private val permissionAction = "${app.packageName}.USB_PERMISSION"
    private val pendingPermission = ConcurrentHashMap<String, (Boolean) -> Unit>()

    /** Called on the main thread whenever something is attached or detached. */
    var onChanged: (() -> Unit)? = null
    /** Called on the main thread with the system name of a detached device. */
    var onDetached: ((String) -> Unit)? = null

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            when (intent.action) {
                permissionAction -> {
                    val device = intent.getParcelableExtraCompat(UsbManager.EXTRA_DEVICE)
                    val granted = intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false)
                    if (device != null) pendingPermission.remove(device.deviceName)?.invoke(granted)
                }
                UsbManager.ACTION_USB_DEVICE_ATTACHED -> onChanged?.invoke()
                UsbManager.ACTION_USB_DEVICE_DETACHED -> {
                    val device = intent.getParcelableExtraCompat(UsbManager.EXTRA_DEVICE)
                    if (device != null) onDetached?.invoke(device.deviceName)
                    onChanged?.invoke()
                }
            }
        }
    }

    fun start() {
        val filter = IntentFilter().apply {
            addAction(permissionAction)
            addAction(UsbManager.ACTION_USB_DEVICE_ATTACHED)
            addAction(UsbManager.ACTION_USB_DEVICE_DETACHED)
        }
        ContextCompat.registerReceiver(app, receiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
    }

    fun stop() {
        try { app.unregisterReceiver(receiver) } catch (_: IllegalArgumentException) { /* not registered */ }
    }

    /** Lists every Fastboot / ADB interface currently attached, using descriptors rather than assumed endpoint numbers. */
    fun scan(): UsbScan {
        val candidates = ArrayList<UsbCandidate>()
        val notes = ArrayList<String>()
        for (device in usbManager.deviceList.values) {
            val byId = HashMap<InterfaceDescriptor, UsbInterface>()
            val descriptors = ArrayList<InterfaceDescriptor>()
            for (i in 0 until device.interfaceCount) {
                val ui = device.getInterface(i)
                val d = describe(ui)
                byId[d] = ui
                descriptors += d
            }
            val selection = UsbInterfaceSelector.select(descriptors)
            for (c in selection.candidates) {
                val ui = byId[c.iface] ?: continue
                candidates += UsbCandidate(device, ui, c.kind, c.bulkIn.address, c.bulkOut.address)
            }
            for (s in selection.skipped) notes += "${device.deviceName}: ${s.reason}"
        }
        return UsbScan(candidates, notes)
    }

    fun hasPermission(device: UsbDevice): Boolean = usbManager.hasPermission(device)

    /** Shows Android's own permission dialog if needed. Returns whether access was granted. */
    suspend fun ensurePermission(device: UsbDevice): Boolean {
        if (usbManager.hasPermission(device)) return true
        return suspendCancellableCoroutine { cont ->
            pendingPermission[device.deviceName] = { granted -> if (cont.isActive) cont.resume(granted) }
            cont.invokeOnCancellation { pendingPermission.remove(device.deviceName) }
            val intent = Intent(permissionAction).setPackage(app.packageName)
            // Use a per-device request code so permission requests for different attached devices do not
            // accidentally share/update the same PendingIntent. UPDATE_CURRENT also keeps retries predictable.
            val pi = PendingIntent.getBroadcast(
                app,
                device.deviceId,
                intent,
                PendingIntent.FLAG_MUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            )
            usbManager.requestPermission(device, pi)
        }
    }

    /** Opens the device and claims the interface. Never forces anything on a device Android has not granted access to. */
    fun open(candidate: UsbCandidate): OpenResult {
        if (!usbManager.hasPermission(candidate.device)) return OpenResult.Failed("USB permission has not been granted")
        val connection = usbManager.openDevice(candidate.device)
            ?: return OpenResult.Failed("Android could not open the USB device (is another app using it, or is it unplugged?)")
        if (!connection.claimInterface(candidate.usbInterface, true)) {
            connection.close()
            return OpenResult.Failed("Could not claim the USB interface (another app or the system may be using it)")
        }
        var inEp: android.hardware.usb.UsbEndpoint? = null
        var outEp: android.hardware.usb.UsbEndpoint? = null
        for (i in 0 until candidate.usbInterface.endpointCount) {
            val e = candidate.usbInterface.getEndpoint(i)
            if (e.address == candidate.bulkInAddress) inEp = e
            if (e.address == candidate.bulkOutAddress) outEp = e
        }
        if (inEp == null || outEp == null) {
            connection.releaseInterface(candidate.usbInterface)
            connection.close()
            return OpenResult.Failed("The expected bulk endpoints were not found")
        }
        return OpenResult.Opened(UsbBulkTransport(usbManager, candidate.device, connection, candidate.usbInterface, inEp, outEp), candidate)
    }

    private fun describe(ui: UsbInterface): InterfaceDescriptor {
        val endpoints = (0 until ui.endpointCount).map { idx ->
            val e = ui.getEndpoint(idx)
            EndpointDescriptor(
                address = e.address,
                type = when (e.type) {
                    UsbConstants.USB_ENDPOINT_XFER_BULK -> EndpointType.BULK
                    UsbConstants.USB_ENDPOINT_XFER_INT -> EndpointType.INTERRUPT
                    UsbConstants.USB_ENDPOINT_XFER_ISOC -> EndpointType.ISOCHRONOUS
                    else -> EndpointType.CONTROL
                },
                direction = if (e.direction == UsbConstants.USB_DIR_IN) EndpointDirection.IN else EndpointDirection.OUT,
                maxPacketSize = e.maxPacketSize,
            )
        }
        return InterfaceDescriptor(ui.id, ui.alternateSetting, ui.interfaceClass, ui.interfaceSubclass, ui.interfaceProtocol, endpoints)
    }
}

@Suppress("DEPRECATION")
private fun Intent.getParcelableExtraCompat(name: String): UsbDevice? =
    if (android.os.Build.VERSION.SDK_INT >= 33) getParcelableExtra(name, UsbDevice::class.java) else getParcelableExtra<UsbDevice>(name)
