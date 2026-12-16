package io.github.trespssr.vagwine.x11

import android.app.Service
import android.content.Intent
import android.os.IBinder
import java.io.File

/**
 * Isolated `:x11` process host for an optional prebuilt `libXlorie.so`.
 *
 * Runs inside the same UID as VagWine-Android so Android process importance stays aligned with the
 * foreground UI and ForegroundService.
 */
class EmbeddedX11Service : Service() {
    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> stopSelf()
            ACTION_START -> {
                val libPath = intent.getStringExtra(EXTRA_LORIE_LIB)
                if (!libPath.isNullOrBlank() && File(libPath).isFile) {
                    runCatching { System.load(libPath) }
                }
            }
        }
        return START_NOT_STICKY
    }

    companion object {
        const val ACTION_START = "io.github.trespssr.vagwine.x11.START"
        const val ACTION_STOP = "io.github.trespssr.vagwine.x11.STOP"
        const val EXTRA_DISPLAY_NUM = "display_num"
        const val EXTRA_TMP_DIR = "tmp_dir"
        const val EXTRA_LORIE_LIB = "lorie_lib"
    }
}
