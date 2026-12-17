package io.github.trespssr.vagwine.core

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RadialGradient
import android.graphics.Shader
import android.net.Uri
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
    private const val CUSTOM_WALLPAPER_NAME = "wallpaper-custom.jpg"
    private const val WINE_BMP_REL = "drive_c/windows/vagwine-wallpaper.bmp"
    private const val WINE_BMP_WIN_PATH = "C:\\\\windows\\\\vagwine-wallpaper.bmp"

    private const val SECTION_DESKTOP = "Control Panel\\\\Desktop"
    private const val SECTION_COLORS = "Control Panel\\\\Colors"

    fun customWallpaperFile(context: Context): File = File(context.filesDir, CUSTOM_WALLPAPER_NAME)

    fun hasCustomWallpaper(context: Context): Boolean = customWallpaperFile(context).let {
        it.isFile && it.length() > 0L
    }

    fun importCustomWallpaper(context: Context, uri: Uri): Boolean = runCatching {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        context.contentResolver.openInputStream(uri)?.use {
            BitmapFactory.decodeStream(it, null, bounds)
        }
        val maxDim = max(bounds.outWidth, bounds.outHeight)
        var sample = 1
        while (maxDim / sample > 1920) {
            sample *= 2
        }
        val decodeOpts = BitmapFactory.Options().apply { inSampleSize = sample }
        val bmp = context.contentResolver.openInputStream(uri)?.use {
            BitmapFactory.decodeStream(it, null, decodeOpts)
        } ?: return@runCatching false

        val dst = customWallpaperFile(context)
        val tmp = File(dst.parentFile, "$CUSTOM_WALLPAPER_NAME.tmp")
        try {
            tmp.outputStream().use { out ->
                bmp.compress(Bitmap.CompressFormat.JPEG, 92, out)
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
            WallpaperMode.BLACK -> Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888).apply {
                eraseColor(Color.BLACK)
            }
            WallpaperMode.CUSTOM -> {
                val custom = loadCenterCroppedCustom(context, w, h)
                custom ?: renderDefaultCoupeWallpaper(w, h)
            }
            WallpaperMode.DEFAULT -> renderDefaultCoupeWallpaper(w, h)
        }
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
     * Procedurally renders a sleek, trademark-free dark performance coupe front silhouette with
     * glowing white LED DRL signatures on a pitch-black OLED canvas.
     */
    fun renderDefaultCoupeWallpaper(width: Int, height: Int): Bitmap {
        val bmp = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        canvas.drawColor(Color.BLACK)

        val wf = width.toFloat()
        val hf = height.toFloat()
        val carW = min(wf * 0.88f, hf * 1.18f)
        val carH = carW * 0.43f
        val cx = wf * 0.5f
        val cy = if (hf > wf) hf * 0.52f else hf * 0.54f
        val halfW = carW * 0.5f

        // Subtle studio backdrop glow behind the roof/hood silhouette.
        val haloPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            shader = RadialGradient(
                cx,
                cy - carH * 0.05f,
                carW * 0.62f,
                intArrayOf(Color.rgb(26, 30, 38), Color.rgb(9, 11, 15), Color.BLACK),
                floatArrayOf(0f, 0.45f, 1f),
                Shader.TileMode.CLAMP,
            )
        }
        canvas.drawCircle(cx, cy, carW * 0.65f, haloPaint)

        // Coupe body silhouette path (symmetrical low-slung front view, no brand emblems).
        val bodyPath = Path().apply {
            moveTo(cx - halfW * 0.96f, cy + carH * 0.30f)
            cubicTo(
                cx - halfW * 0.98f, cy + carH * 0.02f,
                cx - halfW * 0.82f, cy - carH * 0.08f,
                cx - halfW * 0.58f, cy - carH * 0.14f,
            )
            // Left A-pillar & roofline
            cubicTo(
                cx - halfW * 0.46f, cy - carH * 0.38f,
                cx - halfW * 0.36f, cy - carH * 0.48f,
                cx - halfW * 0.18f, cy - carH * 0.50f,
            )
            quadTo(cx, cy - carH * 0.515f, cx + halfW * 0.18f, cy - carH * 0.50f)
            // Right A-pillar & shoulder
            cubicTo(
                cx + halfW * 0.36f, cy - carH * 0.48f,
                cx + halfW * 0.46f, cy - carH * 0.38f,
                cx + halfW * 0.58f, cy - carH * 0.14f,
            )
            cubicTo(
                cx + halfW * 0.82f, cy - carH * 0.08f,
                cx + halfW * 0.98f, cy + carH * 0.02f,
                cx + halfW * 0.96f, cy + carH * 0.30f,
            )
            // Lower splitter edge fades to black
            quadTo(cx, cy + carH * 0.40f, cx - halfW * 0.96f, cy + carH * 0.30f)
            close()
        }

        val bodyFill = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            shader = LinearGradient(
                cx,
                cy - carH * 0.52f,
                cx,
                cy + carH * 0.38f,
                intArrayOf(Color.rgb(22, 25, 31), Color.rgb(10, 12, 16), Color.rgb(2, 3, 4)),
                floatArrayOf(0f, 0.55f, 1f),
                Shader.TileMode.CLAMP,
            )
        }
        canvas.drawPath(bodyPath, bodyFill)

        // Aerodynamic side mirrors
        val mirrorPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.rgb(14, 16, 20)
        }
        val mirrorRim = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = max(1.2f, carW * 0.0022f)
            color = Color.rgb(42, 47, 56)
        }
        for (sign in listOf(-1f, 1f)) {
            val mp = Path().apply {
                moveTo(cx + sign * halfW * 0.59f, cy - carH * 0.18f)
                quadTo(
                    cx + sign * halfW * 0.78f, cy - carH * 0.27f,
                    cx + sign * halfW * 0.80f, cy - carH * 0.19f,
                )
                quadTo(
                    cx + sign * halfW * 0.74f, cy - carH * 0.12f,
                    cx + sign * halfW * 0.57f, cy - carH * 0.13f,
                )
                close()
            }
            canvas.drawPath(mp, mirrorPaint)
            canvas.drawPath(mp, mirrorRim)
        }

        // Crisp rim highlights along roofline, hood edge, and fender creases.
        val rimStroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = max(1.5f, carW * 0.0028f)
            shader = LinearGradient(
                cx - halfW,
                cy - carH * 0.5f,
                cx + halfW,
                cy - carH * 0.5f,
                intArrayOf(Color.TRANSPARENT, Color.rgb(58, 65, 78), Color.rgb(88, 96, 112), Color.rgb(58, 65, 78), Color.TRANSPARENT),
                floatArrayOf(0f, 0.22f, 0.5f, 0.78f, 1f),
                Shader.TileMode.CLAMP,
            )
        }
        val roofRim = Path().apply {
            moveTo(cx - halfW * 0.54f, cy - carH * 0.18f)
            cubicTo(
                cx - halfW * 0.43f, cy - carH * 0.40f,
                cx - halfW * 0.34f, cy - carH * 0.485f,
                cx, cy - carH * 0.498f,
            )
            cubicTo(
                cx + halfW * 0.34f, cy - carH * 0.485f,
                cx + halfW * 0.43f, cy - carH * 0.40f,
                cx + halfW * 0.54f, cy - carH * 0.18f,
            )
        }
        canvas.drawPath(roofRim, rimStroke)

        val hoodCrease = Path().apply {
            moveTo(cx - halfW * 0.76f, cy + carH * 0.03f)
            quadTo(cx, cy - carH * 0.04f, cx + halfW * 0.76f, cy + carH * 0.03f)
        }
        canvas.drawPath(
            hoodCrease,
            Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.STROKE
                strokeWidth = max(1.2f, carW * 0.0020f)
                color = Color.argb(120, 92, 102, 118)
            },
        )

        // Subtle dark hexagonal lower grille hint (zero emblem).
        val grille = Path().apply {
            moveTo(cx - halfW * 0.34f, cy + carH * 0.15f)
            lineTo(cx + halfW * 0.34f, cy + carH * 0.15f)
            lineTo(cx + halfW * 0.28f, cy + carH * 0.31f)
            lineTo(cx - halfW * 0.28f, cy + carH * 0.31f)
            close()
        }
        canvas.drawPath(
            grille,
            Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.STROKE
                strokeWidth = max(1.0f, carW * 0.0018f)
                color = Color.rgb(24, 28, 34)
            },
        )

        // Symmetrical white LED DRL headlights with soft halo glow.
        drawDrlSignature(canvas, cx, cy, halfW, carH, side = -1f)
        drawDrlSignature(canvas, cx, cy, halfW, carH, side = 1f)

        return bmp
    }

    private fun drawDrlSignature(
        canvas: Canvas,
        cx: Float,
        cy: Float,
        halfW: Float,
        carH: Float,
        side: Float,
    ) {
        val drlPath = Path().apply {
            moveTo(cx + side * halfW * 0.56f, cy + carH * 0.125f)
            lineTo(cx + side * halfW * 0.78f, cy + carH * 0.125f)
            quadTo(
                cx + side * halfW * 0.875f, cy + carH * 0.115f,
                cx + side * halfW * 0.905f, cy + carH * 0.035f,
            )
            lineTo(cx + side * halfW * 0.865f, cy + carH * 0.028f)
        }

        val innerBarUpper = Path().apply {
            moveTo(cx + side * halfW * 0.58f, cy + carH * 0.068f)
            lineTo(cx + side * halfW * 0.75f, cy + carH * 0.056f)
        }
        val innerBarLower = Path().apply {
            moveTo(cx + side * halfW * 0.60f, cy + carH * 0.095f)
            lineTo(cx + side * halfW * 0.77f, cy + carH * 0.088f)
        }

        val halo = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
            strokeWidth = max(6f, halfW * 0.030f)
            color = Color.argb(46, 210, 232, 255)
        }
        val midGlow = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
            strokeWidth = max(3.5f, halfW * 0.017f)
            color = Color.argb(120, 235, 245, 255)
        }
        val core = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
            strokeWidth = max(2f, halfW * 0.0085f)
            color = Color.WHITE
        }
        val barCore = Paint(core).apply {
            strokeWidth = max(2.2f, halfW * 0.010f)
        }

        for (p in listOf(drlPath, innerBarUpper, innerBarLower)) {
            canvas.drawPath(p, halo)
            canvas.drawPath(p, midGlow)
        }
        canvas.drawPath(drlPath, core)
        canvas.drawPath(innerBarUpper, barCore)
        canvas.drawPath(innerBarLower, barCore)
    }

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
        val bmp = renderWallpaperBitmap(context, mode, w, h)
        return try {
            val pixels = IntArray(w * h)
            bmp.getPixels(pixels, 0, w, 0, 0, w, h)
            NativeX11Wallpaper.setRootWallpaper(socketPath, w, h, pixels, previousPixmapId)
        } finally {
            bmp.recycle()
        }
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
        val step1 = WineLocaleManager.patchSection(content, SECTION_DESKTOP, desktopUpdates)
        return WineLocaleManager.patchSection(step1, SECTION_COLORS, colorUpdates)
    }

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
        val desiredWinPath = if (isVirtualDesktop && settings.wallpaperMode != WallpaperMode.BLACK) {
            val parts = settings.geometryPreset.lowercase().split("x")
            val w = parts.getOrNull(0)?.toIntOrNull()?.coerceIn(640, 1920) ?: 1024
            val h = parts.getOrNull(1)?.toIntOrNull()?.coerceIn(480, 1200) ?: 768
            val bmp = renderWallpaperBitmap(context, settings.wallpaperMode, w, h)
            try {
                val pixels = IntArray(w * h)
                bmp.getPixels(pixels, 0, w, 0, 0, w, h)
                val bytes = encodeBmp24(w, h, pixels)
                WineRuntimeUtils.writeBytesAtomicallyIfChanged(bmpFile, bytes, executable = false)
            } finally {
                bmp.recycle()
            }
            WINE_BMP_WIN_PATH
        } else {
            if (bmpFile.isFile) runCatching { bmpFile.delete() }
            null
        }

        val origUser = userReg.readText(Charsets.UTF_8)
        val nextUser = patchUserRegWallpaper(origUser, desiredWinPath)
        if (nextUser != origUser) {
            onBeforeWrite?.invoke()
            WineLocaleManager.writeTextPreservingMode(userReg, nextUser)
            onLog("[wallpaper] Updated virtual desktop backdrop (${settings.wallpaperMode.id})")
        }
    }
}
