package io.github.trespssr.vagwine

import io.github.trespssr.vagwine.core.CableCatalog
import io.github.trespssr.vagwine.core.CableDetector
import io.github.trespssr.vagwine.core.SixStageProbeRunner
import io.github.trespssr.vagwine.model.AppInstallSummary
import io.github.trespssr.vagwine.model.CableInfo
import io.github.trespssr.vagwine.model.CableType
import io.github.trespssr.vagwine.model.FtdiBridgeMode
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

        val fa2f = CableCatalog.lookup(0x0403, 0xFA2F)
        assertNotNull(fa2f)
        assertEquals(CableType.STM32_HID, fa2f!!.type)
        assertEquals(LaunchMode.DIRECT_EXE, fa2f.mode)
        assertFalse(CableCatalog.isDirectFtdiD2xx(0x0403, 0xFA2F))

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
            needsPermission = true,
        )
        val duplicate = first.copy(
            deviceNode = "/dev/bus/usb/001/004 (permitted)",
            needsPermission = false,
        )
        val detector = CableDetector(androidTransport = fakeTransport(listOf(first, duplicate)))
        val detected = detector.detectAll()
        assertEquals(1, detected.size)
        assertTrue(detected[0].deviceNode!!.contains("permitted"))
        assertFalse(detected[0].needsPermission)
        assertTrue(first.needsPermission)
    }

    @Test
    fun mapsCh340Cp210xAndGenericFtdiSerialAdaptersToDirectExeWithoutD2xxShim() {
        val genericSerialIds = listOf(
            0x1A86 to 0x7523, // CH340
            0x10C4 to 0xEA60, // CP210x
            0x0403 to 0x6001, // FT232R
            0x0403 to 0x6010, // FT2232
            0x0403 to 0x6011, // FT4232H
            0x0403 to 0x6014, // FT232H
            0x0403 to 0x6015, // FT231X
        )
        for ((vid, pid) in genericSerialIds) {
            val spec = CableCatalog.lookup(vid, pid)
            assertNotNull("Expected CableCatalog entry for %04x:%04x".format(vid, pid), spec)
            assertEquals(CableType.FTDI_SERIAL, spec!!.type)
            assertEquals(LaunchMode.DIRECT_EXE, spec.mode)
            assertFalse(CableCatalog.isDirectFtdiD2xx(vid, pid))
        }
    }

    @Test
    fun suggestsMissingHelperBasedOnDetectedCableOrSelectedMode() {
        val ftdiCable = CableInfo(
            vendorId = 0x0403,
            productId = 0xFA24,
            productName = "FTDI Serial Interface (FA24)",
            cableType = CableType.FTDI_SERIAL,
            transportSource = TransportSource.USB_MANAGER,
            recommendedMode = LaunchMode.SERIAL_HELPER,
        )
        val stmCable = CableInfo(
            vendorId = 0x0483,
            productId = 0xA0CB,
            productName = "STM32 USB-HID Interface",
            cableType = CableType.STM32_HID,
            transportSource = TransportSource.USB_MANAGER,
            recommendedMode = LaunchMode.HID_HELPER,
        )
        val genuineHexV2 = CableInfo(
            vendorId = 0x0403,
            productId = 0xFA2E,
            productName = "Ross-Tech HEX-NET / HEX-V2 (HID)",
            cableType = CableType.STM32_HID,
            transportSource = TransportSource.USB_MANAGER,
            recommendedMode = LaunchMode.DIRECT_EXE,
        )

        val bareInstall = AppInstallSummary(hasPrimaryExe = true)
        val withSerialHelper = bareInstall.copy(hasSerialHelper = true)
        val withHidHelper = bareInstall.copy(hasHidHelper = true)

        val missingFtdi = CableDetector.detectMissingHelper(LaunchMode.AUTO, listOf(ftdiCable), bareInstall)
        assertNotNull(missingFtdi)
        assertEquals(LaunchMode.SERIAL_HELPER, missingFtdi!!.requiredMode)
        assertEquals(ftdiCable, missingFtdi.detectedCable)

        assertEquals(
            null,
            CableDetector.detectMissingHelper(LaunchMode.AUTO, listOf(ftdiCable), withSerialHelper),
        )

        val missingHid = CableDetector.detectMissingHelper(LaunchMode.AUTO, listOf(stmCable), withSerialHelper)
        assertNotNull(missingHid)
        assertEquals(LaunchMode.HID_HELPER, missingHid!!.requiredMode)
        assertEquals(stmCable, missingHid.detectedCable)

        assertEquals(
            null,
            CableDetector.detectMissingHelper(LaunchMode.AUTO, listOf(stmCable), withHidHelper),
        )
        assertEquals(
            null,
            CableDetector.detectMissingHelper(LaunchMode.AUTO, listOf(genuineHexV2), bareInstall),
        )
        assertEquals(
            null,
            CableDetector.detectMissingHelper(LaunchMode.DIRECT_EXE, listOf(ftdiCable), bareInstall),
        )

        val manualSerialMissing = CableDetector.detectMissingHelper(LaunchMode.SERIAL_HELPER, emptyList(), bareInstall)
        assertNotNull(manualSerialMissing)
        assertEquals(LaunchMode.SERIAL_HELPER, manualSerialMissing!!.requiredMode)
        assertEquals(null, manualSerialMissing.detectedCable)
    }

    @Test
    fun prefersKnownCatalogCableOverUnknownCustomHidInAutoMode() {
        val unknownHid = CableInfo(
            vendorId = 0x1234,
            productId = 0x5678,
            productName = "Unknown HID Device",
            cableType = CableType.STM32_HID,
            transportSource = TransportSource.USB_MANAGER,
            recommendedMode = LaunchMode.HID_HELPER,
        )
        val knownFtdi = CableInfo(
            vendorId = 0x0403,
            productId = 0xFA24,
            productName = "FTDI Serial Interface (FA24)",
            cableType = CableType.FTDI_SERIAL,
            transportSource = TransportSource.USB_MANAGER,
            recommendedMode = LaunchMode.SERIAL_HELPER,
        )
        assertEquals(
            LaunchMode.SERIAL_HELPER,
            CableDetector.resolveEffectiveMode(LaunchMode.AUTO, listOf(unknownHid, knownFtdi)),
        )
    }

    @Test
    fun evaluatesStage6ProbeVerdictStrictlyForPhysicalCables() {
        assertTrue(
            SixStageProbeRunner.evaluateStage6Verdict(
                winebusOk = true,
                ftdiDetected = false,
                ftdiPhysicalOk = false,
                hidDetected = false,
                hidPhysicalOk = false,
            ),
        )
        assertFalse(
            SixStageProbeRunner.evaluateStage6Verdict(
                winebusOk = false,
                ftdiDetected = false,
                ftdiPhysicalOk = false,
                hidDetected = false,
                hidPhysicalOk = false,
            ),
        )
        assertFalse(
            SixStageProbeRunner.evaluateStage6Verdict(
                winebusOk = true,
                ftdiDetected = true,
                ftdiPhysicalOk = false,
                hidDetected = false,
                hidPhysicalOk = false,
            ),
        )
        assertFalse(
            SixStageProbeRunner.evaluateStage6Verdict(
                winebusOk = true,
                ftdiDetected = false,
                ftdiPhysicalOk = false,
                hidDetected = true,
                hidPhysicalOk = false,
            ),
        )
        assertTrue(
            SixStageProbeRunner.evaluateStage6Verdict(
                winebusOk = true,
                ftdiDetected = true,
                ftdiPhysicalOk = true,
                hidDetected = false,
                hidPhysicalOk = false,
            ),
        )
    }

    @Test
    fun excludesUnknownNonHidAndNonHidStm32Devices() {
        assertFalse(io.github.trespssr.vagwine.usb.AndroidUsbManagerTransport.shouldIncludeUsbDevice(0x0483, 0xA0CB, hidMode = false))
        assertTrue(io.github.trespssr.vagwine.usb.AndroidUsbManagerTransport.shouldIncludeUsbDevice(0x0483, 0xA0CB, hidMode = true))
        assertFalse(io.github.trespssr.vagwine.usb.AndroidUsbManagerTransport.shouldIncludeUsbDevice(0x1234, 0x5678, hidMode = false))
        assertTrue(io.github.trespssr.vagwine.usb.AndroidUsbManagerTransport.shouldIncludeUsbDevice(0x1234, 0x5678, hidMode = true))
        assertTrue(io.github.trespssr.vagwine.usb.AndroidUsbManagerTransport.shouldIncludeUsbDevice(0x0403, 0xFA24, hidMode = false))
    }

    @Test
    fun routesFtdiPidsAcrossAutoComAndD2xxModes() {
        for (pid in listOf(0x4F50, 0xCC4D, 0xCC48)) {
            assertNotNull(CableCatalog.lookup(0x0403, pid))
            assertTrue(CableCatalog.shouldUseFtdiD2xx(0x0403, pid, FtdiBridgeMode.AUTO))
            assertFalse(CableCatalog.shouldUseFtdiD2xx(0x0403, pid, FtdiBridgeMode.COM_PORT))
            assertTrue(CableCatalog.shouldUseFtdiD2xx(0x0403, pid, FtdiBridgeMode.D2XX))
        }
        // Standard FT232R defaults to COM1 in AUTO, but honors overrides.
        assertFalse(CableCatalog.shouldUseFtdiD2xx(0x0403, 0x6001, FtdiBridgeMode.AUTO))
        assertFalse(CableCatalog.shouldUseFtdiD2xx(0x0403, 0x6001, FtdiBridgeMode.COM_PORT))
        assertTrue(CableCatalog.shouldUseFtdiD2xx(0x0403, 0x6001, FtdiBridgeMode.D2XX))
        // Non-FTDI serial chipsets always stay on COM1 PTY even in D2XX mode.
        assertFalse(CableCatalog.shouldUseFtdiD2xx(0x1A86, 0x7523, FtdiBridgeMode.D2XX))
        assertFalse(CableCatalog.shouldUseFtdiD2xx(0x10C4, 0xEA60, FtdiBridgeMode.D2XX))
    }

    @Test
    fun supportsCar2diagAdditionalFtdiAndWideFa20ToFa3fD2xxRange() {
        for (pid in listOf(0xFA21, 0xFA22, 0xFA26, 0xFA3E, 0xFA3F)) {
            val spec = CableCatalog.lookup(0x0403, pid)
            assertNotNull("Expected CableCatalog entry for 0403:%04x".format(pid), spec)
            assertEquals(CableType.FTDI_SERIAL, spec!!.type)
            assertEquals(LaunchMode.DIRECT_EXE, spec.mode)
            assertTrue(CableCatalog.isDirectFtdiD2xx(0x0403, pid))
            assertTrue(CableCatalog.shouldUseFtdiD2xx(0x0403, pid, FtdiBridgeMode.AUTO))
            assertFalse(CableCatalog.shouldUseFtdiD2xx(0x0403, pid, FtdiBridgeMode.COM_PORT))
            assertTrue(CableCatalog.shouldUseFtdiD2xx(0x0403, pid, FtdiBridgeMode.D2XX))
        }

        // Unlisted FTDI PIDs inside 0xFA20..0xFA3F auto-route to D2XX; others default to COM1.
        assertTrue(CableCatalog.isDirectFtdiD2xx(0x0403, 0xFA3D))
        assertTrue(CableCatalog.shouldUseFtdiD2xx(0x0403, 0xFA3D, FtdiBridgeMode.AUTO))
        assertFalse(CableCatalog.isDirectFtdiD2xx(0x0403, 0xB810))
        assertFalse(CableCatalog.shouldUseFtdiD2xx(0x0403, 0xB810, FtdiBridgeMode.AUTO))
        assertTrue(CableCatalog.shouldUseFtdiD2xx(0x0403, 0xB810, FtdiBridgeMode.D2XX))

        // HID-only FTDI interfaces never route through the D2XX TCP broker even in D2XX mode.
        assertFalse(CableCatalog.isDirectFtdiD2xx(0x0403, 0xFA2E))
        assertFalse(CableCatalog.isDirectFtdiD2xx(0x0403, 0xFA2F))
        assertFalse(CableCatalog.shouldUseFtdiD2xx(0x0403, 0xFA2E, FtdiBridgeMode.D2XX))
        assertFalse(CableCatalog.shouldUseFtdiD2xx(0x0403, 0xFA2F, FtdiBridgeMode.D2XX))
    }

    @Test
    fun supportsGenericFtdiInclusionAndPrioritizesItOverUnknownHid() {
        assertTrue(
            io.github.trespssr.vagwine.usb.AndroidUsbManagerTransport.shouldIncludeUsbDevice(
                0x0403,
                0xB810,
                hidMode = false,
                genericFtdi = true,
            ),
        )
        assertFalse(
            io.github.trespssr.vagwine.usb.AndroidUsbManagerTransport.shouldIncludeUsbDevice(
                0x0403,
                0xB810,
                hidMode = false,
                genericFtdi = false,
            ),
        )
        val unknownHid = CableInfo(
            vendorId = 0x1234,
            productId = 0x5678,
            productName = "Unknown HID Device",
            cableType = CableType.STM32_HID,
            transportSource = TransportSource.USB_MANAGER,
            recommendedMode = LaunchMode.HID_HELPER,
        )
        val unknownFtdi = CableInfo(
            vendorId = 0x0403,
            productId = 0xB810,
            productName = "FTDI USB Interface (B810)",
            cableType = CableType.FTDI_SERIAL,
            transportSource = TransportSource.USB_MANAGER,
            recommendedMode = LaunchMode.DIRECT_EXE,
        )
        assertEquals(
            LaunchMode.DIRECT_EXE,
            CableDetector.resolveEffectiveMode(LaunchMode.AUTO, listOf(unknownHid, unknownFtdi)),
        )
    }

    @Test
    fun catalogsExtendedNonFtdiSerialChipsetsWithoutD2xxRouting() {
        val extraSerialIds = listOf(
            0x1A86 to 0x7522, // CH340K
            0x1A86 to 0x55D3, // CH343
            0x10C4 to 0xEA71, // CP2108
            0x067B to 0x2303, // PL2303
            0x067B to 0x23A3, // PL2303GC
            0x067B to 0x23B3, // PL2303GB
            0x067B to 0x23C3, // PL2303GT
            0x067B to 0x23D3, // PL2303GL
            0x067B to 0x23E3, // PL2303GE
            0x067B to 0x23F3, // PL2303GS
            0x0483 to 0x5740, // STM32 VCP
        )
        for ((vid, pid) in extraSerialIds) {
            val spec = CableCatalog.lookup(vid, pid)
            assertNotNull("Expected CableCatalog entry for %04x:%04x".format(vid, pid), spec)
            assertEquals(CableType.FTDI_SERIAL, spec!!.type)
            assertEquals(LaunchMode.DIRECT_EXE, spec.mode)
            assertFalse(CableCatalog.shouldUseFtdiD2xx(vid, pid, FtdiBridgeMode.D2XX))
        }
    }

    @Test
    fun optionalHelperSuggestionOnlyAppearsForVcdsWithoutDirectCable() {
        val vcdsInstall = AppInstallSummary(hasPrimaryExe = true, primaryExeName = "VCDS.exe")
        val opcomInstall = AppInstallSummary(hasPrimaryExe = true, primaryExeName = "op-com.exe")
        val forscanInstall = AppInstallSummary(hasPrimaryExe = true, primaryExeName = "FORScan.exe")
        val opcomCable = CableInfo(
            vendorId = 0x0403,
            productId = 0x4F50,
            productName = "OP-COM USB Interface (4F50)",
            cableType = CableType.FTDI_SERIAL,
            transportSource = TransportSource.USB_MANAGER,
            recommendedMode = LaunchMode.DIRECT_EXE,
        )
        val ftdi6001Cable = CableInfo(
            vendorId = 0x0403,
            productId = 0x6001,
            productName = "FTDI FT232R Serial",
            cableType = CableType.FTDI_SERIAL,
            transportSource = TransportSource.USB_MANAGER,
            recommendedMode = LaunchMode.DIRECT_EXE,
        )
        val hexV2HidCable = CableInfo(
            vendorId = 0x0403,
            productId = 0xFA2E,
            productName = "USB HID Diagnostic Interface (FA2E)",
            cableType = CableType.STM32_HID,
            transportSource = TransportSource.USB_MANAGER,
            recommendedMode = LaunchMode.DIRECT_EXE,
        )
        val hexFa24Cable = CableInfo(
            vendorId = 0x0403,
            productId = 0xFA24,
            productName = "FTDI Serial Interface (FA24)",
            cableType = CableType.FTDI_SERIAL,
            transportSource = TransportSource.USB_MANAGER,
            recommendedMode = LaunchMode.SERIAL_HELPER,
        )

        assertTrue(CableDetector.shouldSuggestOptionalHelper(LaunchMode.AUTO, emptyList(), vcdsInstall))
        assertFalse(CableDetector.shouldSuggestOptionalHelper(LaunchMode.AUTO, emptyList(), opcomInstall))
        assertFalse(CableDetector.shouldSuggestOptionalHelper(LaunchMode.AUTO, listOf(opcomCable), opcomInstall))
        assertFalse(CableDetector.shouldSuggestOptionalHelper(LaunchMode.AUTO, listOf(ftdi6001Cable), forscanInstall))
        assertFalse(CableDetector.shouldSuggestOptionalHelper(LaunchMode.AUTO, listOf(hexV2HidCable), vcdsInstall))
        assertFalse(CableDetector.shouldSuggestOptionalHelper(LaunchMode.AUTO, listOf(hexFa24Cable), vcdsInstall))
        assertFalse(
            CableDetector.shouldSuggestOptionalHelper(
                LaunchMode.AUTO,
                emptyList(),
                vcdsInstall.copy(hasSerialHelper = true),
            ),
        )
    }

    private fun fakeTransport(cables: List<CableInfo>) = object : UsbTransport {
        override val name: String = "fake"
        override suspend fun detectCables(): List<CableInfo> = cables
    }
}
