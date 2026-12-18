package io.github.trespssr.vagwine

import io.github.trespssr.vagwine.usb.HidBrokerUsbTransport
import io.github.trespssr.vagwine.usb.HidReportDescriptorMeta
import io.github.trespssr.vagwine.usb.UsbDescriptorHelper
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class UsbDescriptorHelperTest {
    @Test
    fun parsesBcdDeviceFromRawDeviceDescriptor() {
        val raw = ByteArray(18).apply {
            this[0] = 18
            this[1] = 1
            this[12] = 0x34
            this[13] = 0x12
        }
        assertEquals(0x1234, UsbDescriptorHelper.parseBcdDevice(raw))
        assertNull(UsbDescriptorHelper.parseBcdDevice(ByteArray(10)))
    }

    @Test
    fun parsesExactHidReportDescriptorLengthForTargetInterface() {
        val rawConfig = byteArrayOf(
            // Device descriptor (18B)
            18, 1, 0, 2, 0, 0, 0, 64, 0, 0, 0, 0, 0, 1, 1, 2, 3, 1,
            // Config descriptor (9B)
            9, 2, 50, 0, 2, 1, 0, 0x80.toByte(), 50,
            // Interface 0 (vendor)
            9, 4, 0, 0, 0, 0xFF.toByte(), 0, 0, 0,
            // Interface 1 (HID)
            9, 4, 1, 0, 2, 3, 0, 0, 0,
            // HID descriptor on interface 1 with Report Descriptor len = 34 bytes (0x0022)
            9, 0x21, 0x11, 0x01, 0, 1, 0x22, 0x22, 0x00,
        )
        assertNull(UsbDescriptorHelper.parseHidReportDescriptorLength(rawConfig, 0))
        assertEquals(34, UsbDescriptorHelper.parseHidReportDescriptorLength(rawConfig, 1))
    }

    @Test
    fun inspectsUnnumberedAndNumberedReportDescriptors() {
        val unnumberedMeta = UsbDescriptorHelper.parseHidReportDescriptorMeta(
            HidBrokerUsbTransport.DEFAULT_HEX_V2_RDESC,
        )
        assertFalse(unnumberedMeta.usesReportIds)
        assertEquals(0, unnumberedMeta.maxFeatureReportBytes)

        val numberedWithFeature = byteArrayOf(
            0x06, 0x00, 0xFF.toByte(), // Usage Page (Vendor)
            0x09, 0x01,                // Usage (1)
            0xA1.toByte(), 0x01,       // Collection (Application)
            0x85.toByte(), 0x02,       //   Report ID (2)
            0x75, 0x08,                //   Report Size (8)
            0x95.toByte(), 0x10,       //   Report Count (16)
            0x09, 0x01,                //   Usage (1)
            0xB1.toByte(), 0x02,       //   Feature (Data,Var,Abs)
            0xC0.toByte(),             // End Collection
        )
        val numberedMeta = UsbDescriptorHelper.parseHidReportDescriptorMeta(numberedWithFeature)
        assertTrue(numberedMeta.usesReportIds)
        assertEquals(16, numberedMeta.maxFeatureReportBytes)
    }

    @Test
    fun normalizesFeatureAndOutputReportIdsCorrectly() {
        val unnumbered64 = HidReportDescriptorMeta(usesReportIds = false, maxFeatureReportBytes = 64)
        val legacyPadded65 = ByteArray(65).apply {
            this[0] = 0x00
            this[1] = 0xAA.toByte()
        }
        val (idA, wireA) = UsbDescriptorHelper.normalizeFeatureOutPayload(legacyPadded65, unnumbered64)
        assertEquals(0, idA)
        assertEquals(64, wireA.size)
        assertEquals(0xAA.toByte(), wireA[0])

        val clean64 = ByteArray(64).apply {
            this[0] = 0x00
            this[1] = 0xBB.toByte()
        }
        val (idB, wireB) = UsbDescriptorHelper.normalizeFeatureOutPayload(clean64, unnumbered64)
        assertEquals(0, idB)
        assertArrayEquals(clean64, wireB)

        val numberedMeta = HidReportDescriptorMeta(usesReportIds = true, maxFeatureReportBytes = 64)
        val numberedBuf = byteArrayOf(0x03, 0x11, 0x22)
        val (idC, wireC) = UsbDescriptorHelper.normalizeFeatureOutPayload(numberedBuf, numberedMeta)
        assertEquals(3, idC)
        assertArrayEquals(numberedBuf, wireC)

        assertEquals(0, UsbDescriptorHelper.normalizeControlOutReportId(byteArrayOf(0x05, 0x01), false))
        assertEquals(5, UsbDescriptorHelper.normalizeControlOutReportId(byteArrayOf(0x05, 0x01), true))
    }

    @Test
    fun tracksGlobalPushPopAndAccumulatesMultiItemFeatureBitsPerReportId() {
        val rdesc = byteArrayOf(
            0x85.toByte(), 0x04, // Report ID (4)
            0x75, 0x08,          // Report Size (8)
            0x95.toByte(), 0x02, // Report Count (2)
            0xA4.toByte(),       // Push (ReportSize=8, ReportId=4, ReportCount=2)
            0x75, 0x10,          // Report Size (16)
            0x95.toByte(), 0x01, // Report Count (1)
            0x81.toByte(), 0x02, // Input (not Feature)
            0xB4.toByte(),       // Pop -> restores ReportSize=8, ReportId=4, ReportCount=2
            0xB1.toByte(), 0x02, // Feature item 1: 16 bits
            0x95.toByte(), 0x06, // Report Count (6)
            0xB1.toByte(), 0x02, // Feature item 2 on same Report ID 4: +48 bits -> 64 bits (8 bytes)
            0x85.toByte(), 0x05, // Report ID (5)
            0x95.toByte(), 0x03, // Report Count (3)
            0xB1.toByte(), 0x02, // Feature item on Report ID 5: 24 bits (3 bytes)
        )
        val meta = UsbDescriptorHelper.parseHidReportDescriptorMeta(rdesc)
        assertTrue(meta.usesReportIds)
        assertEquals(8, meta.maxFeatureReportBytes)
    }

    @Test
    fun normalizeFeatureOutPayloadStripsSyntheticLeadingZeroOnlyWhenLengthIsMaxPlusOne() {
        val unnumbered64 = HidReportDescriptorMeta(usesReportIds = false, maxFeatureReportBytes = 64)
        val padded65 = ByteArray(65).apply {
            this[0] = 0x00
            this[1] = 0xAA.toByte()
            this[64] = 0x55.toByte()
        }
        val (reportId, wirePayload) = UsbDescriptorHelper.normalizeFeatureOutPayload(padded65, unnumbered64)
        assertEquals(0, reportId)
        assertEquals(64, wirePayload.size)
        assertArrayEquals(padded65.copyOfRange(1, 65), wirePayload)
    }
}
