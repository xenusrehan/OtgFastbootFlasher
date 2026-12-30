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
 *
 * Asks for bulk transfers of up to 256 KiB to cut per-call overhead. Android 9 (API 28) and later honour that; Android 8.x
 * silently truncates each call to 16 KiB, which the write loop handles because it advances by the returned count.
 *
 * A failed write is never resent: bulkTransfer returns -1 without saying how much reached the device, so sending the
 * same bytes again could corrupt the image. Instead the operation fails, and later connections use smaller transfers.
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
            val chunk = minOf(length - done, chunkCap)
            val started = SystemClock.elapsedRealtime()
            val n = connection.bulkTransfer(bulkOut, data, offset + done, chunk, timeoutMs)
            if (n < 0) {
                val error = failure("write", started, timeoutMs)
                if (error is TransportIoException && chunk > FALLBACK_MIN_CHUNK) {
                    val smaller = stepDownChunk(chunk)
                    chunkCap = smaller
                    throw TransportIoException("${error.message}. The app will now use ${smaller / 1024} KiB USB blocks: reconnect and try again")
                }
                throw error
            }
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

    private fun stepDownChunk(failedChunk: Int): Int = when {
        failedChunk > MID_FALLBACK_CHUNK -> MID_FALLBACK_CHUNK
        else -> FALLBACK_MIN_CHUNK
    }

    override fun close() {
        if (closed) return
        closed = true
        try { connection.releaseInterface(usbInterface) } catch (_: Exception) { /* already gone */ }
        try { connection.close() } catch (_: Exception) { /* already gone */ }
    }

    private companion object {
        /** Largest single bulkTransfer request (see the class comment about Android 8.x). */
        const val INITIAL_MAX_CHUNK = 256 * 1024
        const val MID_FALLBACK_CHUNK = 64 * 1024
        const val FALLBACK_MIN_CHUNK = 16 * 1024

        /** Kept for the whole app process, so a reconnect (a new transport) does not go back to a size that failed. */
        @Volatile
        var chunkCap = INITIAL_MAX_CHUNK
        const val MAX_EMPTY_READS = 3
        const val SLACK_MS = 50
    }
}
