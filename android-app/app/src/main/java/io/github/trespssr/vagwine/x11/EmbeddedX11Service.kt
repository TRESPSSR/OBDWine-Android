package io.github.trespssr.vagwine.x11

import android.app.Service
import android.content.Intent
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Message
import android.os.Messenger
import android.system.Os
import android.util.Log
import com.termux.x11.CmdEntryPoint
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Dedicated `:x11` process host running `libXlorie.so` inside VagWine's own UID.
 *
 * `PrebuiltLorieX11Host` binds with `BIND_AUTO_CREATE | BIND_IMPORTANT` and controls
 * startup/teardown via [Messenger] so Android background-start restrictions never block `:x11`.
 */
class EmbeddedX11Service : Service() {
    private val mainHandler = Handler(Looper.getMainLooper())
    private val workerExecutor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "x11-svc-worker")
    }
    private val messenger = Messenger(
        Handler(Looper.getMainLooper()) { msg ->
            handleMessengerMessage(msg)
            true
        },
    )
    @Volatile
    private var stopping = false

    override fun onBind(intent: Intent?): IBinder = messenger.binder

    private fun handleMessengerMessage(msg: Message) {
        when (msg.what) {
            MSG_START -> {
                if (stopping) return
                val data = msg.data
                val displayNum = data.getInt(EXTRA_DISPLAY_NUM, 0)
                val tmpDirPath = data.getString(EXTRA_TMP_DIR)
                    ?: File(cacheDir, "tmp").absolutePath
                val customLibPath = data.getString(EXTRA_LORIE_LIB)
                startEmbeddedServer(displayNum, tmpDirPath, customLibPath)
            }
            MSG_STOP -> stopEmbeddedServer()
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> stopEmbeddedServer()
            ACTION_START -> {
                if (stopping) {
                    return START_NOT_STICKY
                }
                val displayNum = intent.getIntExtra(EXTRA_DISPLAY_NUM, 0)
                val tmpDirPath = intent.getStringExtra(EXTRA_TMP_DIR)
                    ?: File(cacheDir, "tmp").absolutePath
                val customLibPath = intent.getStringExtra(EXTRA_LORIE_LIB)
                startEmbeddedServer(displayNum, tmpDirPath, customLibPath)
            }
        }
        return START_NOT_STICKY
    }

    private fun startEmbeddedServer(
        displayNumber: Int,
        tmpDirPath: String,
        customLibPath: String?,
    ) {
        if (stopping) return
        val sockFile = File(tmpDirPath, ".X11-unix/X$displayNumber")
        if (EmbeddedX11Runtime.serverStarted && EmbeddedX11Runtime.cmdEntryPoint != null) {
            sendBroadcast(Intent(EmbeddedX11Runtime.ACTION_X11_READY).setPackage(packageName))
            return
        }
        if (!EmbeddedX11Runtime.serverStartClaimed.compareAndSet(false, true)) {
            return
        }

        workerExecutor.execute {
            if (stopping) {
                EmbeddedX11Runtime.serverStartClaimed.set(false)
                return@execute
            }
            val tmpDir = File(tmpDirPath).apply { mkdirs() }
            val sockDir = File(tmpDir, ".X11-unix").apply { mkdirs() }
            runCatching { Os.chmod(tmpDir.absolutePath, 0b111_111_111) }
            runCatching { Os.chmod(sockDir.absolutePath, 0b111_111_111) }
            runCatching { sockFile.delete() }
            runCatching { File(tmpDir, ".X$displayNumber-lock").delete() }

            val xkbDir = EmbeddedX11Runtime.resolveOrExtractXkbDir(this) { msg ->
                Log.i(TAG, msg)
            }
            if (xkbDir == null) {
                Log.e(TAG, "XKB data missing; Xlorie server cannot initialize keyboard layout")
                EmbeddedX11Runtime.serverStartClaimed.set(false)
                return@execute
            }

            runCatching {
                Os.setenv("TMPDIR", tmpDir.absolutePath, true)
                Os.setenv("XKB_CONFIG_ROOT", xkbDir.absolutePath, true)
                val validCustom = customLibPath?.takeIf { it.isNotBlank() && File(it).isFile }
                CmdEntryPoint.ensureLoaded(validCustom)
            }.onFailure { err ->
                Log.e(TAG, "Failed to prepare Xlorie environment: ${err.message}", err)
                EmbeddedX11Runtime.serverStartClaimed.set(false)
                return@execute
            }

            if (stopping) {
                EmbeddedX11Runtime.serverStartClaimed.set(false)
                return@execute
            }

            mainHandler.post {
                if (stopping || EmbeddedX11Runtime.serverStarted || EmbeddedX11Runtime.cmdEntryPoint != null) {
                    return@post
                }
                val readyPublished = AtomicBoolean(false)
                runCatching {
                    val entry = CmdEntryPoint()
                    CmdEntryPoint.setListener(
                        object : CmdEntryPoint.Listener {
                            override fun onBroadcast() {
                                mainHandler.post {
                                    publishServerReady(entry, displayNumber, sockFile, readyPublished)
                                }
                            }

                            override fun onBroadcastDelayed() {
                                mainHandler.post {
                                    publishServerReady(entry, displayNumber, sockFile, readyPublished)
                                }
                            }
                        },
                    )
                    val ok = entry.start(arrayOf(":$displayNumber", "-ac"))
                    if (ok) {
                        // Wait for OsVendorInit() -> lorieStartRenderer() -> Renderer::init()
                        // to finish before exposing cmdEntryPoint / ACTION_X11_READY so
                        // EmbeddedX11Activity never races Renderer::setCursorWindow().
                        scheduleReadyFallback(entry, displayNumber, sockFile, readyPublished)
                    } else {
                        Log.e(TAG, "CmdEntryPoint.start returned false")
                        CmdEntryPoint.setListener(null)
                        EmbeddedX11Runtime.serverStartClaimed.set(false)
                    }
                }.onFailure { err ->
                    Log.e(TAG, "CmdEntryPoint.start threw: ${err.message}", err)
                    CmdEntryPoint.setListener(null)
                    EmbeddedX11Runtime.serverStartClaimed.set(false)
                }
            }
        }
    }

    private fun publishServerReady(
        entry: CmdEntryPoint,
        displayNumber: Int,
        sockFile: File,
        readyPublished: AtomicBoolean,
    ) {
        if (stopping || !readyPublished.compareAndSet(false, true)) return
        EmbeddedX11Runtime.cmdEntryPoint = entry
        EmbeddedX11Runtime.activeDisplayNumber = displayNumber
        EmbeddedX11Runtime.serverStarted = true
        runCatching { NativeX11WindowGuard.start(sockFile.absolutePath) }
        Log.i(TAG, "Embedded Xlorie ready on :$displayNumber (${sockFile.absolutePath})")
        sendBroadcast(
            Intent(EmbeddedX11Runtime.ACTION_X11_READY).setPackage(packageName),
        )
    }

    private fun scheduleReadyFallback(
        entry: CmdEntryPoint,
        displayNumber: Int,
        sockFile: File,
        readyPublished: AtomicBoolean,
    ) {
        workerExecutor.execute {
            var socketAliveAtMs = 0L
            repeat(100) {
                if (stopping || readyPublished.get()) return@execute
                val now = System.currentTimeMillis()
                if (sockFile.exists() && PrebuiltLorieX11Host.isUnixSocketAlive(sockFile)) {
                    if (socketAliveAtMs == 0L) {
                        socketAliveAtMs = now
                    } else if (now - socketAliveAtMs >= 150L) {
                        mainHandler.post {
                            publishServerReady(entry, displayNumber, sockFile, readyPublished)
                        }
                        return@execute
                    }
                }
                try {
                    Thread.sleep(50L)
                } catch (_: InterruptedException) {
                    return@execute
                }
            }
        }
    }

    private fun stopEmbeddedServer() {
        stopping = true
        val displayNum = EmbeddedX11Runtime.activeDisplayNumber
        CmdEntryPoint.setListener(null)
        EmbeddedX11Runtime.serverStarted = false
        EmbeddedX11Runtime.serverStartClaimed.set(false)
        EmbeddedX11Runtime.cmdEntryPoint = null
        EmbeddedX11Runtime.resetWallpaperState()
        workerExecutor.execute {
            runCatching { NativeX11WindowGuard.stop() }
            val tmpDir = File(cacheDir, "tmp")
            runCatching { File(tmpDir, ".X11-unix/X$displayNum").delete() }
            runCatching { File(tmpDir, ".X$displayNum-lock").delete() }
            mainHandler.post {
                stopSelf()
                mainHandler.postDelayed({ System.exit(0) }, 50L)
            }
        }
    }

    override fun onDestroy() {
        workerExecutor.shutdownNow()
        super.onDestroy()
    }

    companion object {
        private const val TAG = "VagWineX11Service"
        const val MSG_START = 1
        const val MSG_STOP = 2
        const val ACTION_START = "io.github.trespssr.vagwine.x11.START"
        const val ACTION_STOP = "io.github.trespssr.vagwine.x11.STOP"
        const val EXTRA_DISPLAY_NUM = "display_num"
        const val EXTRA_TMP_DIR = "tmp_dir"
        const val EXTRA_LORIE_LIB = "lorie_lib"
    }
}
