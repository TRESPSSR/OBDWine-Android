package io.github.trespssr.vagwine.x11

import android.content.Context
import android.content.Intent
import android.system.Os
import io.github.trespssr.vagwine.core.RootShell
import io.github.trespssr.vagwine.model.AppSettings
import java.io.File
import kotlinx.coroutines.delay

/**
 * Loads an optional prebuilt `libXlorie.so` (either packaged in `jniLibs/arm64-v8a/` or placed in
 * `files/x11/libXlorie.so`) inside the dedicated `:x11` process so the X11 server shares VagWine-Android's
 * app UID. Falls back cleanly to [TermuxX11Host] when `libXlorie.so` is absent.
 */
class PrebuiltLorieX11Host(
    private val rootShell: RootShell,
) : X11Host {
    override val backendName: String = "Embedded libXlorie (:x11)"

    override fun isAvailable(context: Context): Boolean = findLorieLibrary(context) != null

    override fun expectedSocketPath(
        context: Context,
        displayNumber: Int,
        useRoot: Boolean,
    ): String = "${socketDirFor(context).absolutePath}/X$displayNumber"

    override suspend fun startDisplay(
        context: Context,
        displayNumber: Int,
        useRoot: Boolean,
        rootfsPath: String,
        onLog: (String) -> Unit,
    ): X11Session? {
        val libFile = findLorieLibrary(context)
        if (libFile == null) {
            onLog("Prebuilt libXlorie.so not present; falling back to Termux:X11")
            return TermuxX11Host(rootShell).startDisplay(context, displayNumber, useRoot, rootfsPath, onLog)
        }

        val sockDir = socketDirFor(context)
        if (useRoot) {
            rootShell.exec(
                "mkdir -p ${rootShell.shellQuote(sockDir.absolutePath)} && chmod 1777 ${rootShell.shellQuote(sockDir.absolutePath)}",
                timeoutSeconds = 5L,
            )
        } else {
            sockDir.mkdirs()
            runCatching { Os.chmod(sockDir.absolutePath, 0b111_111_111) }
        }

        val svcIntent = Intent(context, EmbeddedX11Service::class.java).apply {
            action = EmbeddedX11Service.ACTION_START
            putExtra(EmbeddedX11Service.EXTRA_DISPLAY_NUM, displayNumber)
            putExtra(EmbeddedX11Service.EXTRA_TMP_DIR, sockDir.parentFile?.absolutePath ?: context.cacheDir.absolutePath)
            putExtra(EmbeddedX11Service.EXTRA_LORIE_LIB, libFile.absolutePath)
        }
        context.startService(svcIntent)

        val sockPath = "${sockDir.absolutePath}/X$displayNumber"
        repeat(25) {
            if (File(sockPath).exists()) {
                onLog("Embedded :x11 socket ready at $sockPath")
                return X11Session(
                    backendName = backendName,
                    displayNumber = displayNumber,
                    socketDir = sockDir.absolutePath,
                    startedByUs = true,
                )
            }
            delay(200)
        }

        onLog("Embedded libXlorie (:x11) did not expose $sockPath (Termux:X11 remains available as fallback)")
        return null
    }

    override fun bringToForeground(context: Context) {
        val intent = Intent(context, EmbeddedX11Activity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        }
        context.startActivity(intent)
    }

    override suspend fun stopDisplay(session: X11Session) {
        // EmbeddedX11Service stops via ACTION_STOP on teardown.
    }

    companion object {
        fun findLorieLibrary(context: Context): File? {
            val nativeCandidate = File(context.applicationInfo.nativeLibraryDir, "libXlorie.so")
            if (nativeCandidate.isFile && nativeCandidate.canRead()) return nativeCandidate
            val importedCandidate = File(context.filesDir, "x11/libXlorie.so")
            if (importedCandidate.isFile && importedCandidate.canRead()) return importedCandidate
            return null
        }

        fun socketDirFor(context: Context): File = File(context.cacheDir, "x11/.X11-unix")
    }
}
