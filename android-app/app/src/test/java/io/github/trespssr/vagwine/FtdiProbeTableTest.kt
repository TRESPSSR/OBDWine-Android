package io.github.trespssr.vagwine

import com.hoho.android.usbserial.driver.Ch34xSerialDriver
import com.hoho.android.usbserial.driver.Cp21xxSerialDriver
import com.hoho.android.usbserial.driver.FtdiSerialDriver
import com.hoho.android.usbserial.driver.ProlificSerialDriver
import io.github.trespssr.vagwine.core.CableCatalog
import io.github.trespssr.vagwine.model.LaunchMode
import io.github.trespssr.vagwine.usb.FtdiPtyUsbTransport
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
        val allFtdiPids = listOf(
            0x0403 to 0xFA24,
            0x0403 to 0xFA20,
            0x0403 to 0xFA21,
            0x0403 to 0xFA22,
            0x0403 to 0xFA23,
            0x0403 to 0xFA25,
            0x0403 to 0xFA26,
            0x0403 to 0xFA30,
            0x0403 to 0xFA3E,
            0x0403 to 0xFA3F,
            0x0403 to 0x6001,
            0x0403 to 0x6010,
            0x0403 to 0x6011,
            0x0403 to 0x6014,
            0x0403 to 0x6015,
            0x0403 to 0x4F50,
            0x0403 to 0xCC4D,
            0x0403 to 0xCC48,
        )
        assertTrue(FtdiPtyUsbTransport.FTDI_PIDS.size == allFtdiPids.size)
        for ((vid, pid) in allFtdiPids) {
            assertTrue(
                "Expected FTDI_PIDS entry and match for %04x:%04x".format(vid, pid),
                FtdiPtyUsbTransport.FTDI_PIDS.contains(vid to pid) &&
                    FtdiPtyUsbTransport.matchesCustomFtdiPid(vid, pid),
            )
        }
        val standardFtdiPids = FtdiSerialDriver.getSupportedDevices()[0x0403]?.toSet().orEmpty()
        assertTrue(standardFtdiPids.contains(0x6001))

        assertTrue(FtdiPtyUsbTransport.EXTRA_CH34X_PIDS.contains(0x1A86 to 0x7522))
        assertFalse(FtdiPtyUsbTransport.matchesCustomFtdiPid(0x1A86, 0x7522))
        val ch34xPids = Ch34xSerialDriver.getSupportedDevices()[0x1A86]?.toSet().orEmpty()
        assertTrue(ch34xPids.contains(0x7523))
        val prolificPids = ProlificSerialDriver.getSupportedDevices()[0x067B]?.toSet().orEmpty()
        assertTrue(prolificPids.containsAll(listOf(0x2303, 0x23A3, 0x23B3, 0x23C3, 0x23D3, 0x23E3, 0x23F3)))
        val cp21xxPids = Cp21xxSerialDriver.getSupportedDevices()[0x10C4]?.toSet().orEmpty()
        assertTrue(cp21xxPids.containsAll(listOf(0xEA60, 0xEA70, 0xEA71)))
    }

    @Test
    fun ignoresStm32HidAndUnknownDevices() {
        assertFalse(FtdiPtyUsbTransport.matchesCustomFtdiPid(0x0483, 0xA0CB))
        assertFalse(FtdiPtyUsbTransport.matchesCustomFtdiPid(0x0483, 0xA00F))
        assertFalse(FtdiPtyUsbTransport.matchesCustomFtdiPid(0x1234, 0x5678))
    }
}
