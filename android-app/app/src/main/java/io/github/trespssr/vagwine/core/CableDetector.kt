package io.github.trespssr.vagwine.core

import io.github.trespssr.vagwine.model.CableInfo
import io.github.trespssr.vagwine.model.CableType
import io.github.trespssr.vagwine.model.LaunchMode
import io.github.trespssr.vagwine.usb.UsbTransport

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
        (0x0403 to 0xFA30) to CableSpec(
            type = CableType.FTDI_SERIAL,
            mode = LaunchMode.SERIAL_HELPER,
            defaultName = "FTDI Serial Interface (FA30)",
        ),
        (0x0403 to 0x6001) to CableSpec(
            type = CableType.FTDI_SERIAL,
            mode = LaunchMode.SERIAL_HELPER,
            defaultName = "FTDI FT232R Serial",
        ),
    )

    fun lookup(vendorId: Int, productId: Int): CableSpec? = knownSpecs[vendorId to productId]

    fun isDirectFtdiD2xx(vendorId: Int, productId: Int): Boolean =
        vendorId == 0x0403 && productId in setOf(0xFA20, 0xFA23, 0xFA24, 0xFA25, 0xFA30)

    fun allKnownVidPids(): List<Pair<Int, Int>> = knownSpecs.keys.toList()
}

class CableDetector(
    private val androidTransport: UsbTransport,
    private val rootTransport: UsbTransport,
) {
    suspend fun detectAll(includeRoot: Boolean = false): List<CableInfo> {
        val merged = linkedMapOf<String, CableInfo>()
        for (cable in androidTransport.detectCables()) {
            merged[cable.vidPidHex] = cable
        }
        if (includeRoot) {
            for (cable in rootTransport.detectCables()) {
                val prev = merged[cable.vidPidHex]
                merged[cable.vidPidHex] = if (prev != null && cable.deviceNode != null) {
                    val prevNeedsPerm = prev.deviceNode?.contains("needs USB permission") == true
                    val nextNode = if (prevNeedsPerm) {
                        "${cable.deviceNode} (needs USB permission)"
                    } else {
                        cable.deviceNode
                    }
                    prev.copy(deviceNode = nextNode)
                } else {
                    prev ?: cable
                }
            }
        }
        return merged.values.toList()
    }

    companion object {
        fun resolveEffectiveMode(
            selectedMode: LaunchMode,
            detectedCables: List<CableInfo>,
        ): LaunchMode {
            if (selectedMode != LaunchMode.AUTO) return selectedMode
            val preferred = detectedCables.firstOrNull { it.cableType == CableType.STM32_HID }
                ?: detectedCables.firstOrNull { it.cableType == CableType.FTDI_SERIAL }
            return preferred?.recommendedMode ?: LaunchMode.DIRECT_EXE
        }
    }
}
