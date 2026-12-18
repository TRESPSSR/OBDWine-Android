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
            transportSource = TransportSource.USB_MANAGER,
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

        val fa2e = CableCatalog.lookup(0x0403, 0xFA2E)
        assertNotNull(fa2e)
        assertEquals(CableType.STM32_HID, fa2e!!.type)
        assertEquals(LaunchMode.DIRECT_EXE, fa2e.mode)

        val stm5750 = CableCatalog.lookup(0x0483, 0x5750)
        assertNotNull(stm5750)
        assertEquals(CableType.STM32_HID, stm5750!!.type)
        assertEquals(LaunchMode.HID_HELPER, stm5750.mode)
    }

    @Test
    fun deduplicatesRepeatedVidPidAndPreservesPermissionStatus() = runBlocking {
        val first = CableInfo(
            vendorId = 0x0403,
            productId = 0xFA24,
            productName = "FTDI Serial Interface (FA24)",
            cableType = CableType.FTDI_SERIAL,
            transportSource = TransportSource.USB_MANAGER,
            recommendedMode = LaunchMode.SERIAL_HELPER,
            deviceNode = "/dev/bus/usb/001/003 (needs USB permission)",
        )
        val duplicate = first.copy(deviceNode = "/dev/bus/usb/001/004 (permitted)")
        val detector = CableDetector(androidTransport = fakeTransport(listOf(first, duplicate)))
        val detected = detector.detectAll()
        assertEquals(1, detected.size)
        assertTrue(detected[0].deviceNode!!.contains("permitted"))
    }

    private fun fakeTransport(cables: List<CableInfo>) = object : UsbTransport {
        override val name: String = "fake"
        override suspend fun detectCables(): List<CableInfo> = cables
    }
}
