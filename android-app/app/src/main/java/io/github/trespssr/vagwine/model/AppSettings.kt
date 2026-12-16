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

enum class ExecutionBackend(val id: String, val label: String, val description: String) {
    DIRECT_GLIBC(
        id = "glibc",
        label = "Standard (No Root)",
        description = "Recommended mode. Runs without root access.",
    ),
    PROOT_FALLBACK(
        id = "proot",
        label = "Compatibility Sandbox",
        description = "Fallback mode if Standard mode has file path issues.",
    ),
    ROOT_CHROOT(
        id = "root",
        label = "Root Chroot",
        description = "Uses root access and a Linux folder on your device.",
    );

    companion object {
        fun fromId(id: String?): ExecutionBackend = entries.firstOrNull { it.id == id } ?: DIRECT_GLIBC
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
    val rootfsPath: String = DEFAULT_ROOTFS_PATH,
    val wineDir: String = DEFAULT_WINE_DIR,
    val winePrefix: String = DEFAULT_WINE_PREFIX,
    val x11Preference: X11Preference = X11Preference.AUTO,
    val executionBackend: ExecutionBackend = ExecutionBackend.DIRECT_GLIBC,
    val diagnosticPreset: DiagnosticPreset = DiagnosticPreset.NORMAL,
) {
    val useRootBackend: Boolean
        get() = executionBackend == ExecutionBackend.ROOT_CHROOT

    val normalizedRootfsPath: String
        get() = rootfsPath.trim().trimEnd('/').ifEmpty { DEFAULT_ROOTFS_PATH }

    fun effectiveRootfsPath(context: Context): String = if (useRootBackend) {
        normalizedRootfsPath
    } else {
        File(context.filesDir, "rootfs").absolutePath
    }

    companion object {
        const val DEFAULT_ROOTFS_PATH = "/data/local/vcds-rootfs"
        const val DEFAULT_WINE_DIR = "/opt/wine-11.18"
        const val DEFAULT_WINE_PREFIX = "/root/.local/share/vcds-wine"
        val GEOMETRY_PRESETS = listOf("1024x768", "1280x720", "1440x900", "")
    }
}
