package io.github.trespssr.vagwine.x11

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import io.github.trespssr.vagwine.core.NonRootRuntimeBootstrapper
import io.github.trespssr.vagwine.core.RootShell
import io.github.trespssr.vagwine.model.AppSettings
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

class TermuxX11Host(
    private val rootShell: RootShell,
) : X11Host {
    override val backendName: String = "Termux:X11"

    override fun isAvailable(context: Context): Boolean = resolveApkPath(context) != null

    override fun expectedSocketPath(
        context: Context,
        displayNumber: Int,
        useRoot: Boolean,
    ): String = "${resolveSocketDir(context, useRoot)}/X$displayNumber"

    override suspend fun startDisplay(
        context: Context,
        displayNumber: Int,
        useRoot: Boolean,
        rootfsPath: String,
        onLog: (String) -> Unit,
    ): X11Session? = withContext(Dispatchers.IO) {
        val apkPath = resolveApkPath(context)
        if (apkPath == null) {
            onLog("com.termux.x11 package is not installed; install Termux:X11 or add libXlorie.so")
            return@withContext null
        }

        return@withContext if (useRoot) {
            startDisplayRoot(context, rootfsPath, apkPath, displayNumber, onLog)
        } else {
            startDisplayNonRoot(context, apkPath, displayNumber, onLog)
        }
    }

    private suspend fun startDisplayNonRoot(
        context: Context,
        apkPath: String,
        displayNumber: Int,
        onLog: (String) -> Unit,
    ): X11Session? {
        val xkbDir = listOf(
            File(context.filesDir, "xkb"),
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

    private suspend fun startDisplayRoot(
        context: Context,
        rootfsPath: String,
        apkPath: String,
        displayNumber: Int,
        onLog: (String) -> Unit,
    ): X11Session? {
        val cleanRootfs = rootfsPath.trimEnd('/').ifBlank { AppSettings.DEFAULT_ROOTFS_PATH }
        val rootXkbHost = "/data/local/vcds-x11/xkb"
        val checkXkbRes = rootShell.exec(
            """
            for c in ${rootShell.shellQuote(rootXkbHost)} ${rootShell.shellQuote("$cleanRootfs/usr/share/X11/xkb")} /data/data/com.termux/files/usr/share/X11/xkb /data/data/com.termux/files/usr/share/xkeyboard-config-2; do
              if [ -d "${'$'}c/rules" ]; then
                printf 'XKB_OK:%s\n' "${'$'}c"
                exit 0
              fi
            done
            printf 'XKB_MISSING\n'
            """.trimIndent(),
            timeoutSeconds = 5L,
        )
        if (!checkXkbRes.stdout.contains("XKB_OK:")) {
            val localXkb = NonRootRuntimeBootstrapper.ensureXkbDataAvailable(context, onLog)
            if (localXkb != null) {
                val copyRes = rootShell.exec(
                    """
                    SRC=${rootShell.shellQuote(localXkb.absolutePath)}
                    DST=${rootShell.shellQuote(rootXkbHost)}
                    ROOTFS_XKB=${rootShell.shellQuote("$cleanRootfs/usr/share/X11/xkb")}
                    mkdir -p "${'$'}DST"
                    cp -a "${'$'}SRC"/. "${'$'}DST"/
                    chmod -R a+rX "${'$'}DST"
                    chown -R 0:0 "${'$'}DST"
                    if [ -d ${rootShell.shellQuote("$cleanRootfs/usr/share")} ]; then
                      mkdir -p "${'$'}ROOTFS_XKB"
                      cp -a "${'$'}SRC"/. "${'$'}ROOTFS_XKB"/
                      chmod -R a+rX "${'$'}ROOTFS_XKB"
                      chown -R 0:0 "${'$'}ROOTFS_XKB"
                    fi
                    """.trimIndent(),
                    timeoutSeconds = 20L,
                )
                if (copyRes.exitCode != 0) {
                    onLog("Failed to stage root XKB data: ${copyRes.stderr.trim()}")
                }
            }
        }

        val socketDir = resolveRootSocketDir()
        val tmpDir = socketDir.substringBeforeLast("/.X11-unix")
        val sockPath = "$socketDir/X$displayNumber"
        val checkScript = """
            if [ -S ${rootShell.shellQuote(sockPath)} ] && pgrep -f '[c]om\.termux\.x11\.(Loader|CmdEntryPoint)|[t]ermux-x11' >/dev/null 2>&1; then
              printf 'REUSE\n'
            else
              printf 'START\n'
            fi
        """.trimIndent()
        val checkRes = rootShell.exec(checkScript, timeoutSeconds = 5L)
        if (checkRes.stdout.trim() == "REUSE") {
            onLog("Reusing active Termux:X11 server on :$displayNumber ($sockPath)")
            return X11Session(
                backendName = backendName,
                displayNumber = displayNumber,
                socketDir = socketDir,
                startedByUs = false,
            )
        }

        val envExports = buildArtEnvExports()
        val logFile = "/data/local/tmp/vcds-x11-server.log"
        val startScript = """
            $envExports
            unset LD_LIBRARY_PATH LD_PRELOAD
            export CLASSPATH=${rootShell.shellQuote(apkPath)}
            export TMPDIR=${rootShell.shellQuote(tmpDir)}
            for xkb_cand in ${rootShell.shellQuote(rootXkbHost)} ${rootShell.shellQuote("$cleanRootfs/usr/share/X11/xkb")} /data/data/com.termux/files/usr/share/X11/xkb /data/data/com.termux/files/usr/share/xkeyboard-config-2; do
              if [ -d "${'$'}xkb_cand" ]; then
                export XKB_CONFIG_ROOT="${'$'}xkb_cand"
                break
              fi
            done
            mkdir -p ${rootShell.shellQuote(socketDir)}
            chmod 755 ${rootShell.shellQuote(tmpDir)} 2>/dev/null || true
            chmod 1777 ${rootShell.shellQuote(socketDir)}
            rm -f ${rootShell.shellQuote(sockPath)} ${rootShell.shellQuote("$tmpDir/.X$displayNumber-lock")}
            nohup /system/bin/app_process64 / com.termux.x11.CmdEntryPoint :$displayNumber -ac </dev/null >${rootShell.shellQuote(logFile)} 2>&1 &
            X11_PID=${'$'}!
            i=0
            while [ "${'$'}i" -lt 40 ]; do
              [ -S ${rootShell.shellQuote(sockPath)} ] && break
              if ! kill -0 "${'$'}X11_PID" 2>/dev/null; then
                printf 'EARLY_EXIT\n'
                cat ${rootShell.shellQuote(logFile)} 2>/dev/null || true
                exit 1
              fi
              sleep 0.2
              i=${'$'}((i + 1))
            done
            if [ ! -S ${rootShell.shellQuote(sockPath)} ]; then
              kill "${'$'}X11_PID" 2>/dev/null || true
              printf 'TIMEOUT\n'
              exit 1
            fi
            printf 'STARTED:%s\n' "${'$'}X11_PID"
        """.trimIndent()

        onLog("Starting Termux:X11 server on :$displayNumber...")
        val res = rootShell.exec(startScript, timeoutSeconds = 15L)
        val startedLine = res.stdout.lineSequence().firstOrNull { it.startsWith("STARTED:") }
        if (res.exitCode != 0 || startedLine == null) {
            onLog("Termux:X11 startup failed: ${res.stdout.trim()} ${res.stderr.trim()}".trim())
            return null
        }
        val pid = startedLine.removePrefix("STARTED:").trim().toIntOrNull()
        onLog("Termux:X11 socket active at $sockPath (pid=${pid ?: "?"})")
        return X11Session(
            backendName = backendName,
            displayNumber = displayNumber,
            socketDir = socketDir,
            startedByUs = true,
            serverPid = pid,
        )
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

        if (session.process != null) {
            runCatching { session.process.destroyForcibly() }
            runCatching { File(sockPath).delete() }
            runCatching { File(lockPath).delete() }
            return
        }

        val killCmd = session.serverPid?.let { "kill $it 2>/dev/null || true\n" }.orEmpty()
        rootShell.exec(
            "${killCmd}rm -f ${rootShell.shellQuote(sockPath)} ${rootShell.shellQuote(lockPath)} 2>/dev/null || true",
            timeoutSeconds = 5L,
        )
    }

    private fun resolveSocketDir(context: Context, useRoot: Boolean): String = if (useRoot) {
        resolveRootSocketDir()
    } else {
        File(context.cacheDir, "x11/.X11-unix").absolutePath
    }

    private fun resolveRootSocketDir(): String {
        val termuxTmp = File(TERMUX_TMP_DIR)
        return if (termuxTmp.exists() && termuxTmp.isDirectory) {
            "$TERMUX_TMP_DIR/.X11-unix"
        } else {
            "/data/local/vcds-x11/.X11-unix"
        }
    }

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

    private fun buildArtEnvExports(): String {
        val keys = listOf(
            "BOOTCLASSPATH",
            "DEX2OATBOOTCLASSPATH",
            "ANDROID_ART_ROOT",
            "ANDROID_I18N_ROOT",
            "ANDROID_TZDATA_ROOT",
            "ANDROID_ROOT",
            "ANDROID_ASSETS",
            "ANDROID_DATA",
            "ANDROID_STORAGE",
        )
        return keys.mapNotNull { key ->
            val value = System.getenv(key) ?: return@mapNotNull null
            "export $key=${rootShell.shellQuote(value)}"
        }.joinToString("\n")
    }

    companion object {
        const val TERMUX_X11_PKG = "com.termux.x11"
        private const val TERMUX_TMP_DIR = "/data/data/com.termux/files/usr/tmp"
    }
}
