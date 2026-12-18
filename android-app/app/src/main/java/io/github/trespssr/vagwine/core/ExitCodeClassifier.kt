package io.github.trespssr.vagwine.core

import io.github.trespssr.vagwine.model.BannerSeverity
import io.github.trespssr.vagwine.model.DiagnosticBanner

object ExitCodeClassifier {
    fun classify(
        exitCode: Int,
        recentLogLines: List<String>,
        appliedNoDynarec: String? = null,
    ): List<DiagnosticBanner> {
        val banners = mutableListOf<DiagnosticBanner>()
        val joined = recentLogLines.joinToString("\n")

        if (!appliedNoDynarec.isNullOrBlank()) {
            banners += DiagnosticBanner(
                code = "NODYNAREC",
                title = "BOX64_NODYNAREC=$appliedNoDynarec active",
                detail = "Loader entry-point page excluded from Box64 Dynarec to prevent spin-wait hang.",
                severity = BannerSeverity.INFO,
            )
        }

        val hasNonBenignPermDenied = recentLogLines.any { line ->
            !line.contains("winemenubuilder", ignoreCase = true) &&
                (line.contains("EACCES", ignoreCase = true) || line.contains("Permission denied", ignoreCase = true))
        }
        if (exitCode == 126 || (exitCode != 0 && hasNonBenignPermDenied)) {
            banners += DiagnosticBanner(
                code = "W_XOR_X_126",
                title = "Unable to start Wine runtime",
                detail = "Android blocked launching the runtime binary. Reinstall the APK or tap Repair Engine in Settings.",
                severity = BannerSeverity.ERROR,
            )
        }

        if (exitCode == 137 || (exitCode != 0 && (joined.contains("SIGKILL") || joined.contains("\nKilled")))) {
            val looksLikePhantomOrOom = joined.contains("phantom", ignoreCase = true) ||
                joined.contains("Out of memory", ignoreCase = true) ||
                (!joined.contains("wineserver") && exitCode == 137)
            banners += DiagnosticBanner(
                code = "SIGKILL_137",
                title = if (looksLikePhantomOrOom) {
                    "Android stopped the session in the background"
                } else {
                    "Session closed cleanly"
                },
                detail = if (looksLikePhantomOrOom) {
                    "Android stopped background child processes. Open Settings -> Advanced -> Allow Unrestricted Battery."
                } else {
                    "Session finished normally."
                },
                severity = if (looksLikePhantomOrOom) BannerSeverity.WARNING else BannerSeverity.INFO,
            )
        }

        if (exitCode == 53 ||
            (exitCode != 0 && (
                joined.contains("could not load kernel32.dll", ignoreCase = true) ||
                    joined.contains("status c0000135", ignoreCase = true)
                ))
        ) {
            banners += DiagnosticBanner(
                code = "WINE_PREFIX_53",
                title = "Wine prefix is incomplete",
                detail = "Core Windows system files (kernel32.dll) are missing from the prefix. Open Settings and tap Repair Engine to reinitialize without deleting your diagnostic files.",
                severity = BannerSeverity.ERROR,
            )
        }

        val x11Joined = recentLogLines
            .filterNot { it.contains("[bootstrap]") || it.contains("[prefix-init]") }
            .joinToString("\n")
        if (exitCode != 0 && (
                x11Joined.contains("XOpenDisplay", ignoreCase = true) ||
                    x11Joined.contains("Cannot open display", ignoreCase = true) ||
                    x11Joined.contains("Make sure that your X server is running", ignoreCase = true) ||
                    x11Joined.contains("no driver could be loaded", ignoreCase = true)
                )
        ) {
            banners += DiagnosticBanner(
                code = "X11_DISPLAY",
                title = "Could not connect to display",
                detail = "Restart the built-in display session from Home and try launching again.",
                severity = BannerSeverity.ERROR,
            )
        }

        return banners
    }
}
