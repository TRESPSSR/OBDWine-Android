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

data class ShizukuStatus(
    val installed: Boolean = false,
    val binderAlive: Boolean = false,
    val permissionGranted: Boolean = false,
    val lastResult: String = "",
)

data class AppInstallSummary(
    val rootfsPresent: Boolean = false,
    val appDir: String = "",
    val hasPrimaryExe: Boolean = false,
    val hasBackupExe: Boolean = false,
    val hasSerialHelper: Boolean = false,
    val hasHidHelper: Boolean = false,
    val primaryExeIs64Bit: Boolean = false,
    val bundledInstallerPath: String = "",
) {
    val hasAnyExecutable: Boolean
        get() = hasPrimaryExe || hasBackupExe || hasSerialHelper || hasHidHelper
}

data class SessionState(
    val status: SessionStatus = SessionStatus.IDLE,
    val activeMode: LaunchMode? = null,
    val activeX11Backend: String = "",
    val statusMessage: String = "Ready",
    val nonRootRuntimeReady: Boolean = false,
    val bionicRuntimeReady: Boolean = false,
    val legacyRuntimeReady: Boolean = false,
    val bootstrapProgress: String? = null,
    val hidBridgeActive: Boolean = false,
    val ftdiBridgeActive: Boolean = false,
    val lorieLibraryAvailable: Boolean = false,
    val termuxX11Installed: Boolean = false,
    val installSummary: AppInstallSummary = AppInstallSummary(),
    val diagnosticBanners: List<DiagnosticBanner> = emptyList(),
    val probeStages: List<ProbeStageResult> = emptyList(),
    val shizukuStatus: ShizukuStatus = ShizukuStatus(),
) {
    val isBusy: Boolean
        get() = status == SessionStatus.STARTING || status == SessionStatus.RUNNING || status == SessionStatus.STOPPING
}
