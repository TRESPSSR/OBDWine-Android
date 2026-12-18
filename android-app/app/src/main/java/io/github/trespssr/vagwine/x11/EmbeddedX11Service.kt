package io.github.trespssr.vagwine.x11

import android.app.Service
import android.content.Intent
import android.os.Binder
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.system.Os
import android.util.Log
import com.termux.x11.CmdEntryPoint
import java.io.File

/**
 * Dedicated `:x11` process host running `libXlorie.so` inside VagWine's own UID.
 *
 * `VagWineSessionService` binds to this service with `BIND_AUTO_CREATE | BIND_IMPORTANT` so
 * Android keeps `:x11` at foreground importance alongside the active session notification.
 */
class EmbeddedX11Service : Service() {
    private val localBinder = Binder()
    private val mainHandler = Handler(Looper.getMainLooper())
    private var pendingExitRunnable: Runnable? = null

    override fun onBind(intent: Intent?): IBinder = localBinder

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> stopEmbeddedServer()
            ACTION_START -> {
                pendingExitRunnable?.let { mainHandler.removeCallbacks(it) }
                pendingExitRunnable = null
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
        val sockFile = File(tmpDirPath, ".X11-unix/X$displayNumber")
        if (EmbeddedX11Runtime.serverStarted && EmbeddedX11Runtime.cmdEntryPoint != null && sockFile.exists()) {
            return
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
            return
        }

        runCatching {
            Os.setenv("TMPDIR", tmpDir.absolutePath, true)
            Os.setenv("XKB_CONFIG_ROOT", xkbDir.absolutePath, true)
            if (!customLibPath.isNullOrBlank() && File(customLibPath).isFile) {
                System.load(customLibPath)
            }
            CmdEntryPoint.ensureLoaded()
        }.onFailure { err ->
            Log.e(TAG, "Failed to prepare Xlorie environment: ${err.message}", err)
            return
        }

        mainHandler.post {
            if (EmbeddedX11Runtime.serverStarted && sockFile.exists()) {
                return@post
            }
            runCatching {
                val entry = CmdEntryPoint()
                val ok = entry.start(arrayOf(":$displayNumber", "-ac"))
                if (ok) {
                    EmbeddedX11Runtime.cmdEntryPoint = entry
                    EmbeddedX11Runtime.activeDisplayNumber = displayNumber
                    EmbeddedX11Runtime.serverStarted = true
                    Log.i(TAG, "Embedded Xlorie started on :$displayNumber (${sockFile.absolutePath})")
                    sendBroadcast(
                        Intent(EmbeddedX11Runtime.ACTION_X11_READY).setPackage(packageName),
                    )
                } else {
                    Log.e(TAG, "CmdEntryPoint.start returned false")
                }
            }.onFailure { err ->
                Log.e(TAG, "CmdEntryPoint.start threw: ${err.message}", err)
            }
        }
    }

    private fun stopEmbeddedServer() {
        val displayNum = EmbeddedX11Runtime.activeDisplayNumber
        EmbeddedX11Runtime.serverStarted = false
        EmbeddedX11Runtime.cmdEntryPoint = null
        val tmpDir = File(cacheDir, "tmp")
        runCatching { File(tmpDir, ".X11-unix/X$displayNum").delete() }
        runCatching { File(tmpDir, ".X$displayNum-lock").delete() }
        stopSelf()
        pendingExitRunnable?.let { mainHandler.removeCallbacks(it) }
        pendingExitRunnable = Runnable {
            pendingExitRunnable = null
            System.exit(0)
        }.also { runnable ->
            mainHandler.postDelayed(runnable, 120L)
        }
    }

    companion object {
        private const val TAG = "VagWineX11Service"
        const val ACTION_START = "io.github.trespssr.vagwine.x11.START"
        const val ACTION_STOP = "io.github.trespssr.vagwine.x11.STOP"
        const val EXTRA_DISPLAY_NUM = "display_num"
        const val EXTRA_TMP_DIR = "tmp_dir"
        const val EXTRA_LORIE_LIB = "lorie_lib"
    }
}
