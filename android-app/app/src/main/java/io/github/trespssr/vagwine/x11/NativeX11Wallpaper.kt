package io.github.trespssr.vagwine.x11

object NativeX11Wallpaper {
    init {
        System.loadLibrary("vagwine_pty")
    }

    fun setRootWallpaper(
        socketPath: String,
        width: Int,
        height: Int,
        argbPixels: IntArray,
        previousPixmapId: Int = 0,
    ): Int = nativeSetRootWallpaper(socketPath, width, height, argbPixels, previousPixmapId)

    @JvmStatic
    private external fun nativeSetRootWallpaper(
        socketPath: String,
        width: Int,
        height: Int,
        argbPixels: IntArray,
        previousPixmapId: Int,
    ): Int
}
