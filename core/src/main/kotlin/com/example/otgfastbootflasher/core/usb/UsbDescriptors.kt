package com.example.otgfastbootflasher.core.usb

enum class EndpointDirection { IN, OUT }
enum class EndpointType { CONTROL, ISOCHRONOUS, BULK, INTERRUPT }

data class EndpointDescriptor(val address: Int, val type: EndpointType, val direction: EndpointDirection, val maxPacketSize: Int)

/** Platform-independent copy of what Android's UsbInterface reports. The app maps Android objects onto this. */
data class InterfaceDescriptor(
    val id: Int,
    val alternateSetting: Int,
    val usbClass: Int,
    val subclass: Int,
    val protocol: Int,
    val endpoints: List<EndpointDescriptor>,
)

enum class InterfaceKind { FASTBOOT, ADB }

data class SelectedInterface(
    val kind: InterfaceKind,
    val iface: InterfaceDescriptor,
    val bulkIn: EndpointDescriptor,
    val bulkOut: EndpointDescriptor,
)

data class SkippedInterface(val iface: InterfaceDescriptor, val reason: String)

data class InterfaceSelection(val candidates: List<SelectedInterface>, val skipped: List<SkippedInterface>) {
    fun ofKind(kind: InterfaceKind) = candidates.filter { it.kind == kind }
}

/**
 * Finds Fastboot / ADB interfaces from descriptors instead of assuming a fixed interface number or endpoint address.
 * Fastboot: class 0xFF, subclass 0x42, protocol 0x03. ADB: class 0xFF, subclass 0x42, protocol 0x01.
 * Only alternate setting 0 is used, because selecting another needs an extra setInterface call this app does not make.
 */
object UsbInterfaceSelector {
    const val CLASS_VENDOR = 0xFF
    const val SUBCLASS_ADB_FASTBOOT = 0x42
    const val PROTOCOL_ADB = 0x01
    const val PROTOCOL_FASTBOOT = 0x03

    fun select(interfaces: List<InterfaceDescriptor>): InterfaceSelection {
        val found = ArrayList<SelectedInterface>()
        val skipped = ArrayList<SkippedInterface>()
        for (i in interfaces) {
            val kind = when {
                i.usbClass != CLASS_VENDOR || i.subclass != SUBCLASS_ADB_FASTBOOT -> null
                i.protocol == PROTOCOL_FASTBOOT -> InterfaceKind.FASTBOOT
                i.protocol == PROTOCOL_ADB -> InterfaceKind.ADB
                else -> null
            }
            if (kind == null) continue // not ours: silently ignore unrelated interfaces
            if (i.alternateSetting != 0) {
                skipped += SkippedInterface(i, "Alternate setting ${i.alternateSetting} is not supported")
                continue
            }
            val bulk = i.endpoints.filter { it.type == EndpointType.BULK }
            val bulkIn = bulk.firstOrNull { it.direction == EndpointDirection.IN }
            val bulkOut = bulk.firstOrNull { it.direction == EndpointDirection.OUT }
            if (bulkIn == null || bulkOut == null) {
                skipped += SkippedInterface(i, "Interface ${i.id} has no ${if (bulkIn == null) "bulk IN" else "bulk OUT"} endpoint")
                continue
            }
            if (bulkIn.maxPacketSize <= 0 || bulkOut.maxPacketSize <= 0) {
                skipped += SkippedInterface(i, "Interface ${i.id} reports an invalid packet size")
                continue
            }
            found += SelectedInterface(kind, i, bulkIn, bulkOut)
        }
        return InterfaceSelection(found, skipped)
    }
}
