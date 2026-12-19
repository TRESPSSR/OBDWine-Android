package io.github.trespssr.vagwine.core

import android.content.Context
import io.github.trespssr.vagwine.R
import io.github.trespssr.vagwine.model.BannerSeverity
import io.github.trespssr.vagwine.model.DiagnosticBanner

object ExitCodeClassifier {
    private fun str(context: Context?, resId: Int, fallback: String): String =
        context?.getString(resId) ?: fallback

    fun classify(
        exitCode: Int,
        recentLogLines: List<String>,
        context: Context? = null,
        userStopped: Boolean = false,
    ): List<DiagnosticBanner> {
        if (exitCode == 0 || userStopped) return emptyList()

        val banners = mutableListOf<DiagnosticBanner>()
        val joined = recentLogLines.joinToString("\n")

        val hasNonBenignPermDenied = recentLogLines.any { line ->
            !line.contains("winemenubuilder", ignoreCase = true) &&
                (line.contains("EACCES", ignoreCase = true) || line.contains("Permission denied", ignoreCase = true))
        }
        if (exitCode == 126 || hasNonBenignPermDenied) {
            banners += DiagnosticBanner(
                code = "W_XOR_X_126",
                title = str(context, R.string.banner_exec_blocked_title, "Unable to start Wine runtime"),
                detail = str(
                    context,
                    R.string.banner_exec_blocked_detail,
                    "Android blocked launching the runtime binary. Reinstall the APK or tap Repair Engine in Settings.",
                ),
                severity = BannerSeverity.ERROR,
            )
        }

        if (exitCode == 137 || joined.contains("SIGKILL") || joined.contains("\nKilled")) {
            val cleanServerTeardown = joined.contains("wineserver -w", ignoreCase = true) ||
                joined.contains("wineserver -k", ignoreCase = true)
            val looksLikePhantomOrOom = joined.contains("phantom", ignoreCase = true) ||
                joined.contains("Out of memory", ignoreCase = true) ||
                (!cleanServerTeardown && exitCode == 137)
            banners += DiagnosticBanner(
                code = "SIGKILL_137",
                title = if (looksLikePhantomOrOom) {
                    str(context, R.string.banner_bg_killed_title, "Android stopped the session in the background")
                } else {
                    str(context, R.string.banner_clean_exit_title, "Session closed cleanly")
                },
                detail = if (looksLikePhantomOrOom) {
                    str(
                        context,
                        R.string.banner_bg_killed_detail,
                        "Android stopped background child processes. Open Settings -> Advanced -> Allow Unrestricted Battery.",
                    )
                } else {
                    str(context, R.string.banner_clean_exit_detail, "Session finished normally.")
                },
                severity = if (looksLikePhantomOrOom) BannerSeverity.WARNING else BannerSeverity.INFO,
            )
        }

        if (exitCode == 124 || joined.contains("timed out", ignoreCase = true)) {
            banners += DiagnosticBanner(
                code = "TIMEOUT_124",
                title = str(context, R.string.banner_timeout_title, "Operation timed out"),
                detail = str(
                    context,
                    R.string.banner_timeout_detail,
                    "The Wine or USB check did not respond in time. Try Repair Engine in Settings.",
                ),
                severity = BannerSeverity.ERROR,
            )
        }

        if (exitCode == 53 ||
            joined.contains("could not load kernel32.dll", ignoreCase = true) ||
            joined.contains("status c0000135", ignoreCase = true)
        ) {
            banners += DiagnosticBanner(
                code = "WINE_PREFIX_53",
                title = str(context, R.string.banner_prefix_incomplete_title, "Wine prefix is incomplete"),
                detail = str(
                    context,
                    R.string.banner_prefix_incomplete_detail,
                    "Core Windows system files (kernel32.dll) are missing from the prefix. Open Settings and tap Repair Engine to reinitialize without deleting your diagnostic files.",
                ),
                severity = BannerSeverity.ERROR,
            )
        }

        val hasTeardownMarker = joined.contains("Session stopped", ignoreCase = true) ||
            joined.contains("Stopped Wine processes", ignoreCase = true)
        val x11Joined = recentLogLines
            .filterNot { line ->
                line.contains("[bootstrap]") ||
                    line.contains("[prefix-init]") ||
                    line.contains("[x11]") ||
                    line.contains("winemenubuilder", ignoreCase = true) ||
                    line.contains("services.exe", ignoreCase = true) ||
                    line.contains("winedevice", ignoreCase = true) ||
                    line.contains("plugplay", ignoreCase = true)
            }
            .joinToString("\n")
        if (exitCode != 137 &&
            !hasTeardownMarker &&
            (
                x11Joined.contains("XOpenDisplay", ignoreCase = true) ||
                    x11Joined.contains("Cannot open display", ignoreCase = true) ||
                    x11Joined.contains("Make sure that your X server is running", ignoreCase = true) ||
                    x11Joined.contains("no driver could be loaded", ignoreCase = true)
                )
        ) {
            banners += DiagnosticBanner(
                code = "X11_DISPLAY",
                title = str(context, R.string.banner_x11_failed_title, "Could not connect to display"),
                detail = str(
                    context,
                    R.string.banner_x11_failed_detail,
                    "Restart the built-in display session from Home and try launching again.",
                ),
                severity = BannerSeverity.ERROR,
            )
        }

        return banners
    }
}
