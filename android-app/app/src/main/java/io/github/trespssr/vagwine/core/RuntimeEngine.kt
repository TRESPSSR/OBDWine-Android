package io.github.trespssr.vagwine.core

import android.content.Context
import io.github.trespssr.vagwine.model.AppInstallSummary
import io.github.trespssr.vagwine.model.AppSettings
import io.github.trespssr.vagwine.model.ExecutionBackend
import io.github.trespssr.vagwine.model.LaunchMode
import java.io.File

data class DirectLaunchOutcome(
    val exitCode: Int,
    val appliedNoDynarec: String?,
)

interface RuntimeEngine {
    val backend: ExecutionBackend

    fun isReady(context: Context, settings: AppSettings): Boolean

    fun winePrefixDir(context: Context, settings: AppSettings): File

    fun appDir(context: Context, settings: AppSettings): File

    fun tmpDir(context: Context, settings: AppSettings): File

    fun inspectInstall(context: Context, settings: AppSettings): AppInstallSummary

    suspend fun bootstrapFromNetwork(
        context: Context,
        settings: AppSettings,
        onProgress: (String) -> Unit,
        onLog: (String) -> Unit,
    ): Boolean

    suspend fun importArchive(
        context: Context,
        archiveFile: File,
        settings: AppSettings,
        onLog: (String) -> Unit,
    ): Boolean

    fun runWineCommand(
        context: Context,
        settings: AppSettings,
        wineArgs: List<String>,
        workingDir: File? = null,
        displayNumber: Int = 0,
        x11SocketDir: String = "",
        hidSocketPath: String? = null,
        ftdiBrokerPort: Int? = null,
        noDynarecRange: String? = null,
        extraOverrides: String? = null,
        posixLocale: String = "C.UTF-8",
        timeoutMs: Long = 0L,
        onProcessStarted: ((Process) -> Unit)? = null,
        onLog: (String) -> Unit,
    ): Int

    fun launchTargetApp(
        context: Context,
        settings: AppSettings,
        effectiveMode: LaunchMode,
        displayNumber: Int,
        x11SocketDir: String,
        hidSocketPath: String?,
        ftdiBrokerPort: Int?,
        installerExeHostPath: String?,
        onProcessStarted: (Process) -> Unit,
        onLog: (String) -> Unit,
    ): DirectLaunchOutcome

    fun killWineserver(context: Context, settings: AppSettings)

    fun stopAllProcesses(context: Context, settings: AppSettings): Int
}

object RuntimeEngineRegistry {
    @Suppress("UNUSED_PARAMETER")
    fun forBackend(backend: ExecutionBackend): RuntimeEngine = BionicArm64ecEngine

    fun forSettings(settings: AppSettings): RuntimeEngine = forBackend(settings.executionBackend)
}
