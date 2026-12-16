package io.github.trespssr.vagwine

import io.github.trespssr.vagwine.core.CableCatalog
import io.github.trespssr.vagwine.core.CableDetector
import io.github.trespssr.vagwine.model.CableInfo
import io.github.trespssr.vagwine.model.CableType
import io.github.trespssr.vagwine.model.LaunchMode
import io.github.trespssr.vagwine.model.TransportSource
import io.github.trespssr.vagwine.usb.UsbTransport
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CableDetectorTest {
    @Test
    fun mapsFtdiFa24ToSerialHelperMode() {
        val spec = CableCatalog.lookup(0x0403, 0xFA24)
        assertNotNull(spec)
        val cable = CableInfo(
            vendorId = 0x0403,
            productId = 0xFA24,
            productName = spec!!.defaultName,
            cableType = spec.type,
            transportSource = TransportSource.SYSFS,
            recommendedMode = spec.mode,
        )
        assertEquals(LaunchMode.SERIAL_HELPER, CableDetector.resolveEffectiveMode(LaunchMode.AUTO, listOf(cable)))
    }

    @Test
    fun mapsStm32A0cbToHidHelperMode() {
        val spec = CableCatalog.lookup(0x0483, 0xA0CB)!!
        val cable = CableInfo(
            vendorId = 0x0483,
            productId = 0xA0CB,
            productName = spec.defaultName,
            cableType = spec.type,
            transportSource = TransportSource.USB_MANAGER,
            recommendedMode = spec.mode,
        )
        assertEquals(LaunchMode.HID_HELPER, CableDetector.resolveEffectiveMode(LaunchMode.AUTO, listOf(cable)))
    }

    @Test
    fun fallsBackToDirectWhenNoCableAndRespectsManualSelection() {
        assertEquals(LaunchMode.DIRECT_EXE, CableDetector.resolveEffectiveMode(LaunchMode.AUTO, emptyList()))
        assertEquals(LaunchMode.DIRECT_EXE, CableDetector.resolveEffectiveMode(LaunchMode.DIRECT_EXE, emptyList()))
        assertEquals(LaunchMode.SERIAL_HELPER, CableDetector.resolveEffectiveMode(LaunchMode.SERIAL_HELPER, emptyList()))
    }

    @Test
    fun recognizesAllDirectD2xxFtdiIdsAndKeepsGeneric6001OnPty() {
        assertNotNull(CableCatalog.lookup(0x0403, 0xFA23))
        assertNotNull(CableCatalog.lookup(0x0403, 0xFA25))
        assertTrue(CableCatalog.isDirectFtdiD2xx(0x0403, 0xFA24))
        assertTrue(CableCatalog.isDirectFtdiD2xx(0x0403, 0xFA20))
        assertTrue(CableCatalog.isDirectFtdiD2xx(0x0403, 0xFA23))
        assertTrue(CableCatalog.isDirectFtdiD2xx(0x0403, 0xFA25))
        assertTrue(CableCatalog.isDirectFtdiD2xx(0x0403, 0xFA30))
        assertFalse(CableCatalog.isDirectFtdiD2xx(0x0403, 0x6001))
    }

    @Test
    fun preservesNeedsUsbPermissionNoticeWhenMergingRootDetection() = runBlocking {
        val androidCable = CableInfo(
            vendorId = 0x0403,
            productId = 0xFA24,
            productName = "Ross-Tech HEX-USB",
            cableType = CableType.FTDI_SERIAL,
            transportSource = TransportSource.USB_MANAGER,
            recommendedMode = LaunchMode.SERIAL_HELPER,
            deviceNode = "/dev/bus/usb/001/003 (needs USB permission)",
        )
        val rootCable = androidCable.copy(
            transportSource = TransportSource.SYSFS,
            deviceNode = "/dev/ttyUSB0",
        )
        val detector = CableDetector(
            androidTransport = fakeTransport(listOf(androidCable)),
            rootTransport = fakeTransport(listOf(rootCable)),
        )
        val merged = detector.detectAll(includeRoot = true)
        assertEquals(1, merged.size)
        assertTrue(merged[0].deviceNode!!.contains("/dev/ttyUSB0"))
        assertTrue(merged[0].deviceNode!!.contains("needs USB permission"))
    }

    private fun fakeTransport(cables: List<CableInfo>) = object : UsbTransport {
        override val name: String = "fake"
        override val requiresRoot: Boolean = false
        override suspend fun detectCables(): List<CableInfo> = cables
        override fun buildChrootPrepareSnippet(rootfs: String, winePrefix: String): String = ":"
    }
}
