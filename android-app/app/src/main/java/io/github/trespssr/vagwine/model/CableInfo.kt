package io.github.trespssr.vagwine.model

import java.util.Locale

enum class CableType(val label: String) {
    STM32_HID("STM32 USB-HID Adapter"),
    FTDI_SERIAL("FTDI USB-Serial Adapter"),
    UNKNOWN("Unrecognized USB Device"),
}

enum class TransportSource(val label: String) {
    USB_MANAGER("UsbManager"),
}

data class CableInfo(
    val vendorId: Int,
    val productId: Int,
    val productName: String,
    val cableType: CableType,
    val transportSource: TransportSource,
    val recommendedMode: LaunchMode,
    val deviceNode: String? = null,
    val needsPermission: Boolean = false,
) {
    val vidPidHex: String
        get() = "%04x:%04x".format(Locale.US, vendorId, productId)
}
