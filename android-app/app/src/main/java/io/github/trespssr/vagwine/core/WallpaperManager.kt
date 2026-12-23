package io.github.trespssr.vagwine.core

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ImageDecoder
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Shader
import android.net.Uri
import android.os.Build
import io.github.trespssr.vagwine.BuildConfig
import io.github.trespssr.vagwine.model.AppSettings
import io.github.trespssr.vagwine.model.WallpaperMode
import io.github.trespssr.vagwine.x11.NativeX11Wallpaper
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.max
import kotlin.math.min

object WallpaperManager {
    private const val ASSET_WALLPAPER_STUDIO = "wallpapers/wp_studio.jpg"
    private const val ASSET_WALLPAPER_GARAGE = "wallpapers/wp_garage.jpg"
    private const val CUSTOM_WALLPAPER_NAME = "wallpaper-custom.jpg"
    private const val WINE_BMP_REL = "drive_c/windows/vagwine-wallpaper.bmp"
    private const val WINE_BMP_STAMP_FILE = ".vagwine-wallpaper-bmp-stamp"
    private const val WINE_BMP_WIN_PATH = "C:\\\\windows\\\\vagwine-wallpaper.bmp"

    private const val SECTION_DESKTOP = "Control Panel\\\\Desktop"
    private const val SECTION_COLORS = "Control Panel\\\\Colors"
    private const val SECTION_X11_DRIVER = "Software\\\\Wine\\\\X11 Driver"

    fun customWallpaperFile(context: Context): File = File(context.filesDir, CUSTOM_WALLPAPER_NAME)

    fun hasCustomWallpaper(context: Context): Boolean = customWallpaperFile(context).let {
        it.isFile && it.length() > 0L
    }

    fun importCustomWallpaper(context: Context, uri: Uri): Boolean = runCatching {
        val localFile = if (uri.scheme == "file") uri.path?.let(::File) else null
        val bmp = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            val source = if (localFile != null) {
                ImageDecoder.createSource(localFile)
            } else {
                ImageDecoder.createSource(context.contentResolver, uri)
            }
            ImageDecoder.decodeBitmap(source) { decoder, info, _ ->
                decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                val maxDim = max(info.size.width, info.size.height)
                if (maxDim > 1920) {
                    val scale = 1920f / maxDim.toFloat()
                    decoder.setTargetSize(
                        (info.size.width * scale).toInt().coerceAtLeast(1),
                        (info.size.height * scale).toInt().coerceAtLeast(1),
                    )
                }
            }
        } else {
            val openStream = {
                if (localFile != null) {
                    localFile.takeIf(File::isFile)?.inputStream()
                } else {
                    context.contentResolver.openInputStream(uri)
                }
            }
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            openStream()?.use {
                BitmapFactory.decodeStream(it, null, bounds)
            }
            val maxDim = max(bounds.outWidth, bounds.outHeight)
            var sample = 1
            while (maxDim / sample > 1920) {
                sample *= 2
            }
            val decodeOpts = BitmapFactory.Options().apply { inSampleSize = sample }
            openStream()?.use {
                BitmapFactory.decodeStream(it, null, decodeOpts)
            }
        } ?: return@runCatching false

