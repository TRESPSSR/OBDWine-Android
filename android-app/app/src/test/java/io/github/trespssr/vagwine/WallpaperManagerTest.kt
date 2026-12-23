package io.github.trespssr.vagwine

import io.github.trespssr.vagwine.core.WallpaperManager
import io.github.trespssr.vagwine.model.WallpaperMode
import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WallpaperManagerTest {
    @Test
    fun `encodeBmp24 writes valid BMP header, row padding, and bottom-up BGR pixels`() {
        // 3x2 pixels with non-multiple-of-4 row width (3 * 3 = 9 bytes -> padded to 12 bytes/row)
        val red = 0xFFFF0000.toInt()
        val green = 0xFF00FF00.toInt()
        val blue = 0xFF0000FF.toInt()
        val white = 0xFFFFFFFF.toInt()
        val pixels = intArrayOf(
            red, green, blue, // top row (y=0) -> written second in BMP
            white, 0xFF112233.toInt(), 0xFF445566.toInt(), // bottom row (y=1) -> written first in BMP
        )

        val bmp = WallpaperManager.encodeBmp24(3, 2, pixels)
        assertEquals(54 + 12 * 2, bmp.size)
        assertEquals('B'.code.toByte(), bmp[0])
        assertEquals('M'.code.toByte(), bmp[1])

        val hdr = ByteBuffer.wrap(bmp).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals(bmp.size, hdr.getInt(2))
        assertEquals(54, hdr.getInt(10))
        assertEquals(40, hdr.getInt(14))
        assertEquals(3, hdr.getInt(18))
        assertEquals(2, hdr.getInt(22))
        assertEquals(24, hdr.getShort(28).toInt())

        // Bottom row pixel (0,1) = white (FF, FF, FF) and padding bytes [9..11] = 0
        assertEquals(0xFF.toByte(), bmp[54])
        assertEquals(0xFF.toByte(), bmp[55])
        assertEquals(0xFF.toByte(), bmp[56])
        assertEquals(0x00.toByte(), bmp[54 + 9])
        assertEquals(0x00.toByte(), bmp[54 + 11])

        // Top row pixel (0,0) = red (BGR: 00, 00, FF)
        val topOffset = 54 + 12
        assertEquals(0x00.toByte(), bmp[topOffset])
        assertEquals(0x00.toByte(), bmp[topOffset + 1])
        assertEquals(0xFF.toByte(), bmp[topOffset + 2])
    }

    @Test
    fun `patchUserRegWallpaper sets desktop wallpaper and black background, and clears on null`() {
        val baseReg = """
            WINE REGISTRY Version 2

            [Control Panel\\Desktop] 1700000000
            "DragFullWindows"="1"

            [Control Panel\\Colors] 1700000000
            "Background"="58 110 165"
        """.trimIndent() + "\n"

        val withWallpaper = WallpaperManager.patchUserRegWallpaper(
            baseReg,
            "C:\\\\windows\\\\vagwine-wallpaper.bmp",
        )
        assertTrue(withWallpaper.contains("\"Wallpaper\"=\"C:\\\\windows\\\\vagwine-wallpaper.bmp\""))
        assertTrue(withWallpaper.contains("\"WallpaperStyle\"=\"10\""))
        assertTrue(withWallpaper.contains("\"TileWallpaper\"=\"0\""))
        assertTrue(withWallpaper.contains("\"Background\"=\"0 0 0\""))
        assertTrue(withWallpaper.contains("[Software\\\\Wine\\\\X11 Driver]"))
        assertTrue(withWallpaper.contains("\"Managed\"=\"N\""))
        assertTrue(withWallpaper.contains("\"Decorated\"=\"N\""))

        val cleared = WallpaperManager.patchUserRegWallpaper(withWallpaper, null)
        assertTrue(cleared.contains("\"Wallpaper\"=\"\""))
        assertFalse(cleared.contains("vagwine-wallpaper.bmp"))
        assertTrue(cleared.contains("\"Managed\"=\"N\""))
        assertEquals(WallpaperMode.DEFAULT, WallpaperMode.fromId("unknown"))
        assertEquals(WallpaperMode.GARAGE, WallpaperMode.fromId("garage"))
        assertEquals(WallpaperMode.CUSTOM, WallpaperMode.fromId("custom"))
        assertEquals(WallpaperMode.BLACK, WallpaperMode.fromId("black"))
    }

    @Test
    fun `bmpCacheStamp tracks inputs and expectedBmpFileSize includes row padding`() {
        assertEquals(54L + 12L * 2L, WallpaperManager.expectedBmpFileSize(3, 2))
        val base = WallpaperManager.bmpCacheStamp(WallpaperMode.CUSTOM, 1024, 768, 100L, 200L, appVersionCode = 7)
        assertEquals(base, WallpaperManager.bmpCacheStamp(WallpaperMode.CUSTOM, 1024, 768, 100L, 200L, appVersionCode = 7))
        assertFalse(base == WallpaperManager.bmpCacheStamp(WallpaperMode.CUSTOM, 1024, 768, 101L, 200L, appVersionCode = 7))
        assertFalse(base == WallpaperManager.bmpCacheStamp(WallpaperMode.CUSTOM, 1280, 720, 100L, 200L, appVersionCode = 7))
        assertFalse(base == WallpaperManager.bmpCacheStamp(WallpaperMode.GARAGE, 1024, 768, 100L, 200L, appVersionCode = 7))
    }
}
