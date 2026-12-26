package io.github.trespssr.vagwine.core

import io.github.trespssr.vagwine.model.AppInstallSummary
import io.github.trespssr.vagwine.model.CableInfo
import io.github.trespssr.vagwine.model.CableType
import io.github.trespssr.vagwine.model.FtdiBridgeMode
import io.github.trespssr.vagwine.model.LaunchMode
import io.github.trespssr.vagwine.usb.UsbTransport
import java.util.Locale

data class MissingHelperSuggestion(
    val requiredMode: LaunchMode,
    val detectedCable: CableInfo? = null,
)

data class CableSpec(
    val type: CableType,
    val mode: LaunchMode,
    val defaultName: String,
)

object CableCatalog {
    private val knownSpecs: Map<Pair<Int, Int>, CableSpec> = mapOf(
        (0x0483 to 0xA0CB) to CableSpec(
            type = CableType.STM32_HID,
            mode = LaunchMode.HID_HELPER,
            defaultName = "STM32 USB-HID Interface",
        ),
        (0x0483 to 0xA00F) to CableSpec(
            type = CableType.STM32_HID,
            mode = LaunchMode.HID_HELPER,
            defaultName = "STM32 USB-HID Bootloader",
        ),
        (0x0483 to 0x5750) to CableSpec(
            type = CableType.STM32_HID,
            mode = LaunchMode.HID_HELPER,
            defaultName = "STM32 Custom USB-HID Interface",
        ),
        (0x0403 to 0xFA2E) to CableSpec(
            type = CableType.STM32_HID,
            mode = LaunchMode.DIRECT_EXE,
            defaultName = "USB HID Diagnostic Interface (FA2E)",
        ),
        (0x0403 to 0xFA2F) to CableSpec(
            type = CableType.STM32_HID,
            mode = LaunchMode.DIRECT_EXE,
            defaultName = "USB HID Diagnostic Interface (FA2F)",
        ),
        (0x0403 to 0xFA24) to CableSpec(
            type = CableType.FTDI_SERIAL,
            mode = LaunchMode.SERIAL_HELPER,
            defaultName = "FTDI Serial Interface (FA24)",
        ),
        (0x0403 to 0xFA20) to CableSpec(
            type = CableType.FTDI_SERIAL,
            mode = LaunchMode.SERIAL_HELPER,
            defaultName = "FTDI Serial Interface (FA20)",
        ),
        (0x0403 to 0xFA23) to CableSpec(
            type = CableType.FTDI_SERIAL,
            mode = LaunchMode.SERIAL_HELPER,
            defaultName = "FTDI Serial Interface (FA23)",
        ),
        (0x0403 to 0xFA25) to CableSpec(
            type = CableType.FTDI_SERIAL,
            mode = LaunchMode.SERIAL_HELPER,
            defaultName = "FTDI Serial Interface (FA25)",
        ),
        (0x0403 to 0xFA21) to CableSpec(
            type = CableType.FTDI_SERIAL,
            mode = LaunchMode.DIRECT_EXE,
            defaultName = "FTDI Diagnostic Interface (FA21)",
        ),
        (0x0403 to 0xFA22) to CableSpec(
            type = CableType.FTDI_SERIAL,
            mode = LaunchMode.DIRECT_EXE,
            defaultName = "FTDI Diagnostic Interface (FA22)",
        ),
        (0x0403 to 0xFA26) to CableSpec(
            type = CableType.FTDI_SERIAL,
            mode = LaunchMode.DIRECT_EXE,
            defaultName = "FTDI Diagnostic Interface (FA26)",
        ),
        (0x0403 to 0xFA30) to CableSpec(
            type = CableType.FTDI_SERIAL,
            mode = LaunchMode.SERIAL_HELPER,
            defaultName = "FTDI Serial Interface (FA30)",
        ),
        (0x0403 to 0xFA3E) to CableSpec(
            type = CableType.FTDI_SERIAL,
            mode = LaunchMode.DIRECT_EXE,
            defaultName = "FTDI Diagnostic Interface (FA3E)",
        ),
        (0x0403 to 0xFA3F) to CableSpec(
            type = CableType.FTDI_SERIAL,
            mode = LaunchMode.DIRECT_EXE,
            defaultName = "FTDI Diagnostic Interface (FA3F)",
        ),
        (0x0403 to 0x6001) to CableSpec(
            type = CableType.FTDI_SERIAL,
            mode = LaunchMode.DIRECT_EXE,
            defaultName = "FTDI FT232R Serial",
        ),
        (0x0403 to 0x6010) to CableSpec(
            type = CableType.FTDI_SERIAL,
            mode = LaunchMode.DIRECT_EXE,
            defaultName = "FTDI FT2232 Dual Serial",
        ),
        (0x0403 to 0x6011) to CableSpec(
            type = CableType.FTDI_SERIAL,
            mode = LaunchMode.DIRECT_EXE,
            defaultName = "FTDI FT4232H Quad Serial",
        ),
        (0x0403 to 0x6014) to CableSpec(
            type = CableType.FTDI_SERIAL,
            mode = LaunchMode.DIRECT_EXE,
            defaultName = "FTDI FT232H Serial",
        ),
        (0x0403 to 0x6015) to CableSpec(
            type = CableType.FTDI_SERIAL,
            mode = LaunchMode.DIRECT_EXE,
            defaultName = "FTDI FT231X Serial",
        ),
        (0x0403 to 0x4F50) to CableSpec(
            type = CableType.FTDI_SERIAL,
            mode = LaunchMode.DIRECT_EXE,
            defaultName = "OP-COM USB Interface (4F50)",
        ),
        (0x0403 to 0xCC4D) to CableSpec(
            type = CableType.FTDI_SERIAL,
            mode = LaunchMode.DIRECT_EXE,
            defaultName = "OpenPort 2.0 J2534 Interface",
        ),
        (0x0403 to 0xCC48) to CableSpec(
            type = CableType.FTDI_SERIAL,
            mode = LaunchMode.DIRECT_EXE,
            defaultName = "OpenPort 1.3 Interface",
        ),
        (0x1A86 to 0x7523) to CableSpec(
            type = CableType.FTDI_SERIAL,
            mode = LaunchMode.DIRECT_EXE,
            defaultName = "WCH CH340 KKL Serial",
        ),
        (0x1A86 to 0x7522) to CableSpec(
            type = CableType.FTDI_SERIAL,
            mode = LaunchMode.DIRECT_EXE,
            defaultName = "WCH CH340K Serial",
        ),
        (0x1A86 to 0x5523) to CableSpec(
            type = CableType.FTDI_SERIAL,
            mode = LaunchMode.DIRECT_EXE,
            defaultName = "WCH CH341 Serial",
        ),
        (0x1A86 to 0x55D3) to CableSpec(
            type = CableType.FTDI_SERIAL,
            mode = LaunchMode.DIRECT_EXE,
            defaultName = "WCH CH343 Serial",
        ),
        (0x1A86 to 0x55D4) to CableSpec(
            type = CableType.FTDI_SERIAL,
            mode = LaunchMode.DIRECT_EXE,
            defaultName = "WCH CH9102 Serial",
        ),
        (0x10C4 to 0xEA60) to CableSpec(
            type = CableType.FTDI_SERIAL,
            mode = LaunchMode.DIRECT_EXE,
            defaultName = "Silicon Labs CP210x Serial",
        ),
        (0x10C4 to 0xEA70) to CableSpec(
            type = CableType.FTDI_SERIAL,
            mode = LaunchMode.DIRECT_EXE,
            defaultName = "Silicon Labs CP2105 Serial",
        ),
        (0x10C4 to 0xEA71) to CableSpec(
            type = CableType.FTDI_SERIAL,
            mode = LaunchMode.DIRECT_EXE,
            defaultName = "Silicon Labs CP2108 Serial",
        ),
        (0x067B to 0x2303) to CableSpec(
            type = CableType.FTDI_SERIAL,
            mode = LaunchMode.DIRECT_EXE,
            defaultName = "Prolific PL2303 Serial",
        ),
        (0x067B to 0x23A3) to CableSpec(
            type = CableType.FTDI_SERIAL,
            mode = LaunchMode.DIRECT_EXE,
            defaultName = "Prolific PL2303GC Serial",
        ),
        (0x067B to 0x23B3) to CableSpec(
            type = CableType.FTDI_SERIAL,
            mode = LaunchMode.DIRECT_EXE,
            defaultName = "Prolific PL2303GB Serial",
        ),
        (0x067B to 0x23C3) to CableSpec(
            type = CableType.FTDI_SERIAL,
            mode = LaunchMode.DIRECT_EXE,
            defaultName = "Prolific PL2303GT Serial",
        ),
        (0x067B to 0x23D3) to CableSpec(
            type = CableType.FTDI_SERIAL,
            mode = LaunchMode.DIRECT_EXE,
            defaultName = "Prolific PL2303GL Serial",
        ),
        (0x067B to 0x23E3) to CableSpec(
            type = CableType.FTDI_SERIAL,
            mode = LaunchMode.DIRECT_EXE,
            defaultName = "Prolific PL2303GE Serial",
        ),
        (0x067B to 0x23F3) to CableSpec(
            type = CableType.FTDI_SERIAL,
            mode = LaunchMode.DIRECT_EXE,
            defaultName = "Prolific PL2303GS Serial",
        ),
        (0x0483 to 0x5740) to CableSpec(
            type = CableType.FTDI_SERIAL,
            mode = LaunchMode.DIRECT_EXE,
            defaultName = "STM32 Virtual COM Port",
        ),
    )

