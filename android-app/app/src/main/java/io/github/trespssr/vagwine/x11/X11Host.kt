package io.github.trespssr.vagwine.x11

import android.content.Context
import io.github.trespssr.vagwine.core.RootShell
import io.github.trespssr.vagwine.model.AppSettings
import io.github.trespssr.vagwine.model.X11Preference

data class X11Session(
    val backendName: String,
    val displayNumber: Int,
    val socketDir: String,
    val startedByUs: Boolean,
    val serverPid: Int? = null,
    val process: Process? = null,
) {
    val socketPath: String
        get() = "$socketDir/X$displayNumber"
}

interface X11Host {
    val backendName: String

    fun isAvailable(context: Context): Boolean

    fun expectedSocketPath(
        context: Context,
        displayNumber: Int = 0,
        useRoot: Boolean = false,
    ): String

    suspend fun startDisplay(
        context: Context,
        displayNumber: Int = 0,
        useRoot: Boolean = false,
        rootfsPath: String = AppSettings.DEFAULT_ROOTFS_PATH,
        onLog: (String) -> Unit,
    ): X11Session?

    fun bringToForeground(context: Context)

    suspend fun stopDisplay(session: X11Session)
}

object X11HostResolver {
    fun resolve(
        context: Context,
        rootShell: RootShell,
        preference: X11Preference,
    ): X11Host {
        val lorie = PrebuiltLorieX11Host(rootShell)
        val termux = TermuxX11Host(rootShell)
        return when (preference) {
            X11Preference.EMBEDDED_LORIE -> if (lorie.isAvailable(context)) lorie else termux
            X11Preference.TERMUX_X11 -> termux
            X11Preference.AUTO -> if (lorie.isAvailable(context)) lorie else termux
        }
    }
}
