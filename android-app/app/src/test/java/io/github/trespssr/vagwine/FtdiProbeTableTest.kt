package io.github.trespssr.vagwine

import com.hoho.android.usbserial.driver.Ch34xSerialDriver
import com.hoho.android.usbserial.driver.Cp21xxSerialDriver
import com.hoho.android.usbserial.driver.FtdiSerialDriver
import com.hoho.android.usbserial.driver.ProlificSerialDriver
import io.github.trespssr.vagwine.core.CableCatalog
import io.github.trespssr.vagwine.model.LaunchMode
import io.github.trespssr.vagwine.usb.FtdiPtyUsbTransport
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class FtdiProbeTableTest {
    @Test
    fun matchesAllRossTechAndStandardFtdiIds() {
        val expectedIds = listOf(
            (0x0403 to 0xFA24) to LaunchMode.SERIAL_HELPER,
            (0x0403 to 0xFA20) to LaunchMode.SERIAL_HELPER,
            (0x0403 to 0xFA21) to LaunchMode.DIRECT_EXE,
            (0x0403 to 0xFA22) to LaunchMode.DIRECT_EXE,
            (0x0403 to 0xFA26) to LaunchMode.DIRECT_EXE,
            (0x0403 to 0xFA30) to LaunchMode.SERIAL_HELPER,
            (0x0403 to 0xFA3E) to LaunchMode.DIRECT_EXE,
            (0x0403 to 0xFA3F) to LaunchMode.DIRECT_EXE,
            (0x0403 to 0x6001) to LaunchMode.DIRECT_EXE,
            (0x0403 to 0x4F50) to LaunchMode.DIRECT_EXE,
            (0x0403 to 0xCC4D) to LaunchMode.DIRECT_EXE,
            (0x0403 to 0xCC48) to LaunchMode.DIRECT_EXE,
        )
        for ((vidPid, expectedMode) in expectedIds) {
            val (vid, pid) = vidPid
            assertTrue(
                "Expected FTDI match for %04x:%04x".format(vid, pid),
                FtdiPtyUsbTransport.matchesCustomFtdiPid(vid, pid),
            )
            assertTrue(
                "Expected CableCatalog mode $expectedMode for %04x:%04x".format(vid, pid),
                CableCatalog.lookup(vid, pid)?.mode == expectedMode,
            )
        }
        val standardFtdiPids = FtdiSerialDriver.getSupportedDevices()[0x0403]?.toSet().orEmpty()
        assertTrue(standardFtdiPids.contains(0x6001))

        val table = FtdiPtyUsbTransport.buildCustomProbeTable()
        assertEquals(FtdiSerialDriver::class.java, table.findDriver(0x0403, 0xFA3E))
        assertEquals(FtdiSerialDriver::class.java, table.findDriver(0x0403, 0xFA3F))
        assertEquals(Ch34xSerialDriver::class.java, table.findDriver(0x1A86, 0x7522))
        assertEquals(ProlificSerialDriver::class.java, table.findDriver(0x067B, 0x2303))
        assertEquals(Cp21xxSerialDriver::class.java, table.findDriver(0x10C4, 0xEA71))
    }

    @Test
    fun ignoresStm32HidAndUnknownDevices() {
        assertFalse(FtdiPtyUsbTransport.matchesCustomFtdiPid(0x0483, 0xA0CB))
        assertFalse(FtdiPtyUsbTransport.matchesCustomFtdiPid(0x0483, 0xA00F))
        assertFalse(FtdiPtyUsbTransport.matchesCustomFtdiPid(0x1234, 0x5678))
    }
}