    fun lookup(vendorId: Int, productId: Int): CableSpec? = knownSpecs[vendorId to productId]

    fun isDirectFtdiD2xx(vendorId: Int, productId: Int): Boolean {
        if (vendorId != 0x0403) return false
        if (productId == 0xFA2E || productId == 0xFA2F) return false
        return productId in 0xFA20..0xFA3F || productId in setOf(0x4F50, 0xCC4D, 0xCC48)
    }

    fun shouldUseFtdiD2xx(vendorId: Int, productId: Int, mode: FtdiBridgeMode): Boolean {
        if (vendorId != 0x0403 || productId == 0xFA2E || productId == 0xFA2F) return false
        return when (mode) {
            FtdiBridgeMode.D2XX -> true
            FtdiBridgeMode.COM_PORT -> false
            FtdiBridgeMode.AUTO -> isDirectFtdiD2xx(vendorId, productId)
        }
    }

    fun allKnownVidPids(): List<Pair<Int, Int>> = knownSpecs.keys.toList()
}

class CableDetector(
    private val androidTransport: UsbTransport,
) {
    suspend fun detectAll(): List<CableInfo> {
        val merged = linkedMapOf<String, CableInfo>()
        for (cable in androidTransport.detectCables()) {
            merged[cable.vidPidHex] = cable
        }
        return merged.values.toList()
    }

    companion object {
        fun resolveEffectiveMode(
            selectedMode: LaunchMode,
            detectedCables: List<CableInfo>,
        ): LaunchMode {
            if (selectedMode != LaunchMode.AUTO) return selectedMode
            val knownCables = detectedCables.filter { CableCatalog.lookup(it.vendorId, it.productId) != null || it.vendorId == 0x0403 }
            val pool = knownCables.ifEmpty { detectedCables }
            val preferred = pool.firstOrNull { it.cableType == CableType.STM32_HID }
                ?: pool.firstOrNull { it.cableType == CableType.FTDI_SERIAL }
            return preferred?.recommendedMode ?: LaunchMode.DIRECT_EXE
        }

        fun detectMissingHelper(
            selectedMode: LaunchMode,
            detectedCables: List<CableInfo>,
            install: AppInstallSummary,
        ): MissingHelperSuggestion? {
            val effectiveMode = resolveEffectiveMode(selectedMode, detectedCables)
            return when {
                effectiveMode == LaunchMode.SERIAL_HELPER && !install.hasSerialHelper -> {
                    val cable = detectedCables.firstOrNull { it.recommendedMode == LaunchMode.SERIAL_HELPER }
                        ?: detectedCables.firstOrNull { it.cableType == CableType.FTDI_SERIAL }
                    MissingHelperSuggestion(LaunchMode.SERIAL_HELPER, cable)
                }
                effectiveMode == LaunchMode.HID_HELPER && !install.hasHidHelper -> {
                    val cable = detectedCables.firstOrNull { it.recommendedMode == LaunchMode.HID_HELPER }
                        ?: detectedCables.firstOrNull { it.cableType == CableType.STM32_HID }
                    MissingHelperSuggestion(LaunchMode.HID_HELPER, cable)
                }
                else -> null
            }
        }

        fun shouldSuggestOptionalHelper(
            selectedMode: LaunchMode,
            detectedCables: List<CableInfo>,
            install: AppInstallSummary,
        ): Boolean {
            if (selectedMode != LaunchMode.AUTO) return false
            if (install.hasSerialHelper || install.hasHidHelper) return false
            if (detectMissingHelper(selectedMode, detectedCables, install) != null) return false
            val exeLower = install.primaryExeName.lowercase(Locale.US)
            if (exeLower.isNotBlank() && !exeLower.startsWith("vcds")) return false
            if (detectedCables.isNotEmpty() && detectedCables.all { it.recommendedMode == LaunchMode.DIRECT_EXE }) {
                return false
            }
            return true
        }
    }
}
