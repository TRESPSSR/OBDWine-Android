package io.github.trespssr.vagwine.x11

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.IBinder
import android.system.Os
import dalvik.system.BaseDexClassLoader
import java.io.File
import java.util.zip.ZipFile
import kotlinx.coroutines.delay

/**
 * Embedded `libXlorie.so` X11 server hosted inside VagWine's `:x11` process.
 * Falls back to [TermuxX11Host] only if `libXlorie.so` is absent.
 */
class PrebuiltLorieX11Host : X11Host {
    override val backendName: String = "Built-in Screen (:x11)"

    @Volatile
    private var serviceConnection: ServiceConnection? = null

    @Volatile
    private var boundContext: Context? = null

    override fun isAvailable(context: Context): Boolean = isLoriePackaged(context)

    override fun expectedSocketPath(
        context: Context,
        displayNumber: Int,
    ): String = "${socketDirFor(context).absolutePath}/X$displayNumber"

    override suspend fun startDisplay(
        context: Context,
        displayNumber: Int,
        onLog: (String) -> Unit,
    ): X11Session? {
        if (!isLoriePackaged(context)) {
            onLog("Embedded libXlorie.so unavailable; falling back to Termux:X11")
            return TermuxX11Host().startDisplay(context, displayNumber, onLog)
        }

        val appContext = context.applicationContext
        val tmpDir = tmpDirFor(appContext).apply { mkdirs() }
        val sockDir = socketDirFor(appContext).apply { mkdirs() }
        val sockFile = File(sockDir, "X$displayNumber")
        val lockFile = File(tmpDir, ".X$displayNumber-lock")
        if (sockFile.exists() && isUnixSocketAlive(sockFile)) {
            onLog("Embedded :x11 socket already active at ${sockFile.absolutePath}")
            return X11Session(
                backendName = backendName,
                displayNumber = displayNumber,
                socketDir = sockDir.absolutePath,
                startedByUs = true,
            )
        }
        runCatching { sockFile.delete() }
        runCatching { lockFile.delete() }
        runCatching { Os.chmod(tmpDir.absolutePath, 0b111_111_111) }
        runCatching { Os.chmod(sockDir.absolutePath, 0b111_111_111) }

        val customLib = File(appContext.filesDir, "x11/libXlorie.so").takeIf { it.isFile && it.canRead() }
        val conn = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName?, service: IBinder?) = Unit
            override fun onServiceDisconnected(name: ComponentName?) = Unit
        }
        unbindQuietly()
        runCatching {
            val bindIntent = Intent(appContext, EmbeddedX11Service::class.java)
            appContext.bindService(bindIntent, conn, Context.BIND_AUTO_CREATE or Context.BIND_IMPORTANT)
            serviceConnection = conn
            boundContext = appContext
        }

        val svcIntent = Intent(appContext, EmbeddedX11Service::class.java).apply {
            action = EmbeddedX11Service.ACTION_START
            putExtra(EmbeddedX11Service.EXTRA_DISPLAY_NUM, displayNumber)
            putExtra(EmbeddedX11Service.EXTRA_TMP_DIR, tmpDir.absolutePath)
            if (customLib != null) {
                putExtra(EmbeddedX11Service.EXTRA_LORIE_LIB, customLib.absolutePath)
            }
        }
        appContext.startService(svcIntent)

        onLog("Starting embedded libXlorie (:x11) on :$displayNumber (${sockFile.absolutePath})...")
        repeat(35) {
            if (sockFile.exists()) {
                onLog("Embedded :x11 socket ready at ${sockFile.absolutePath}")
                return X11Session(
                    backendName = backendName,
                    displayNumber = displayNumber,
                    socketDir = sockDir.absolutePath,
                    startedByUs = true,
                )
            }
            delay(200)
        }

        unbindQuietly()
        onLog("Embedded libXlorie (:x11) timed out waiting for ${sockFile.absolutePath}")
        return null
    }

    override fun bringToForeground(context: Context) {
        val intent = Intent(context, EmbeddedX11Activity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        }
        context.startActivity(intent)
    }

    override suspend fun stopDisplay(session: X11Session) {
        val ctx = boundContext
        unbindQuietly()
        if (ctx != null) {
            runCatching {
                ctx.startService(
                    Intent(ctx, EmbeddedX11Service::class.java).apply {
                        action = EmbeddedX11Service.ACTION_STOP
                    },
                )
            }
        }
        val tmpDir = session.socketDir.substringBeforeLast("/.X11-unix")
        val sockFile = File("${session.socketDir}/X${session.displayNumber}")
        val lockFile = File("$tmpDir/.X${session.displayNumber}-lock")
        repeat(10) {
            if (!sockFile.exists() && !lockFile.exists()) return
            delay(50)
        }
        runCatching { sockFile.delete() }
        runCatching { lockFile.delete() }
    }

    private fun isUnixSocketAlive(sockFile: File): Boolean = runCatching {
        android.net.LocalSocket().use { socket ->
            socket.connect(
                android.net.LocalSocketAddress(
                    sockFile.absolutePath,
                    android.net.LocalSocketAddress.Namespace.FILESYSTEM,
                ),
            )
            true
        }
    }.getOrDefault(false)

    private fun unbindQuietly() {
        val ctx = boundContext
        val conn = serviceConnection
        boundContext = null
        serviceConnection = null
        if (ctx != null && conn != null) {
            runCatching { ctx.unbindService(conn) }
        }
    }

    companion object {
        fun isLoriePackaged(context: Context): Boolean {
            if (findLorieLibrary(context) != null) return true
            val foundViaLoader = (context.classLoader as? BaseDexClassLoader)?.findLibrary("Xlorie")
            if (!foundViaLoader.isNullOrBlank()) return true
            return runCatching {
                ZipFile(context.applicationInfo.sourceDir).use { zf ->
                    zf.getEntry("lib/arm64-v8a/libXlorie.so") != null
                }
            }.getOrDefault(false)
        }

        fun findLorieLibrary(context: Context): File? {
            val nativeCandidate = File(context.applicationInfo.nativeLibraryDir, "libXlorie.so")
            if (nativeCandidate.isFile && nativeCandidate.canRead()) return nativeCandidate
            val importedCandidate = File(context.filesDir, "x11/libXlorie.so")
            if (importedCandidate.isFile && importedCandidate.canRead()) return importedCandidate
            return null
        }

        fun tmpDirFor(context: Context): File = File(context.cacheDir, "tmp")

        fun socketDirFor(context: Context): File = File(tmpDirFor(context), ".X11-unix")
    }
}
