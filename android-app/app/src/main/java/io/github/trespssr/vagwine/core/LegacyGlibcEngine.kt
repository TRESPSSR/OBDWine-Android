package io.github.trespssr.vagwine.core

import android.content.Context
import io.github.trespssr.vagwine.model.AppInstallSummary
import io.github.trespssr.vagwine.model.AppSettings
import io.github.trespssr.vagwine.model.ExecutionBackend
import io.github.trespssr.vagwine.model.LaunchMode
import java.io.File

object LegacyGlibcEngine : RuntimeEngine {
    override val backend: ExecutionBackend = ExecutionBackend.DIRECT_GLIBC

    override fun isReady(context: Context, settings: AppSettings): Boolean =
        NonRootRuntimeBootstrapper.isRuntimeReady(context, settings)

    override fun winePrefixDir(context: Context, settings: AppSettings): File {
        val rootfs = File(settings.effectiveRootfsPath(context))
        return File(rootfs, settings.winePrefix.trimStart('/'))
    }

    override fun appDir(context: Context, settings: AppSettings): File {
        val rootfs = File(settings.effectiveRootfsPath(context))
        return NonRootRuntimeBootstrapper.resolveVcdsDir(rootfs, settings)
    }

    override fun tmpDir(context: Context, settings: AppSettings): File =
        File(File(settings.effectiveRootfsPath(context)), "tmp").apply { mkdirs() }

    override fun inspectInstall(context: Context, settings: AppSettings): AppInstallSummary =
        NonRootRuntimeBootstrapper.inspectNonRootInstall(context, settings)

    override suspend fun bootstrapFromNetwork(
        context: Context,
        settings: AppSettings,
        onProgress: (String) -> Unit,
        onLog: (String) -> Unit,
    ): Boolean = NonRootRuntimeBootstrapper.bootstrapFromNetwork(context, settings, onProgress, onLog)

    override suspend fun importArchive(
        context: Context,
        archiveFile: File,
        settings: AppSettings,
        onLog: (String) -> Unit,
    ): Boolean = NonRootRuntimeBootstrapper.importArchiveIntoRootfs(
        context = context,
        archiveFile = archiveFile,
        rootfs = File(settings.effectiveRootfsPath(context)),
        onLog = onLog,
    )

    override fun runWineCommand(
        context: Context,
        settings: AppSettings,
        wineArgs: List<String>,
        workingDir: File?,
        displayNumber: Int,
        x11SocketDir: String,
        hidSocketPath: String?,
        ftdiBrokerPort: Int?,
        noDynarecRange: String?,
        extraOverrides: String?,
        posixLocale: String,
        timeoutMs: Long,
        onProcessStarted: ((Process) -> Unit)?,
        onLog: (String) -> Unit,
    ): Int = DirectGlibcRuntime.runBox64WineCommand(
        context = context,
        settings = settings,
        wineArgs = wineArgs,
        workingDir = workingDir,
        displayNumber = displayNumber,
        x11SocketDir = x11SocketDir,
        hidSocketPath = hidSocketPath,
        ftdiBrokerPort = ftdiBrokerPort,
        noDynarecRange = noDynarecRange,
        extraOverrides = extraOverrides,
        posixLocale = posixLocale,
        timeoutMs = timeoutMs,
        onProcessStarted = onProcessStarted,
        onLog = onLog,
    )

    override fun launchTargetApp(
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
    ): DirectLaunchOutcome = DirectGlibcRuntime.launchApp(
        context = context,
        settings = settings,
        effectiveMode = effectiveMode,
        displayNumber = displayNumber,
        x11SocketDir = x11SocketDir,
        hidSocketPath = hidSocketPath,
        ftdiBrokerPort = ftdiBrokerPort,
        installerExeHostPath = installerExeHostPath,
        onProcessStarted = onProcessStarted,
        onLog = onLog,
    )

    override fun killWineserver(context: Context, settings: AppSettings) {
        DirectGlibcRuntime.killWineserver(context, settings)
    }

    override fun stopAllProcesses(context: Context, settings: AppSettings): Int =
        DirectGlibcRuntime.killOrphanedWineProcesses(context, settings)
}
