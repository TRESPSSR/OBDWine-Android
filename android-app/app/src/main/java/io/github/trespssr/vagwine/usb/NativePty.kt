package io.github.trespssr.vagwine.usb

data class PtyHandle(
    val masterFd: Int,
    val slaveFd: Int,
    val slavePath: String,
)

data class TermiosSnapshot(
    val baudRate: Int,
    val dataBits: Int,
    val stopBits: Int,
    val parity: Int,
    val dtr: Boolean,
    val rts: Boolean,
)

object NativePty {
    init {
        System.loadLibrary("vagwine_pty")
    }

    fun openPty(): PtyHandle? {
        val raw = nativeOpenPty() ?: return null
        if (raw.size < 3) return null
        val master = raw[0].toIntOrNull() ?: return null
        val slave = raw[1].toIntOrNull() ?: return null
        return PtyHandle(master, slave, raw[2])
    }

    fun readTermiosState(slaveFd: Int): TermiosSnapshot? {
        val arr = nativeReadTermiosState(slaveFd) ?: return null
        if (arr.size < 6) return null
        return TermiosSnapshot(
            baudRate = arr[0],
            dataBits = arr[1],
            stopBits = arr[2],
            parity = arr[3],
            dtr = arr[4] != 0,
            rts = arr[5] != 0,
        )
    }

    fun pollRead(fd: Int, buffer: ByteArray, timeoutMs: Int): Int =
        nativePollRead(fd, buffer, timeoutMs)

    fun write(fd: Int, data: ByteArray, length: Int): Int =
        nativeWrite(fd, data, length)

    fun closePty(handle: PtyHandle) {
        nativeClosePty(handle.masterFd, handle.slaveFd)
    }

    fun flushPty(handle: PtyHandle) {
        flushPty(handle, flushTx = true, flushRx = true)
    }

    fun flushPty(handle: PtyHandle, flushTx: Boolean, flushRx: Boolean) {
        nativeFlushPty(handle.masterFd, handle.slaveFd, flushTx, flushRx)
    }

    fun bindUnixServer(socketPath: String): Int = nativeBindUnixServer(socketPath)

    fun acceptUnixClient(serverFd: Int, timeoutMs: Int): Int =
        nativeAcceptUnixClient(serverFd, timeoutMs)

    fun readExact(fd: Int, buffer: ByteArray, offset: Int, length: Int, timeoutMs: Int): Int =
        nativeReadExact(fd, buffer, offset, length, timeoutMs)

    fun writeAll(fd: Int, data: ByteArray, offset: Int, length: Int): Int =
        nativeWriteAll(fd, data, offset, length)

    fun shutdownFd(fd: Int) = nativeShutdownFd(fd)

    fun closeFd(fd: Int) = nativeCloseFd(fd)

    @JvmStatic
    private external fun nativeOpenPty(): Array<String>?

    @JvmStatic
    private external fun nativeReadTermiosState(slaveFd: Int): IntArray?

    @JvmStatic
    private external fun nativePollRead(fd: Int, buffer: ByteArray, timeoutMs: Int): Int

    @JvmStatic
    private external fun nativeWrite(fd: Int, data: ByteArray, length: Int): Int

    @JvmStatic
    private external fun nativeClosePty(masterFd: Int, slaveFd: Int)

    @JvmStatic
    private external fun nativeFlushPty(
        masterFd: Int,
        slaveFd: Int,
        flushTx: Boolean,
        flushRx: Boolean,
    )

    @JvmStatic
    private external fun nativeBindUnixServer(socketPath: String): Int

    @JvmStatic
    private external fun nativeAcceptUnixClient(serverFd: Int, timeoutMs: Int): Int

    @JvmStatic
    private external fun nativeReadExact(
        fd: Int,
        buffer: ByteArray,
        offset: Int,
        length: Int,
        timeoutMs: Int,
    ): Int

    @JvmStatic
    private external fun nativeWriteAll(fd: Int, data: ByteArray, offset: Int, length: Int): Int

    @JvmStatic
    private external fun nativeShutdownFd(fd: Int)

    @JvmStatic
    private external fun nativeCloseFd(fd: Int)
}
