package io.github.trespssr.vagwine.x11

import android.content.Context
import android.content.res.AssetManager
import com.termux.x11.CmdEntryPoint
import io.github.trespssr.vagwine.BuildConfig
import io.github.trespssr.vagwine.core.WineRuntimeUtils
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
    const val EXTRA_USB_STATE = "usb_state"

    const val USB_STATE_NONE = 0
    const val USB_STATE_CONNECTED = 1
    const val USB_STATE_DISCONNECTED = 2

    private const val FILE_USB_BANNER = "x11-usb-banner.txt"
    private const val FILE_GEOMETRY = "x11-geometry.txt"
    private const val FILE_WALLPAPER = "x11-wallpaper.txt"
    private const val XKB_STAMP_FILE = ".obdwine-xkb-version"

    private val wallpaperLock = Any()
    private var lastRootPixmapId = 0
    private var lastPaintedW = -1
    private var lastPaintedH = -1
    private var lastPaintedMode: WallpaperMode? = null
    private var lastPaintedCustomMtime = -1L

    fun resetWallpaperState() = synchronized(wallpaperLock) {
        lastRootPixmapId = 0
        lastPaintedW = -1
        lastPaintedH = -1
        lastPaintedMode = null
        lastPaintedCustomMtime = -1L
    }

    fun getWallpaperState(): WallpaperPaintState = synchronized(wallpaperLock) {
        WallpaperPaintState(
            pixmapId = lastRootPixmapId,
            width = lastPaintedW,
            height = lastPaintedH,
            mode = lastPaintedMode,
            customMtime = lastPaintedCustomMtime,
        )
    }

    fun updateWallpaperState(
        pixmapId: Int,
        width: Int,
        height: Int,
        mode: WallpaperMode,
        customMtime: Long,
    ) = synchronized(wallpaperLock) {
        lastRootPixmapId = pixmapId
        lastPaintedW = width
        lastPaintedH = height
        lastPaintedMode = mode
        lastPaintedCustomMtime = customMtime
    }

    data class WallpaperPaintState(
        val pixmapId: Int,
        val width: Int,
        val height: Int,
        val mode: WallpaperMode?,
        val customMtime: Long,
    )

    data class UsbBannerSnapshot(
        val label: String,
        val state: Int,
    ) {
        val connected: Boolean get() = state == USB_STATE_CONNECTED
        val disconnected: Boolean get() = state == USB_STATE_DISCONNECTED
    }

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

    fun persistUsbBanner(context: Context, label: String, state: Int) {
        runCatching {
            writeFileAtomically(
                File(context.cacheDir, FILE_USB_BANNER),
                "$state|$label",
            )
        }
    }

    fun persistUsbBanner(context: Context, label: String, connected: Boolean) {
        persistUsbBanner(context, label, if (connected) USB_STATE_CONNECTED else USB_STATE_NONE)
    }

    fun readPersistedUsbBannerState(context: Context, defaultNoneLabel: String): UsbBannerSnapshot {
        val raw = runCatching {
            val f = File(context.cacheDir, FILE_USB_BANNER)
            if (f.isFile) f.readText(Charsets.UTF_8) else null
        }.getOrNull() ?: return UsbBannerSnapshot(defaultNoneLabel, USB_STATE_NONE)
        val sep = raw.indexOf('|')
        if (sep <= 0) return UsbBannerSnapshot(defaultNoneLabel, USB_STATE_NONE)
        val state = raw.substring(0, sep).trim().toIntOrNull() ?: USB_STATE_NONE
        val label = raw.substring(sep + 1).trim().ifEmpty { defaultNoneLabel }
        return UsbBannerSnapshot(label, state)
    }

    fun readPersistedUsbBanner(context: Context): Pair<String, Boolean> {
        val snap = readPersistedUsbBannerState(context, "USB: none")
        return snap.label to snap.connected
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
        val expectedStamp = WineRuntimeUtils.currentApkAssetStamp(context)
            ?: "${BuildConfig.VERSION_CODE}:${BuildConfig.VERSION_NAME}"
        val target = File(context.filesDir, "xkb")
        val stampFile = File(target, XKB_STAMP_FILE)
        val hasValidTarget = File(target, "rules/evdev").isFile &&
            File(target, "keycodes").isDirectory &&
            stampFile.isFile &&
            runCatching { stampFile.readText(Charsets.UTF_8).trim() == expectedStamp }.getOrDefault(false)
        if (hasValidTarget) return target

        val staging = File(context.filesDir, "xkb.staging")
        val oldDir = File(context.filesDir, "xkb.old")
        val extracted = runCatching {
            val topEntries = context.assets.list("xkb")
            if (topEntries.isNullOrEmpty()) return@runCatching null
            if (staging.exists()) staging.deleteRecursively()
            staging.mkdirs()
            copyAssetTree(context.assets, "xkb", staging)
            if (!File(staging, "rules/evdev").isFile) {
                staging.deleteRecursively()
                return@runCatching null
            }
            File(staging, XKB_STAMP_FILE).writeText(expectedStamp, Charsets.UTF_8)
            if (oldDir.exists()) oldDir.deleteRecursively()
            if (target.exists() && !target.renameTo(oldDir)) {
                target.deleteRecursively()
            }
            if (!staging.renameTo(target)) {
                if (oldDir.exists() && !target.exists()) oldDir.renameTo(target)
                staging.deleteRecursively()
                return@runCatching null
            }
            if (oldDir.exists()) oldDir.deleteRecursively()
            onLog("Extracted bundled XKB keymaps (v$expectedStamp) to ${target.absolutePath}")
            target
        }.onFailure { err ->
            runCatching { if (staging.exists()) staging.deleteRecursively() }
            onLog("Failed to extract bundled XKB assets: ${err.message}")
        }.getOrNull()
        if (extracted != null) return extracted

        val fallbacks = listOf(
            File(context.filesDir, "xkb"),
            File(context.filesDir, "wine/share/X11/xkb"),
            File(context.filesDir, "rootfs/usr/share/X11/xkb"),
        )
        return fallbacks.firstOrNull { File(it, "rules/evdev").isFile && File(it, "keycodes").isDirectory }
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
