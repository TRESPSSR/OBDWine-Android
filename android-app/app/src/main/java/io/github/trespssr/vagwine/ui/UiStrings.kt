package io.github.trespssr.vagwine.ui

import androidx.annotation.StringRes
import io.github.trespssr.vagwine.R
import io.github.trespssr.vagwine.model.AppLocaleMode
import io.github.trespssr.vagwine.model.DiagnosticPreset
import io.github.trespssr.vagwine.model.FtdiBridgeMode
import io.github.trespssr.vagwine.model.LaunchMode
import io.github.trespssr.vagwine.model.WallpaperMode

@StringRes
fun LaunchMode.titleRes(): Int = when (this) {
    LaunchMode.AUTO -> R.string.mode_auto_title
    LaunchMode.DIRECT_EXE -> R.string.mode_direct_title
    LaunchMode.SERIAL_HELPER -> R.string.mode_serial_title
    LaunchMode.HID_HELPER -> R.string.mode_hid_title
}

@StringRes
fun LaunchMode.subtitleRes(): Int = when (this) {
    LaunchMode.AUTO -> R.string.mode_auto_desc
    LaunchMode.DIRECT_EXE -> R.string.mode_direct_desc
    LaunchMode.SERIAL_HELPER -> R.string.mode_serial_desc
    LaunchMode.HID_HELPER -> R.string.mode_hid_desc
}

@StringRes
fun WallpaperMode.labelRes(): Int = when (this) {
    WallpaperMode.DEFAULT -> R.string.wallpaper_default_label
    WallpaperMode.GARAGE -> R.string.wallpaper_garage_label
    WallpaperMode.CUSTOM -> R.string.wallpaper_custom_label
    WallpaperMode.BLACK -> R.string.wallpaper_black_label
}

@StringRes
fun AppLocaleMode.labelRes(): Int = when (this) {
    AppLocaleMode.AUTO -> R.string.locale_auto_label
    AppLocaleMode.LATIN -> R.string.locale_latin_label
    AppLocaleMode.CYRILLIC -> R.string.locale_cyrillic_label
}

@StringRes
fun AppLocaleMode.descriptionRes(): Int = when (this) {
    AppLocaleMode.AUTO -> R.string.locale_auto_desc
    AppLocaleMode.LATIN -> R.string.locale_latin_desc
    AppLocaleMode.CYRILLIC -> R.string.locale_cyrillic_desc
}

@StringRes
fun DiagnosticPreset.labelRes(): Int = when (this) {
    DiagnosticPreset.NORMAL -> R.string.diag_normal_label
    DiagnosticPreset.LOADER_CRASH -> R.string.diag_loader_label
    DiagnosticPreset.USB_HID_SERIAL -> R.string.diag_usb_label
}

@StringRes
fun DiagnosticPreset.descriptionRes(): Int = when (this) {
    DiagnosticPreset.NORMAL -> R.string.diag_normal_desc
    DiagnosticPreset.LOADER_CRASH -> R.string.diag_loader_desc
    DiagnosticPreset.USB_HID_SERIAL -> R.string.diag_usb_desc
}

@StringRes
fun FtdiBridgeMode.labelRes(): Int = when (this) {
    FtdiBridgeMode.AUTO -> R.string.ftdi_mode_auto_label
    FtdiBridgeMode.COM_PORT -> R.string.ftdi_mode_com_label
    FtdiBridgeMode.D2XX -> R.string.ftdi_mode_d2xx_label
}

@StringRes
fun FtdiBridgeMode.descriptionRes(): Int = when (this) {
    FtdiBridgeMode.AUTO -> R.string.ftdi_mode_auto_desc
    FtdiBridgeMode.COM_PORT -> R.string.ftdi_mode_com_desc
    FtdiBridgeMode.D2XX -> R.string.ftdi_mode_d2xx_desc
}
