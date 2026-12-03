package com.example.otgfastbootflasher.core.transport

/**
 * Minimal blocking byte pipe to a USB device (one bulk IN + one bulk OUT endpoint).
 *
 * The Android app implements this on top of UsbDeviceConnection; tests implement it with a fake device.
 * Keeping this interface free of Android types is what lets the protocol and safety logic be unit-tested
 * without a phone.
 *
 * Implementations MUST throw a [TransportException] subclass instead of returning silently on failure.
 */
interface BulkTransport : AutoCloseable {
    /** Writes exactly [length] bytes or throws. */
    @Throws(TransportException::class)
    fun write(data: ByteArray, offset: Int, length: Int, timeoutMs: Int)

    /** Reads one transfer into [buffer]; returns the number of bytes read (> 0) or throws. */
    @Throws(TransportException::class)
    fun read(buffer: ByteArray, timeoutMs: Int): Int

    /** False once the underlying USB device is gone or the transport was closed. */
    val isConnected: Boolean
}

sealed class TransportException(message: String, cause: Throwable? = null) : Exception(message, cause)

/** No data was transferred within the timeout. The device state is unknown afterwards. */
class TransportTimeoutException(message: String) : TransportException(message)

/** The device went away (unplugged, rebooted, USB reset) or the transport was closed. */
class TransportDisconnectedException(message: String) : TransportException(message)

/** Any other USB-level I/O failure (stall, babble, short write...). */
class TransportIoException(message: String, cause: Throwable? = null) : TransportException(message, cause)
