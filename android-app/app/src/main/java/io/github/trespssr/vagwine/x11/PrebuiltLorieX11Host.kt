package io.github.trespssr.vagwine.x11

import android.app.Activity
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.Bundle
import android.os.IBinder
import android.os.Message
import android.os.Messenger
import android.system.Os
import dalvik.system.BaseDexClassLoader
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.zip.ZipFile
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

/**
 * Embedded `libXlorie.so` X11 server hosted inside VagWine's `:x11` process.
 */
object PrebuiltLorieX11Host : X11Host {
    override val backendName: String = "Built-in Screen (:x11)"

    private val bindLock = Any()

    @Volatile
    private var serviceConnection: ServiceConnection? = null

    @Volatile
    private var boundContext: Context? = null

    @Volatile
    private var remoteMessenger: Messenger? = null

    @Volatile
    private var pendingStartBundle: Bundle? = null

    @Volatile
    private var disconnectLatch: CountDownLatch? = null

    @Volatile
    private var activeStartBundle: Bundle? = null

    @Volatile
    private var startingDisplay: Boolean = false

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
            onLog("Embedded libXlorie.so missing from APK")
            return null
        }

        val appContext = context.applicationContext
        val tmpDir = tmpDirFor(appContext).apply { mkdirs() }
        val sockDir = socketDirFor(appContext).apply { mkdirs() }
        val sockFile = File(sockDir, "X$displayNumber")

        ensureBoundToX11Service(appContext)

        if (sockFile.exists() && isUnixSocketAlive(sockFile)) {
            onLog("Embedded :x11 socket already active at ${sockFile.absolutePath}")
            return X11Session(
                backendName = backendName,
                displayNumber = displayNumber,
                socketDir = sockDir.absolutePath,
                startedByUs = true,
            )
        }
        runCatching { Os.chmod(tmpDir.absolutePath, 0b111_111_111) }
        runCatching { Os.chmod(sockDir.absolutePath, 0b111_111_111) }

        val customLib = File(appContext.filesDir, "x11/libXlorie.so").takeIf { it.isFile && it.canRead() }
        val startBundle = Bundle().apply {
            putInt(EmbeddedX11Service.EXTRA_DISPLAY_NUM, displayNumber)
            putString(EmbeddedX11Service.EXTRA_TMP_DIR, tmpDir.absolutePath)
            if (customLib != null) {
                putString(EmbeddedX11Service.EXTRA_LORIE_LIB, customLib.absolutePath)
            }
        }
        startingDisplay = true
        activeStartBundle = startBundle
        val messenger = synchronized(bindLock) {
            val cur = remoteMessenger
            if (cur == null) {
                pendingStartBundle = startBundle
            }
            cur
        }
        if (messenger != null) {
            runCatching {
                messenger.send(
                    Message.obtain(null, EmbeddedX11Service.MSG_START).apply {
                        data = startBundle
                    },
                )
            }.onFailure {
                synchronized(bindLock) {
                    pendingStartBundle = startBundle
                }
            }
        }

        val svcIntent = Intent(appContext, EmbeddedX11Service::class.java).apply {
            action = EmbeddedX11Service.ACTION_START
            putExtras(startBundle)
        }
        runCatching {
            appContext.startService(svcIntent)
        }.onFailure { err ->
            onLog("startService(EmbeddedX11Service) deferred to Messenger: ${err.message}")
        }

        onLog("Starting embedded libXlorie (:x11) on :$displayNumber (${sockFile.absolutePath})...")
        val deadlineNs = System.nanoTime() + TimeUnit.SECONDS.toNanos(10L)
        var pollDelayMs = 25L
        while (true) {
            if (sockFile.exists() && isUnixSocketAlive(sockFile)) {
                startingDisplay = false
                activeStartBundle = null
                onLog("Embedded :x11 socket ready at ${sockFile.absolutePath}")
                return X11Session(
                    backendName = backendName,
                    displayNumber = displayNumber,
                    socketDir = sockDir.absolutePath,
                    startedByUs = true,
                )
            }
            val remainingMs = TimeUnit.NANOSECONDS.toMillis(deadlineNs - System.nanoTime())
            if (remainingMs <= 0L) break
            delay(minOf(pollDelayMs, remainingMs))
            pollDelayMs = minOf(pollDelayMs + 10L, 50L)
        }

        startingDisplay = false
        activeStartBundle = null
        unbindQuietly()
        onLog("Embedded libXlorie (:x11) timed out waiting for ${sockFile.absolutePath}")
        return null
    }

    override fun bringToForeground(context: Context) {
        val intent = Intent(context, EmbeddedX11Activity::class.java).apply {
            if (context !is Activity) {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP)
        }
        runCatching { context.startActivity(intent) }
    }

    override suspend fun stopDisplay(context: Context, session: X11Session) {
        val appContext = boundContext ?: context.applicationContext
        val latch = disconnectLatch
        val messenger = remoteMessenger
        var sentStop = false
        if (messenger != null) {
            sentStop = runCatching {
                messenger.send(Message.obtain(null, EmbeddedX11Service.MSG_STOP))
                true
            }.getOrDefault(false)
        }
        if (!sentStop) {
            runCatching {
                appContext.startService(
                    Intent(appContext, EmbeddedX11Service::class.java).apply {
                        action = EmbeddedX11Service.ACTION_STOP
                    },
                )
            }
        }
        startingDisplay = false
        activeStartBundle = null
        if (latch != null) {
            withContext(Dispatchers.IO) {
                runCatching { latch.await(2_500L, TimeUnit.MILLISECONDS) }
            }
        }
        unbindQuietly()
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

    private fun ensureBoundToX11Service(appContext: Context) {
        synchronized(bindLock) {
            if (serviceConnection != null && boundContext != null) return
        }
        val conn = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
                val messenger = service?.let { Messenger(it) }
                val pending = synchronized(bindLock) {
                    remoteMessenger = messenger
                    disconnectLatch = CountDownLatch(1)
                    val p = pendingStartBundle
                    pendingStartBundle = null
                    p
                }
                if (messenger != null && pending != null) {
                    runCatching {
                        messenger.send(
                            Message.obtain(null, EmbeddedX11Service.MSG_START).apply {
                                data = pending
                            },
                        )
                    }
                }
            }

            override fun onServiceDisconnected(name: ComponentName?) {
                val restartCtx: Context?
                val restartBundle: Bundle?
                synchronized(bindLock) {
                    remoteMessenger = null
                    disconnectLatch?.countDown()
                    disconnectLatch = null
                    serviceConnection = null
                    restartCtx = if (startingDisplay) boundContext else null
                    restartBundle = if (startingDisplay) activeStartBundle else null
                    if (restartBundle == null) {
                        pendingStartBundle = null
                        boundContext = null
                    } else {
                        pendingStartBundle = restartBundle
                    }
                }
                if (restartCtx != null && restartBundle != null) {
                    ensureBoundToX11Service(restartCtx)
                    runCatching {
                        restartCtx.startService(
                            Intent(restartCtx, EmbeddedX11Service::class.java).apply {
                                action = EmbeddedX11Service.ACTION_START
                                putExtras(restartBundle)
                            },
                        )
                    }
                }
            }
        }
        synchronized(bindLock) {
            if (serviceConnection != null && boundContext != null) return
            runCatching {
                val bindIntent = Intent(appContext, EmbeddedX11Service::class.java)
                appContext.bindService(bindIntent, conn, Context.BIND_AUTO_CREATE or Context.BIND_IMPORTANT)
                serviceConnection = conn
                boundContext = appContext
            }
        }
    }

    internal fun isUnixSocketAlive(sockFile: File): Boolean = runCatching {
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
        val (ctx, conn) = synchronized(bindLock) {
            val c = boundContext
            val s = serviceConnection
            boundContext = null
            serviceConnection = null
            remoteMessenger = null
            pendingStartBundle = null
            disconnectLatch?.countDown()
            disconnectLatch = null
            c to s
        }
        if (ctx != null && conn != null) {
            runCatching { ctx.unbindService(conn) }
        }
    }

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
