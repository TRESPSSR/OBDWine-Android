package io.github.trespssr.vagwine

import com.hoho.android.usbserial.driver.FtdiSerialDriver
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
            (0x0403 to 0xFA30) to LaunchMode.SERIAL_HELPER,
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
    }

    @Test
    fun ignoresStm32HidAndUnknownDevices() {
        assertFalse(FtdiPtyUsbTransport.matchesCustomFtdiPid(0x0483, 0xA0CB))
        assertFalse(FtdiPtyUsbTransport.matchesCustomFtdiPid(0x0483, 0xA00F))
        assertFalse(FtdiPtyUsbTransport.matchesCustomFtdiPid(0x1234, 0x5678))
    }
}
