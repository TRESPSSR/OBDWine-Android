package io.github.trespssr.vagwine.model

enum class LaunchMode(
    val id: String,
    val title: String,
    val subtitle: String,
) {
    AUTO(
        id = "auto",
        title = "Auto",
        subtitle = "Detects your plugged-in USB cable automatically.",
    ),
    DIRECT_EXE(
        id = "direct",
        title = "Direct Launch",
        subtitle = "Runs the primary diagnostic executable directly.",
    ),
    SERIAL_HELPER(
        id = "serial_helper",
        title = "USB Serial Adapter",
        subtitle = "For FTDI USB-to-serial adapters with a helper executable.",
    ),
    HID_HELPER(
        id = "hid_helper",
        title = "USB HID Adapter",
        subtitle = "For STM32 USB-HID adapters with a helper executable.",
    );

    companion object {
        fun fromId(id: String?): LaunchMode = when (id) {
            "direct", "genuine" -> DIRECT_EXE
            "serial_helper", "vcdsloader" -> SERIAL_HELPER
            "hid_helper", "viiplus" -> HID_HELPER
            else -> entries.firstOrNull { it.id == id } ?: AUTO
        }
    }
}