        val dst = customWallpaperFile(context)
        val tmp = File(dst.parentFile, "$CUSTOM_WALLPAPER_NAME.tmp")
        try {
            val compressed = tmp.outputStream().use { out ->
                bmp.compress(Bitmap.CompressFormat.JPEG, 92, out)
            }
            if (!compressed || !tmp.isFile || tmp.length() == 0L) {
                return@runCatching false
            }
            if (!tmp.renameTo(dst)) {
                tmp.copyTo(dst, overwrite = true)
                tmp.delete()
            }
            true
        } finally {
            bmp.recycle()
            if (tmp.exists()) tmp.delete()
        }
    }.getOrDefault(false)

    fun renderWallpaperBitmap(
        context: Context,
        mode: WallpaperMode,
        width: Int,
        height: Int,
    ): Bitmap {
        val w = width.coerceIn(64, 2048)
        val h = height.coerceIn(64, 2048)
        return when (mode) {
            WallpaperMode.BLACK -> pureBlackBitmap(w, h)
            WallpaperMode.DEFAULT ->
                loadOledFramedAsset(context, ASSET_WALLPAPER_STUDIO, w, h) ?: pureBlackBitmap(w, h)
            WallpaperMode.GARAGE ->
                loadOledFramedAsset(context, ASSET_WALLPAPER_GARAGE, w, h) ?: pureBlackBitmap(w, h)
            WallpaperMode.CUSTOM -> {
                loadCenterCroppedCustom(context, w, h)
                    ?: loadOledFramedAsset(context, ASSET_WALLPAPER_STUDIO, w, h)
                    ?: pureBlackBitmap(w, h)
            }
        }
    }

    private fun pureBlackBitmap(width: Int, height: Int): Bitmap =
        Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888).apply {
            eraseColor(Color.BLACK)
        }

    private fun loadCenterCroppedCustom(context: Context, targetW: Int, targetH: Int): Bitmap? {
        val file = customWallpaperFile(context)
        if (!file.isFile) return null
        return runCatching {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(file.absolutePath, bounds)
            val srcW = bounds.outWidth
            val srcH = bounds.outHeight
            if (srcW <= 0 || srcH <= 0) return null

            var sample = 1
            while (srcW / (sample * 2) >= targetW && srcH / (sample * 2) >= targetH) {
                sample *= 2
            }
            val src = BitmapFactory.decodeFile(
                file.absolutePath,
                BitmapFactory.Options().apply { inSampleSize = sample },
            ) ?: return null

            try {
                val out = Bitmap.createBitmap(targetW, targetH, Bitmap.Config.ARGB_8888)
                val canvas = Canvas(out)
                canvas.drawColor(Color.BLACK)
                val scale = max(targetW.toFloat() / src.width, targetH.toFloat() / src.height)
                val drawW = src.width * scale
                val drawH = src.height * scale
                val left = (targetW - drawW) * 0.5f
                val top = (targetH - drawH) * 0.5f
                val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
                val dstRect = android.graphics.RectF(left, top, left + drawW, top + drawH)
                canvas.drawBitmap(src, null, dstRect, paint)
                out
            } finally {
                src.recycle()
            }
        }.getOrNull()
    }

    /**
     * Decodes a bundled dark studio asset and frames it uncropped inside a pure OLED #000000
     * canvas, softly feathering its outer margins so there is no rectangular seam in either
     * portrait phones or landscape head units.
     */
    private fun loadOledFramedAsset(
        context: Context,
        assetPath: String,
        targetW: Int,
        targetH: Int,
    ): Bitmap? = runCatching {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        context.assets.open(assetPath).use { BitmapFactory.decodeStream(it, null, bounds) }
        val srcW = bounds.outWidth
        val srcH = bounds.outHeight
        if (srcW <= 0 || srcH <= 0) return null

        var sample = 1
        while (srcW / (sample * 2) >= targetW && srcH / (sample * 2) >= targetH) {
            sample *= 2
        }
        val decodeOpts = BitmapFactory.Options().apply { inSampleSize = sample }
        val src = context.assets.open(assetPath).use {
            BitmapFactory.decodeStream(it, null, decodeOpts)
        } ?: return null

        try {
            val out = Bitmap.createBitmap(targetW, targetH, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(out)
            canvas.drawColor(Color.BLACK)

            val scale = min(targetW.toFloat() / src.width, targetH.toFloat() / src.height)
            val drawW = src.width * scale
            val drawH = src.height * scale
            val left = (targetW - drawW) * 0.5f
            val top = (targetH - drawH) * (if (targetH > targetW) 0.60f else 0.50f)
            val right = left + drawW
            val bottom = top + drawH

            val imgPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
            canvas.drawBitmap(src, null, android.graphics.RectF(left, top, right, bottom), imgPaint)

            // Feather the studio frame into pure #000000 so no square border edge appears.
            val fadeY = max(16f, drawH * 0.12f)
            if (top > 1f) {
                val topFade = Paint().apply {
                    shader = LinearGradient(
                        0f, top, 0f, top + fadeY,
                        Color.BLACK, Color.TRANSPARENT, Shader.TileMode.CLAMP,
                    )
                }
                canvas.drawRect(left, top, right, top + fadeY, topFade)
            }
            if (targetH - bottom > 1f) {
                val bottomFade = Paint().apply {
                    shader = LinearGradient(
                        0f, bottom - fadeY, 0f, bottom,
                        Color.TRANSPARENT, Color.BLACK, Shader.TileMode.CLAMP,
                    )
                }
                canvas.drawRect(left, bottom - fadeY, right, bottom, bottomFade)
            }
            val fadeX = max(16f, drawW * 0.12f)
            if (left > 1f) {
                val leftFade = Paint().apply {
                    shader = LinearGradient(
                        left, 0f, left + fadeX, 0f,
                        Color.BLACK, Color.TRANSPARENT, Shader.TileMode.CLAMP,
                    )
                }
                canvas.drawRect(left, top, left + fadeX, bottom, leftFade)
            }
            if (targetW - right > 1f) {
                val rightFade = Paint().apply {
                    shader = LinearGradient(
                        right - fadeX, 0f, right, 0f,
                        Color.TRANSPARENT, Color.BLACK, Shader.TileMode.CLAMP,
                    )
                }
                canvas.drawRect(right - fadeX, top, right, bottom, rightFade)
            }
            out
        } finally {
            src.recycle()
        }
    }.getOrNull()

    fun applyX11RootWallpaper(
        context: Context,
        socketPath: String,
        width: Int,
        height: Int,
        mode: WallpaperMode,
        previousPixmapId: Int,
    ): Int {
        val w = width.coerceIn(64, 2048)
        val h = height.coerceIn(64, 2048)
        return runCatching {
            val bmp = renderWallpaperBitmap(context, mode, w, h)
            try {
                val pixels = IntArray(w * h)
                bmp.getPixels(pixels, 0, w, 0, 0, w, h)
                NativeX11Wallpaper.setRootWallpaper(socketPath, w, h, pixels, previousPixmapId)
            } finally {
                bmp.recycle()
            }
        }.getOrDefault(0)
    }

    fun encodeBmp24(width: Int, height: Int, argbPixels: IntArray): ByteArray {
        require(width > 0 && height > 0) { "BMP dimensions must be positive" }
        require(argbPixels.size >= width * height) { "Insufficient pixel data" }
        val rowBytes = width * 3
        val paddedRowBytes = (rowBytes + 3) and 3.inv()
        val pixelDataSize = paddedRowBytes * height
        val fileSize = 54 + pixelDataSize

        val out = ByteArrayOutputStream(fileSize)
        val hdr = ByteBuffer.allocate(54).order(ByteOrder.LITTLE_ENDIAN)
        // BITMAPFILEHEADER (14 bytes)
        hdr.put('B'.code.toByte())
        hdr.put('M'.code.toByte())
        hdr.putInt(fileSize)
        hdr.putShort(0)
        hdr.putShort(0)
        hdr.putInt(54)
        // BITMAPINFOHEADER (40 bytes)
        hdr.putInt(40)
        hdr.putInt(width)
        hdr.putInt(height)
        hdr.putShort(1)
        hdr.putShort(24)
        hdr.putInt(0)
        hdr.putInt(pixelDataSize)
        hdr.putInt(2835)
        hdr.putInt(2835)
        hdr.putInt(0)
        hdr.putInt(0)
        out.write(hdr.array())

        val rowBuf = ByteArray(paddedRowBytes)
        for (y in (height - 1) downTo 0) {
            val rowStart = y * width
            var dst = 0
            for (x in 0 until width) {
                val px = argbPixels[rowStart + x]
                rowBuf[dst++] = (px and 0xFF).toByte()
                rowBuf[dst++] = ((px ushr 8) and 0xFF).toByte()
                rowBuf[dst++] = ((px ushr 16) and 0xFF).toByte()
            }
            while (dst < paddedRowBytes) {
                rowBuf[dst++] = 0
            }
            out.write(rowBuf)
        }
        return out.toByteArray()
    }

    fun patchUserRegWallpaper(content: String, bmpWindowsPath: String?): String {
        val desktopUpdates = linkedMapOf(
            "Wallpaper" to (bmpWindowsPath ?: ""),
            "WallpaperStyle" to "10",
            "TileWallpaper" to "0",
        )
        val colorUpdates = linkedMapOf(
            "Background" to "0 0 0",
        )
        // Bare libXlorie has no external window manager; setting Managed=N + Decorated=N lets
        // Wine draw classic Windows title bars and drag frames natively in Full Screen mode.
        val x11DriverUpdates = linkedMapOf(
            "Managed" to "N",
            "Decorated" to "N",
        )
        val step1 = WineLocaleManager.patchSection(content, SECTION_DESKTOP, desktopUpdates)
        val step2 = WineLocaleManager.patchSection(step1, SECTION_COLORS, colorUpdates)
        return WineLocaleManager.patchSection(step2, SECTION_X11_DRIVER, x11DriverUpdates)
    }

    internal fun expectedBmpFileSize(width: Int, height: Int): Long {
        val paddedRowBytes = ((width * 3) + 3) and 3.inv()
        return 54L + paddedRowBytes.toLong() * height.toLong()
    }

    internal fun bmpCacheStamp(
        mode: WallpaperMode,
        width: Int,
        height: Int,
        sourceMtime: Long,
        sourceSize: Long,
        appVersionCode: Int = BuildConfig.VERSION_CODE,
    ): String = "${mode.id}|$width|$height|$sourceMtime|$sourceSize|$appVersionCode"

    fun syncWineDesktopWallpaper(
        context: Context,
        prefixDir: File,
        settings: AppSettings,
        onBeforeWrite: (() -> Unit)? = null,
        onLog: (String) -> Unit,
    ) {
        val userReg = File(prefixDir, "user.reg")
        if (!userReg.isFile) return

        val isVirtualDesktop = settings.geometryPreset.isNotBlank()
        val bmpFile = File(prefixDir, WINE_BMP_REL)
        val bmpStampFile = File(prefixDir, WINE_BMP_STAMP_FILE)
        val desiredWinPath = if (isVirtualDesktop && settings.wallpaperMode != WallpaperMode.BLACK) {
            val parts = settings.geometryPreset.lowercase().split("x")
            val w = parts.getOrNull(0)?.toIntOrNull()?.coerceIn(640, 1920) ?: 1024
            val h = parts.getOrNull(1)?.toIntOrNull()?.coerceIn(480, 1200) ?: 768
            val customFile = if (settings.wallpaperMode == WallpaperMode.CUSTOM) customWallpaperFile(context) else null
            val srcMtime = customFile?.takeIf { it.isFile }?.lastModified() ?: 0L
            val srcSize = customFile?.takeIf { it.isFile }?.length() ?: 0L
            val expectedStamp = bmpCacheStamp(settings.wallpaperMode, w, h, srcMtime, srcSize)
            val stampMatches = bmpFile.isFile &&
                bmpFile.length() == expectedBmpFileSize(w, h) &&
                bmpStampFile.isFile &&
                runCatching { bmpStampFile.readText(Charsets.UTF_8).trim() == expectedStamp }.getOrDefault(false)
            if (!stampMatches) {
                val bmp = renderWallpaperBitmap(context, settings.wallpaperMode, w, h)
                try {
                    val pixels = IntArray(w * h)
                    bmp.getPixels(pixels, 0, w, 0, 0, w, h)
                    val bytes = encodeBmp24(w, h, pixels)
                    WineRuntimeUtils.writeBytesAtomicallyIfChanged(bmpFile, bytes, executable = false)
                } finally {
                    bmp.recycle()
                }
                if (bmpFile.isFile) {
                    runCatching { bmpStampFile.writeText(expectedStamp, Charsets.UTF_8) }
                }
            }
            WINE_BMP_WIN_PATH
        } else {
            if (bmpFile.isFile) runCatching { bmpFile.delete() }
            if (bmpStampFile.isFile) runCatching { bmpStampFile.delete() }
            null
        }

        val origUser = userReg.readText(Charsets.UTF_8)
        if (patchUserRegWallpaper(origUser, desiredWinPath) != origUser) {
            onBeforeWrite?.invoke()
            val freshUser = if (userReg.isFile) userReg.readText(Charsets.UTF_8) else origUser
            val nextUser = patchUserRegWallpaper(freshUser, desiredWinPath)
            if (nextUser != freshUser) {
                WineLocaleManager.writeTextPreservingMode(userReg, nextUser)
                onLog("[wallpaper] Updated virtual desktop backdrop (${settings.wallpaperMode.id})")
            }
        }
    }
}
