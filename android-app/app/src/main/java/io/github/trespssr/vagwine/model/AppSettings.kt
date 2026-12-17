package io.github.trespssr.vagwine.model

import android.content.Context
import java.io.File

enum class X11Preference(val id: String, val label: String) {
    AUTO("auto", "Auto"),
    EMBEDDED_LORIE("lorie", "Built-in Screen"),
    TERMUX_X11("termux", "Termux:X11");

    companion object {
        fun fromId(id: String?): X11Preference = entries.firstOrNull { it.id == id } ?: AUTO
    }
}

enum class AppLocaleMode(
    val id: String,
    val label: String,
    val description: String,
) {
    AUTO(
        id = "auto",
        label = "Auto",
        description = "Detects Russian / Cyrillic builds automatically (CP1251); otherwise uses Western (CP1252).",
    ),
    LATIN(
        id = "latin",
        label = "Western (CP1252)",
        description = "English / Western European encoding (C.UTF-8, ACP 1252).",
    ),
    CYRILLIC(
        id = "cyrillic",
        label = "Russian (CP1251)",
        description = "Forces Russian Cyrillic encoding (ru_RU.UTF-8, ACP 1251) to prevent '?????' text.",
    );

    companion object {
        fun fromId(id: String?): AppLocaleMode = entries.firstOrNull { it.id == id } ?: AUTO
    }
}

enum class ExecutionBackend(val id: String, val label: String, val description: String) {
    BIONIC_ARM64EC(
        id = "bionic",
        label = "Native Bionic ARM64EC",
        description = "Single-layer Android Bionic Wine 11.18 with native USB HID & pluggable WowBox64 / FEXCore.",
    ),
    DIRECT_GLIBC(
        id = "glibc",
        label = "Legacy Direct Glibc",
        description = "Stable fallback mode using bundled Bookworm glibc + Box64 + Wine 11.18.",
    );

    companion object {
        fun fromId(id: String?): ExecutionBackend = when (id) {
            "bionic" -> BIONIC_ARM64EC
            else -> DIRECT_GLIBC
        }
    }
}

enum class CpuTranslator(
    val id: String,
    val hoDll32: String,
    val hoDll64: String,
) {
    WOWBOX64(
        id = "wowbox64",
        hoDll32 = "wowbox64.dll",
        hoDll64 = "libarm64ecfex.dll",
    ),
    FEXCORE(
        id = "fexcore",
        hoDll32 = "libwow64fex.dll",
        hoDll64 = "libarm64ecfex.dll",
    );

    companion object {
        fun fromId(id: String?): CpuTranslator = entries.firstOrNull { it.id == id } ?: WOWBOX64
    }
}

enum class DiagnosticPreset(
    val id: String,
    val label: String,
    val wineDebug: String,
    val box64Log: String,
) {
    NORMAL("normal", "Normal", "err+all,fixme-all", "0"),
    LOADER_CRASH("loader", "Crash Details", "+process,+seh,err+all", "1"),
    USB_HID_SERIAL("usb", "USB Traffic", "+hid,+comm,err+all", "0");

    companion object {
        fun fromId(id: String?): DiagnosticPreset = entries.firstOrNull { it.id == id } ?: NORMAL
    }
}

data class AppSettings(
    val launchMode: LaunchMode = LaunchMode.AUTO,
    val geometryPreset: String = "1024x768",
    val safeDynarec: Boolean = false,
    val interpreter: Boolean = false,
    val allowNet: Boolean = false,
    val wineDir: String = DEFAULT_WINE_DIR,
    val winePrefix: String = DEFAULT_WINE_PREFIX,
    val x11Preference: X11Preference = X11Preference.EMBEDDED_LORIE,
    val executionBackend: ExecutionBackend = ExecutionBackend.DIRECT_GLIBC,
    val cpuTranslator: CpuTranslator = CpuTranslator.WOWBOX64,
    val diagnosticPreset: DiagnosticPreset = DiagnosticPreset.NORMAL,
    val localeMode: AppLocaleMode = AppLocaleMode.AUTO,
) {
    fun effectiveRootfsPath(context: Context): String = File(context.filesDir, "rootfs").absolutePath
    fun effectiveBionicWineDir(context: Context): String = File(context.filesDir, "wine").absolutePath
    fun effectiveBionicPrefixDir(context: Context): String = File(context.filesDir, "wine-prefix").absolutePath

    companion object {
        const val DEFAULT_WINE_DIR = "/opt/wine-11.18"
        const val DEFAULT_WINE_PREFIX = "/root/.local/share/vcds-wine"
        val GEOMETRY_PRESETS = listOf("1024x768", "1280x720", "1440x900", "")
    }
}
