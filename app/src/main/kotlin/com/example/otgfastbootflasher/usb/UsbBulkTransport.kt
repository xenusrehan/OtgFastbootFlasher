package com.example.otgfastbootflasher.usb

import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbEndpoint
import android.hardware.usb.UsbInterface
import android.hardware.usb.UsbManager
import android.os.SystemClock
import com.example.otgfastbootflasher.core.transport.BulkTransport
import com.example.otgfastbootflasher.core.transport.TransportDisconnectedException
import com.example.otgfastbootflasher.core.transport.TransportIoException
import com.example.otgfastbootflasher.core.transport.TransportTimeoutException

/**
 * [BulkTransport] over an Android USB host connection. All calls block, so they must run off the main thread
 * (the view model serialises them on one dedicated thread).
 */
class UsbBulkTransport(
    private val usbManager: UsbManager,
    private val device: UsbDevice,
    private val connection: UsbDeviceConnection,
    private val usbInterface: UsbInterface,
    private val bulkIn: UsbEndpoint,
    private val bulkOut: UsbEndpoint,
) : BulkTransport {

    @Volatile
    private var closed = false

    override val isConnected: Boolean
        get() = !closed && usbManager.deviceList.containsKey(device.deviceName)

    override fun write(data: ByteArray, offset: Int, length: Int, timeoutMs: Int) {
        if (closed) throw TransportDisconnectedException("USB connection is closed")
        var done = 0
        while (done < length) {
            val chunk = minOf(length - done, MAX_CHUNK)
            val started = SystemClock.elapsedRealtime()
            val n = connection.bulkTransfer(bulkOut, data, offset + done, chunk, timeoutMs)
            if (n < 0) throw failure("write", started, timeoutMs)
            if (n == 0) throw TransportIoException("USB write transferred 0 bytes")
            done += n
        }
    }

    override fun read(buffer: ByteArray, timeoutMs: Int): Int {
        if (closed) throw TransportDisconnectedException("USB connection is closed")
        repeat(MAX_EMPTY_READS) {
            val started = SystemClock.elapsedRealtime()
            val n = connection.bulkTransfer(bulkIn, buffer, buffer.size, timeoutMs)
            if (n < 0) throw failure("read", started, timeoutMs)
            if (n > 0) return n
            // n == 0: a zero-length packet; read again.
        }
        throw TransportIoException("USB read returned only empty packets")
    }

    /** A failed bulkTransfer returns -1 for both timeouts and errors; use device presence and elapsed time to tell them apart. */
    private fun failure(op: String, startedAt: Long, timeoutMs: Int): Exception {
        if (closed || !usbManager.deviceList.containsKey(device.deviceName)) {
            return TransportDisconnectedException("The USB device disconnected during $op")
        }
        val elapsed = SystemClock.elapsedRealtime() - startedAt
        return if (elapsed + SLACK_MS >= timeoutMs) TransportTimeoutException("USB $op timed out after ${timeoutMs} ms")
        else TransportIoException("USB $op failed after $elapsed ms (transfer error)")
    }

    override fun close() {
        if (closed) return
        closed = true
        try { connection.releaseInterface(usbInterface) } catch (_: Exception) { /* already gone */ }
        try { connection.close() } catch (_: Exception) { /* already gone */ }
    }

    private companion object {
        /** Older Android versions mishandle very large bulk transfers; 16 KiB is universally safe. */
        const val MAX_CHUNK = 16 * 1024
        const val MAX_EMPTY_READS = 3
        const val SLACK_MS = 50
    }
}
