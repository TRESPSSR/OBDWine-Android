package io.github.trespssr.vagwine.x11

import android.content.Context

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
    ): String

    suspend fun startDisplay(
        context: Context,
        displayNumber: Int = 0,
        onLog: (String) -> Unit,
    ): X11Session?

    fun bringToForeground(context: Context)

    suspend fun stopDisplay(context: Context, session: X11Session)
}

object X11HostResolver {
    fun resolve(): X11Host = PrebuiltLorieX11Host
}
