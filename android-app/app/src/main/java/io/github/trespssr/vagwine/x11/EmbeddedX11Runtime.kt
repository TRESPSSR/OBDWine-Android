package io.github.trespssr.vagwine.x11

import android.content.Context
import android.content.res.AssetManager
import com.termux.x11.CmdEntryPoint
import io.github.trespssr.vagwine.model.WallpaperMode
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Coordinates the embedded `libXlorie.so` X11 server inside the `:x11` process and holds
 * broadcast constants shared with `VagWineSessionService` (main process).
 */
object EmbeddedX11Runtime {
    const val ACTION_USB_STATUS_CHANGED = "io.github.trespssr.vagwine.x11.USB_STATUS_CHANGED"
    const val ACTION_SESSION_STOPPED = "io.github.trespssr.vagwine.x11.SESSION_STOPPED"
    const val ACTION_X11_READY = "io.github.trespssr.vagwine.x11.READY"
    const val EXTRA_USB_LABEL = "usb_label"
    const val EXTRA_USB_CONNECTED = "usb_connected"

    private const val FILE_USB_BANNER = "x11-usb-banner.txt"
    private const val FILE_GEOMETRY = "x11-geometry.txt"
    private const val FILE_WALLPAPER = "x11-wallpaper.txt"

    @Volatile
    var cmdEntryPoint: CmdEntryPoint? = null

    @Volatile
    var activeDisplayNumber: Int = 0

    @Volatile
    var serverStarted: Boolean = false

    val serverStartClaimed: AtomicBoolean = AtomicBoolean(false)

    private fun writeFileAtomically(file: File, content: String) {
        file.parentFile?.mkdirs()
        val tmp = File(file.parentFile, "${file.name}.tmp")
        tmp.writeText(content, Charsets.UTF_8)
        if (!tmp.renameTo(file)) {
            file.writeText(content, Charsets.UTF_8)
            tmp.delete()
        }
    }

    fun persistUsbBanner(context: Context, label: String, connected: Boolean) {
        runCatching {
            writeFileAtomically(
                File(context.cacheDir, FILE_USB_BANNER),
                "${if (connected) 1 else 0}|$label",
            )
        }
    }

    fun readPersistedUsbBanner(context: Context): Pair<String, Boolean> {
        val raw = runCatching {
            val f = File(context.cacheDir, FILE_USB_BANNER)
            if (f.isFile) f.readText(Charsets.UTF_8) else null
        }.getOrNull() ?: return "USB: none" to false
        val sep = raw.indexOf('|')
        if (sep <= 0) return "USB: none" to false
        val connected = raw.substring(0, sep).trim() == "1"
        val label = raw.substring(sep + 1).trim().ifEmpty { "USB: none" }
        return label to connected
    }

    fun persistGeometryPreset(context: Context, preset: String) {
        runCatching {
            writeFileAtomically(File(context.cacheDir, FILE_GEOMETRY), preset)
        }
    }

    fun readPersistedGeometryPreset(context: Context): String? = runCatching {
        val f = File(context.cacheDir, FILE_GEOMETRY)
        if (f.isFile) f.readText(Charsets.UTF_8).trim() else null
    }.getOrNull()

    fun persistWallpaperConfig(context: Context, mode: WallpaperMode) {
        runCatching {
            writeFileAtomically(File(context.cacheDir, FILE_WALLPAPER), mode.id)
        }
    }

    fun readPersistedWallpaperMode(context: Context): WallpaperMode = runCatching {
        val f = File(context.cacheDir, FILE_WALLPAPER)
        if (f.isFile) WallpaperMode.fromId(f.readText(Charsets.UTF_8).trim()) else WallpaperMode.DEFAULT
    }.getOrDefault(WallpaperMode.DEFAULT)

    fun resolveOrExtractXkbDir(context: Context, onLog: (String) -> Unit): File? {
        val candidates = listOf(
            File(context.filesDir, "xkb"),
            File(context.filesDir, "wine/share/X11/xkb"),
            File(context.filesDir, "rootfs/usr/share/X11/xkb"),
        )
        candidates.firstOrNull { File(it, "rules/evdev").isFile && File(it, "keycodes").isDirectory }
            ?.let { return it }

        val target = File(context.filesDir, "xkb")
        return runCatching {
            val topEntries = context.assets.list("xkb")
            if (topEntries.isNullOrEmpty()) return@runCatching null
            copyAssetTree(context.assets, "xkb", target)
            if (File(target, "rules/evdev").isFile) {
                onLog("Extracted bundled XKB keymaps to ${target.absolutePath}")
                target
            } else {
                null
            }
        }.onFailure { err ->
            onLog("Failed to extract bundled XKB assets: ${err.message}")
        }.getOrNull()
    }

    private fun copyAssetTree(assets: AssetManager, assetPath: String, dest: File) {
        val children = assets.list(assetPath)
        if (children.isNullOrEmpty()) {
            dest.parentFile?.mkdirs()
            assets.open(assetPath).use { input ->
                FileOutputStream(dest).use { output -> input.copyTo(output) }
            }
            return
        }
        dest.mkdirs()
        for (child in children) {
            copyAssetTree(assets, "$assetPath/$child", File(dest, child))
        }
    }
}
