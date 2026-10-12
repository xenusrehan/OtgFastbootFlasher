package com.example.otgfastbootflasher.core.usb

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class UsbInterfaceSelectorTest {
    private fun ep(addr: Int, dir: EndpointDirection, type: EndpointType = EndpointType.BULK, size: Int = 512) = EndpointDescriptor(addr, type, dir, size)
    private fun iface(id: Int, cls: Int = 0xFF, sub: Int = 0x42, proto: Int = 3, alt: Int = 0, eps: List<EndpointDescriptor> = listOf(ep(0x81, EndpointDirection.IN), ep(0x01, EndpointDirection.OUT))) =
        InterfaceDescriptor(id, alt, cls, sub, proto, eps)

    @Test fun findsFastbootInterfaceAndItsEndpoints() {
        val r = UsbInterfaceSelector.select(listOf(iface(0)))
        val f = r.ofKind(InterfaceKind.FASTBOOT).single()
        assertEquals(0x81, f.bulkIn.address)
        assertEquals(0x01, f.bulkOut.address)
    }

    @Test fun doesNotAssumeInterfaceNumberOrEndpointAddresses() {
        val r = UsbInterfaceSelector.select(listOf(
            iface(7, eps = listOf(ep(0x05, EndpointDirection.OUT, size = 1024), ep(0x86, EndpointDirection.IN, size = 1024))),
        ))
        val f = r.ofKind(InterfaceKind.FASTBOOT).single()
        assertEquals(7, f.iface.id)
        assertEquals(0x86, f.bulkIn.address)
        assertEquals(0x05, f.bulkOut.address)
    }

    @Test fun adbInterfaceIsRecognisedSeparately() {
        val r = UsbInterfaceSelector.select(listOf(iface(0, proto = 1), iface(1, proto = 3)))
        assertEquals(1, r.ofKind(InterfaceKind.ADB).size)
        assertEquals(1, r.ofKind(InterfaceKind.FASTBOOT).size)
        assertEquals(2, r.candidates.size)
    }

    @Test fun unrelatedInterfacesAreIgnored() {
        val r = UsbInterfaceSelector.select(listOf(iface(0, cls = 0x08, sub = 0x06, proto = 0x50), iface(1, cls = 0xFF, sub = 0x42, proto = 0x02)))
        assertTrue(r.candidates.isEmpty())
        assertTrue(r.skipped.isEmpty())
    }

    @Test fun interruptAndIsochronousEndpointsDoNotCountAsBulk() {
        val r = UsbInterfaceSelector.select(listOf(iface(0, eps = listOf(ep(0x81, EndpointDirection.IN, EndpointType.INTERRUPT), ep(0x01, EndpointDirection.OUT)))))
        assertTrue(r.candidates.isEmpty())
        assertTrue(r.skipped.single().reason.contains("bulk IN"))
    }

    @Test fun missingOutEndpointIsSkippedWithAReason() {
        val r = UsbInterfaceSelector.select(listOf(iface(0, eps = listOf(ep(0x81, EndpointDirection.IN)))))
        assertTrue(r.skipped.single().reason.contains("bulk OUT"))
    }

    @Test fun alternateSettingsOtherThanZeroAreSkipped() {
        val r = UsbInterfaceSelector.select(listOf(iface(0, alt = 1)))
        assertTrue(r.candidates.isEmpty())
        assertEquals(1, r.skipped.size)
    }

    @Test fun invalidPacketSizeIsSkipped() {
        val r = UsbInterfaceSelector.select(listOf(iface(0, eps = listOf(ep(0x81, EndpointDirection.IN, size = 0), ep(0x01, EndpointDirection.OUT)))))
        assertTrue(r.candidates.isEmpty())
    }

    @Test fun noInterfacesMeansNoCandidates() {
        assertTrue(UsbInterfaceSelector.select(emptyList()).candidates.isEmpty())
    }
}
