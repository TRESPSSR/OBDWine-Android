package io.github.trespssr.vagwine.model

import android.content.Context
import java.io.File

enum class WallpaperMode(val id: String) {
    DEFAULT("default"),
    GARAGE("garage"),
    CUSTOM("custom"),
    BLACK("black");

    companion object {
        fun fromId(id: String?): WallpaperMode = entries.firstOrNull { it.id == id } ?: DEFAULT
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

enum class FtdiBridgeMode(val id: String) {
    AUTO("auto"),
    COM_PORT("com_port"),
    D2XX("d2xx");

    companion object {
        fun fromId(id: String?): FtdiBridgeMode = entries.firstOrNull { it.id == id } ?: AUTO
    }
}

enum class DiagnosticPreset(
    val id: String,
    val label: String,
    val wineDebug: String,
) {
    NORMAL("normal", "Normal", "-all,err+winediag,err+module,err+process,err+mscoree,err+oledb"),
    LOADER_CRASH("loader", "Crash Details", "+process,+seh,err+all"),
    USB_HID_SERIAL("usb", "USB Traffic", "+hid,+comm,err+all");

    companion object {
        fun fromId(id: String?): DiagnosticPreset = entries.firstOrNull { it.id == id } ?: NORMAL
    }
}

data class AppSettings(
    val launchMode: LaunchMode = LaunchMode.AUTO,
    val geometryPreset: String = "",
    val wallpaperMode: WallpaperMode = WallpaperMode.DEFAULT,
    val allowNet: Boolean = false,
    val diagnosticPreset: DiagnosticPreset = DiagnosticPreset.NORMAL,
    val localeMode: AppLocaleMode = AppLocaleMode.AUTO,
    val useBuiltInFilePicker: Boolean = false,
    val checkUpdatesOnStartup: Boolean = true,
    val customTargetExePath: String = "",
    val customLaunchArgs: String = "",
    val ftdiBridgeMode: FtdiBridgeMode = FtdiBridgeMode.AUTO,
) {
    fun effectiveBionicWineDir(context: Context): String = File(context.filesDir, "wine").absolutePath
    fun effectiveBionicPrefixDir(context: Context): String = File(context.filesDir, "wine-prefix").absolutePath

    companion object {
        val GEOMETRY_PRESETS = listOf("", "1024x768", "1280x720", "1440x900")
    }
}
