package io.github.trespssr.vagwine.model

enum class SessionStatus(val label: String) {
    IDLE("Idle"),
    STARTING("Starting"),
    RUNNING("Running"),
    STOPPING("Stopping"),
    ERROR("Error"),
}

enum class BannerSeverity {
    INFO,
    WARNING,
    ERROR,
}

data class DiagnosticBanner(
    val code: String,
    val title: String,
    val detail: String,
    val severity: BannerSeverity,
)

data class ProbeStageResult(
    val stage: Int,
    val name: String,
    val passed: Boolean,
    val detail: String,
)

data class AppInstallSummary(
    val rootfsPresent: Boolean = false,
    val appDir: String = "",
    val hasPrimaryExe: Boolean = false,
    val hasBackupExe: Boolean = false,
    val hasSerialHelper: Boolean = false,
    val hasHidHelper: Boolean = false,
    val primaryExeIs64Bit: Boolean = false,
    val primaryExeRequiresDotNet: Boolean = false,
    val bundledInstallerPath: String = "",
    val primaryExeName: String = "",
    val primaryExePath: String = "",
    val installedExePaths: List<String> = emptyList(),
    val hasWineMono: Boolean = false,
    val hasJetMdac: Boolean = false,
    val hasOpenMvciDriver: Boolean = false,
) {
    val hasAnyExecutable: Boolean
        get() = hasPrimaryExe || hasBackupExe || hasSerialHelper || hasHidHelper
}

data class SessionState(
    val status: SessionStatus = SessionStatus.IDLE,
    val activeMode: LaunchMode? = null,
    val statusMessage: String = "Ready",
    val nonRootRuntimeReady: Boolean = false,
    val bootstrapProgress: String? = null,
    val installSummary: AppInstallSummary = AppInstallSummary(),
    val diagnosticBanners: List<DiagnosticBanner> = emptyList(),
    val probeStages: List<ProbeStageResult> = emptyList(),
    val storageBytes: Long = 0L,
) {
    val isBusy: Boolean
        get() = status == SessionStatus.STARTING || status == SessionStatus.RUNNING || status == SessionStatus.STOPPING
}
