package io.github.trespssr.vagwine.ui

import androidx.annotation.StringRes
import io.github.trespssr.vagwine.R
import io.github.trespssr.vagwine.model.AppLocaleMode
import io.github.trespssr.vagwine.model.CpuTranslator
import io.github.trespssr.vagwine.model.DiagnosticPreset
import io.github.trespssr.vagwine.model.ExecutionBackend
import io.github.trespssr.vagwine.model.LaunchMode
import io.github.trespssr.vagwine.model.X11Preference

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
fun ExecutionBackend.labelRes(): Int = when (this) {
    ExecutionBackend.BIONIC_ARM64EC -> R.string.backend_bionic_label
    ExecutionBackend.DIRECT_GLIBC -> R.string.backend_glibc_label
}

@StringRes
fun ExecutionBackend.descriptionRes(): Int = when (this) {
    ExecutionBackend.BIONIC_ARM64EC -> R.string.backend_bionic_desc
    ExecutionBackend.DIRECT_GLIBC -> R.string.backend_glibc_desc
}

@StringRes
fun CpuTranslator.labelRes(): Int = when (this) {
    CpuTranslator.WOWBOX64 -> R.string.translator_wowbox64_label
    CpuTranslator.FEXCORE -> R.string.translator_fexcore_label
}

@StringRes
fun CpuTranslator.descriptionRes(): Int = when (this) {
    CpuTranslator.WOWBOX64 -> R.string.translator_desc_wowbox64
    CpuTranslator.FEXCORE -> R.string.translator_desc_fexcore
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
fun X11Preference.labelRes(): Int = when (this) {
    X11Preference.AUTO -> R.string.x11_auto_label
    X11Preference.EMBEDDED_LORIE -> R.string.x11_lorie_label
    X11Preference.TERMUX_X11 -> R.string.x11_termux_label
}
