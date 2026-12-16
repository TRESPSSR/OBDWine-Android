package io.github.trespssr.vagwine.x11

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import io.github.trespssr.vagwine.core.NonRootRuntimeBootstrapper
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

class TermuxX11Host : X11Host {
    override val backendName: String = "Termux:X11"

    override fun isAvailable(context: Context): Boolean = resolveApkPath(context) != null

    override fun expectedSocketPath(
        context: Context,
        displayNumber: Int,
    ): String = "${resolveSocketDir(context)}/X$displayNumber"

    override suspend fun startDisplay(
        context: Context,
        displayNumber: Int,
        onLog: (String) -> Unit,
    ): X11Session? = withContext(Dispatchers.IO) {
        val apkPath = resolveApkPath(context)
        if (apkPath == null) {
            onLog("com.termux.x11 package is not installed; install Termux:X11 or add libXlorie.so")
            return@withContext null
        }

        return@withContext startDisplayNonRoot(context, apkPath, displayNumber, onLog)
    }

    private suspend fun startDisplayNonRoot(
        context: Context,
        apkPath: String,
        displayNumber: Int,
        onLog: (String) -> Unit,
    ): X11Session? {
        val xkbDir = listOf(
            File(context.filesDir, "xkb"),
            File(context.filesDir, "wine/share/X11/xkb"),
            File(context.filesDir, "rootfs/usr/share/X11/xkb"),
        ).firstOrNull { File(it, "rules").isDirectory }
            ?: NonRootRuntimeBootstrapper.ensureXkbDataAvailable(context, onLog)
        if (xkbDir == null) {
            onLog("XKB keyboard data missing — run Settings -> Repair Engine to install xkb-data")
            return null
        }

        val tmpDir = File(context.cacheDir, "x11").apply { mkdirs() }
        val sockDir = File(tmpDir, ".X11-unix").apply { mkdirs() }
        val sockFile = File(sockDir, "X$displayNumber")
        val lockFile = File(tmpDir, ".X$displayNumber-lock")
        runCatching { sockFile.delete() }
        runCatching { lockFile.delete() }

        onLog("Starting non-root Termux:X11 CmdEntryPoint on :$displayNumber (${sockDir.absolutePath})...")
        val pb = ProcessBuilder(
            "/system/bin/app_process64",
            "/",
            "com.termux.x11.CmdEntryPoint",
            ":$displayNumber",
            "-ac",
        ).redirectErrorStream(true)
        val env = pb.environment()
        env.remove("LD_LIBRARY_PATH")
        env.remove("LD_PRELOAD")
        env["CLASSPATH"] = apkPath
        env["TMPDIR"] = tmpDir.absolutePath
        env["XKB_CONFIG_ROOT"] = xkbDir.absolutePath

        val proc = try {
            pb.start()
        } catch (t: Throwable) {
            onLog("Non-root Termux:X11 spawn failed: ${t.message}")
            return null
        }

        val logBuf = StringBuilder()
        Thread({
            runCatching {
                proc.inputStream.bufferedReader().forEachLine { line ->
                    synchronized(logBuf) {
                        if (logBuf.length < 2048) logBuf.appendLine(line)
                    }
                    onLog("[x11-proc] $line")
                }
            }
        }, "vagwine-x11-nonroot-log").apply { isDaemon = true; start() }

        repeat(40) {
            if (sockFile.exists()) {
                onLog("Termux:X11 non-root socket active at ${sockFile.absolutePath}")
                return X11Session(
                    backendName = backendName,
                    displayNumber = displayNumber,
                    socketDir = sockDir.absolutePath,
                    startedByUs = true,
                    process = proc,
                )
            }
            if (!proc.isAlive) {
                onLog("Termux:X11 exited early (rc=${proc.exitValue()}): ${logBuf.toString().trim()}")
                return null
            }
            delay(200)
        }

        proc.destroyForcibly()
        onLog("Termux:X11 non-root startup timed out waiting for ${sockFile.absolutePath}")
        return null
    }

    override fun bringToForeground(context: Context) {
        try {
            val intent = Intent().apply {
                setClassName(TERMUX_X11_PKG, "$TERMUX_X11_PKG.MainActivity")
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            }
            context.startActivity(intent)
        } catch (_: Exception) {
            // User can tap Termux:X11 or Display tab if background activity start is blocked.
        }
    }

    override suspend fun stopDisplay(session: X11Session) {
        if (!session.startedByUs) return
        val tmpDir = session.socketDir.substringBeforeLast("/.X11-unix")
        val sockPath = "${session.socketDir}/X${session.displayNumber}"
        val lockPath = "$tmpDir/.X${session.displayNumber}-lock"

        runCatching { session.process?.destroyForcibly() }
        runCatching { File(sockPath).delete() }
        runCatching { File(lockPath).delete() }
    }

    private fun resolveSocketDir(context: Context): String =
        File(context.cacheDir, "x11/.X11-unix").absolutePath

    private fun resolveApkPath(context: Context): String? {
        return try {
            val info = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                context.packageManager.getApplicationInfo(
                    TERMUX_X11_PKG,
                    PackageManager.ApplicationInfoFlags.of(0L),
                )
            } else {
                @Suppress("DEPRECATION")
                context.packageManager.getApplicationInfo(TERMUX_X11_PKG, 0)
            }
            info.sourceDir
        } catch (_: Exception) {
            null
        }
    }

    companion object {
        const val TERMUX_X11_PKG = "com.termux.x11"
    }
}
